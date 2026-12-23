package com.scicc.omega.vision.engine

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.scicc.omega.vision.data.ImageDao
import com.scicc.omega.vision.data.ImageObservation
import com.scicc.omega.vision.data.ScanRow
import com.scicc.omega.vision.data.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

/** [current] and [total] count the whole gallery, so a resumed scan continues from its saved position. */
data class ScanProgress(val current: Int, val total: Int, val currentName: String)

class GalleryAnalyzer(private val context: Context, private val dao: ImageDao) {

    private class MediaEntry(
        val uri: Uri,
        val displayName: String,
        val bucketName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val dateAddedSec: Long,
        val modifiedSec: Long,
        val width: Int,
        val height: Int
    )

    /**
     * Scans MediaStore (newest first) and analyzes only the photos that are not done yet.
     * Every photo is saved as soon as it is analyzed, so an interrupted scan (app closed, phone
     * off) continues where it stopped. [forceReanalyze] starts a full re-analysis that is also
     * resumable (see [ScanState]). Only one scan runs at a time, in the app or in the background.
     * @return number of images analyzed in this run
     */
    suspend fun scan(
        forceReanalyze: Boolean = false,
        retryFailed: Boolean = false,
        onAiError: (String) -> Unit = {},
        onProgress: (ScanProgress) -> Unit = {}
    ): Int = withContext(Dispatchers.IO) {
        scanLock.withLock { runScan(forceReanalyze, retryFailed, onAiError, onProgress) }
    }

    /** True when this stored record still has to be (re-)analyzed. */
    private fun needsWork(
        entry: MediaEntry,
        row: ScanRow?,
        since: Long,
        retryFailed: Boolean,
        hasKey: Boolean
    ): Boolean {
        if (row == null) return true
        if (row.version < ANALYSIS_VERSION) return true
        if (since > 0 && row.analyzedAtMs < since) return true
        if (entry.sizeBytes > 0 && row.sizeBytes != entry.sizeBytes) return true
        if (row.modifiedSec > 0 && entry.modifiedSec > row.modifiedSec) return true
        // Waiting for the online AI (it stopped, e.g. rate limit). The on-device category is already
        // saved, so do not queue these again at once, otherwise the scan never reaches the end.
        if (row.analysisStatus == ImageObservation.STATUS_PENDING) {
            return System.currentTimeMillis() - row.analyzedAtMs > AI_RETRY_MS
        }
        if (row.analysisStatus == ImageObservation.STATUS_FAILED) return retryFailed
        // analyzed on-device only, and a Gemini key is available now: upgrade to the deep pass
        if (hasKey && row.analysisSource != ImageObservation.SOURCE_GEMINI) return true
        return false
    }

    private suspend fun runScan(
        forceReanalyze: Boolean,
        retryFailed: Boolean,
        onAiError: (String) -> Unit,
        onProgress: (ScanProgress) -> Unit
    ): Int {
        if (forceReanalyze) ScanState.begin(context)
        val since = ScanState.pendingSince(context)
        val apiKey = SettingsStore(context).apiKey.first().trim()
        val hasKey = apiKey.isNotEmpty()
        val all = queryMediaStore()
        val rows: Map<String, ScanRow> = dao.scanRows().associateBy { it.uri }
        val pending = all.filter { needsWork(it, rows[it.uri.toString()], since, retryFailed, hasKey) }
        // Progress is shown against the whole gallery: photos that are already saved count as done.
        val total = all.size
        val alreadyDone = total - pending.size
        onProgress(ScanProgress(alreadyDone, total, ""))
        if (pending.isEmpty()) {
            ScanState.finish(context)
            return 0
        }

        val labeler = ImageLabeling.getClient(
            ImageLabelerOptions.Builder().setConfidenceThreshold(CONFIDENCE_THRESHOLD).build()
        )
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val faceDetector = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setMinFaceSize(0.05f)
                .build()
        )
        val deep = DeepAnalyzer(context)
        val knownCategories = dao.getAll().flatMap { it.categories() }.distinct().take(40).toMutableList()
        var aiStoppedReason: String? = null
        var aiFailures = 0
        var done = 0
        try {
            for ((index, entry) in pending.withIndex()) {
                coroutineContext.ensureActive()
                // pause / resume
                if (paused.value) paused.first { !it }
                coroutineContext.ensureActive()
                onProgress(ScanProgress(alreadyDone + index + 1, total, entry.displayName))

                val local = analyzeLocal(entry, labeler, recognizer, faceDetector)
                var observation: ImageObservation
                if (!hasKey) {
                    observation = finish(entry, local, null, ImageObservation.STATUS_COMPLETED, "")
                } else if (aiStoppedReason != null) {
                    observation = finish(entry, local, null, ImageObservation.STATUS_PENDING, aiStoppedReason)
                } else {
                    try {
                        val d = deep.analyze(
                            apiKey, entry.uri, entry.displayName,
                            local.labels.map { it.first }, local.ocr, knownCategories
                        )
                        observation = finish(entry, local, d, ImageObservation.STATUS_COMPLETED, "")
                        aiFailures = 0
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val msg = (e as? GeminiException)?.message ?: "AI analysis failed: ${e.message ?: e.javaClass.simpleName}"
                        aiFailures++
                        observation = finish(entry, local, null, ImageObservation.STATUS_FAILED, msg)
                        if ((e as? GeminiException)?.fatal == true || aiFailures >= MAX_AI_FAILURES) {
                            aiStoppedReason = msg
                            onAiError(msg)
                        }
                    }
                }
                dao.upsert(observation)
                observation.categories().forEach { if (it !in knownCategories && it != CategoryClassifier.UNCATEGORIZED) knownCategories.add(it) }
                done++
            }
        } finally {
            labeler.close()
            recognizer.close()
            faceDetector.close()
            paused.value = false
        }
        ScanState.finish(context)
        return done
    }

    private class LocalResult(
        val labels: List<Pair<String, Float>>,
        val ocr: String,
        val faces: Int,
        val width: Int,
        val height: Int
    )

    private suspend fun analyzeLocal(
        entry: MediaEntry,
        labeler: com.google.mlkit.vision.label.ImageLabeler,
        recognizer: com.google.mlkit.vision.text.TextRecognizer,
        faceDetector: FaceDetector
    ): LocalResult {
        var labels: List<Pair<String, Float>> = emptyList()
        var ocr = ""
        var faces = 0
        var width = entry.width
        var height = entry.height

        val loaded = ImageLoader.load(context, entry.uri, MAX_ANALYSIS_SIDE)
        if (loaded != null) {
            if (width <= 0 || height <= 0) {
                width = loaded.width
                height = loaded.height
            }
            val image = InputImage.fromBitmap(loaded.bitmap, loaded.rotation)
            try {
                labels = labeler.process(image).await()
                    .map { it.text to it.confidence }
                    .sortedByDescending { it.second }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // keep going with OCR
            }
            try {
                ocr = recognizer.process(image).await().text.trim().take(OCR_CAP)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // OCR is optional
            }
            try {
                faces = faceDetector.process(image).await().size
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // face detection is optional
            }
            loaded.bitmap.recycle()
        }
        return LocalResult(labels, ocr, faces, width, height)
    }

    /**
     * Builds the stored record. The deep analysis (when there is one) is merged in BEFORE the
     * category is chosen, so categorization uses the full analysis.
     */
    private fun finish(
        entry: MediaEntry,
        local: LocalResult,
        deep: DeepAnalysis?,
        status: String,
        error: String
    ): ImageObservation {
        val extraLabels: List<Pair<String, Float>> = if (deep == null) emptyList() else {
            val c = deep.confidence.coerceIn(0.55f, 0.9f)
            (deep.keywords + deep.objectsAndScenes).map { it.lowercase() }.distinct().map { it to c }
        }
        val ocr = if (deep != null && deep.ocrText.length >= local.ocr.length) deep.ocrText else local.ocr
        val result = CategoryClassifier.classifyDetailed(
            local.labels + extraLabels, ocr, entry.bucketName, entry.displayName, local.faces
        )
        var categories = result.categories
        if (deep?.category != null && categories.firstOrNull() == CategoryClassifier.UNCATEGORIZED &&
            deep.confidence >= 0.5f
        ) {
            categories = listOf(deep.category)
        }
        val formatted = JSONArray()
        if (local.faces > 0) formatted.put("Faces detected: ${local.faces}")
        local.labels.forEach { (text, conf) -> formatted.put("$text (${(conf * 100).roundToInt()}%)") }
        result.reasons.forEach { formatted.put("Why: $it") }
        val faceWords = if (local.faces > 0) "face person people " else ""

        val keywords = LinkedHashSet<String>()
        if (deep != null) keywords.addAll(deep.keywords)
        local.labels.forEach { keywords.add(it.first) }
        val keywordsJson = JSONArray().apply { keywords.take(40).forEach { put(it) } }.toString()
        val localSummary = if (local.labels.isEmpty()) "" else
            "Photo that appears to show ${local.labels.take(4).joinToString(", ") { it.first.lowercase() }}."
        val summary = deep?.summary?.ifBlank { null } ?: localSummary
        val objects = deep?.objectsAndScenes?.joinToString(", ") ?: local.labels.take(6).joinToString(", ") { it.first }

        return ImageObservation(
            uri = entry.uri.toString(),
            displayName = entry.displayName,
            bucketName = entry.bucketName,
            mimeType = entry.mimeType,
            sizeBytes = entry.sizeBytes,
            dateAddedSec = entry.dateAddedSec,
            width = local.width,
            height = local.height,
            category = categories.joinToString("|"),
            labelsJson = formatted.toString(),
            rawLabels = faceWords + local.labels.joinToString(" ") { it.first.lowercase() },
            ocrText = ocr.take(OCR_STORE_CAP),
            topConfidence = local.labels.firstOrNull()?.second ?: 0f,
            analyzedAtMs = System.currentTimeMillis(),
            version = ANALYSIS_VERSION,
            summary = summary,
            keywordsJson = keywordsJson,
            objectsAndScenes = objects,
            confidence = deep?.confidence ?: (local.labels.firstOrNull()?.second ?: 0f),
            analysisStatus = status,
            analysisSource = if (deep != null) ImageObservation.SOURCE_GEMINI else ImageObservation.SOURCE_LOCAL,
            analysisError = error,
            modifiedSec = entry.modifiedSec
        )
    }

    private fun queryMediaStore(): List<MediaEntry> {
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT
        )
        val result = ArrayList<MediaEntry>()
        context.contentResolver.query(
            collection, projection, null, null,
            "${MediaStore.Images.Media.DATE_ADDED} DESC"
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val bucketCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
            val mimeCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val dateCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            val modCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
            val wCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
            val hCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)
            while (c.moveToNext()) {
                result.add(
                    MediaEntry(
                        uri = ContentUris.withAppendedId(collection, c.getLong(idCol)),
                        displayName = c.getString(nameCol) ?: "image",
                        bucketName = c.getString(bucketCol) ?: "",
                        mimeType = c.getString(mimeCol) ?: "image/*",
                        sizeBytes = c.getLong(sizeCol),
                        dateAddedSec = c.getLong(dateCol),
                        modifiedSec = c.getLong(modCol),
                        width = c.getInt(wCol),
                        height = c.getInt(hCol)
                    )
                )
            }
        }
        return result
    }

    companion object {
        /** Pause / resume switch shared by the foreground and the background scan. */
        val paused = MutableStateFlow(false)

        private const val MAX_AI_FAILURES = 3
        private const val AI_RETRY_MS = 15L * 60 * 1000
        private const val OCR_STORE_CAP = 4000
        const val ANALYSIS_VERSION = 5
        private const val CONFIDENCE_THRESHOLD = 0.5f
        private const val MAX_ANALYSIS_SIDE = 1600
        private const val OCR_CAP = 2000
        private val scanLock = Mutex()
    }
}
