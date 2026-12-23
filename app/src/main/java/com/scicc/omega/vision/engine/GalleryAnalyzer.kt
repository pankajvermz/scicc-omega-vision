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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

data class ScanProgress(val current: Int, val total: Int, val currentName: String)

class GalleryAnalyzer(private val context: Context, private val dao: ImageDao) {

    private class MediaEntry(
        val uri: Uri,
        val displayName: String,
        val bucketName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val dateAddedSec: Long,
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
        onProgress: (ScanProgress) -> Unit = {}
    ): Int = withContext(Dispatchers.IO) {
        scanLock.withLock { runScan(forceReanalyze, onProgress) }
    }

    private suspend fun runScan(forceReanalyze: Boolean, onProgress: (ScanProgress) -> Unit): Int {
        if (forceReanalyze) ScanState.begin(context)
        val since = ScanState.pendingSince(context)
        val all = queryMediaStore()
        val known: Set<String> = dao.scannedUris(ANALYSIS_VERSION, since).toHashSet()
        val pending = all.filter { it.uri.toString() !in known }
        val total = pending.size
        onProgress(ScanProgress(0, total, ""))
        if (total == 0) {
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
        var done = 0
        try {
            for ((index, entry) in pending.withIndex()) {
                coroutineContext.ensureActive()
                onProgress(ScanProgress(index + 1, total, entry.displayName))
                val observation = analyzeOne(entry, labeler, recognizer, faceDetector)
                val previous = dao.getByUri(observation.uri)
                dao.upsert(if (previous != null) observation.withDeepFrom(previous) else observation)
                done++
            }
        } finally {
            labeler.close()
            recognizer.close()
            faceDetector.close()
        }
        ScanState.finish(context)
        return done
    }

    private suspend fun analyzeOne(
        entry: MediaEntry,
        labeler: com.google.mlkit.vision.label.ImageLabeler,
        recognizer: com.google.mlkit.vision.text.TextRecognizer,
        faceDetector: FaceDetector
    ): ImageObservation {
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

        val result = CategoryClassifier.classifyDetailed(labels, ocr, entry.bucketName, entry.displayName, faces)
        val categories = result.categories
        val formatted = JSONArray()
        if (faces > 0) formatted.put("Faces detected: $faces")
        labels.forEach { (text, conf) -> formatted.put("$text (${(conf * 100).roundToInt()}%)") }
        result.reasons.forEach { formatted.put("Why: $it") }
        val faceWords = if (faces > 0) "face person people " else ""

        return ImageObservation(
            uri = entry.uri.toString(),
            displayName = entry.displayName,
            bucketName = entry.bucketName,
            mimeType = entry.mimeType,
            sizeBytes = entry.sizeBytes,
            dateAddedSec = entry.dateAddedSec,
            width = width,
            height = height,
            category = categories.joinToString("|"),
            labelsJson = formatted.toString(),
            rawLabels = faceWords + labels.joinToString(" ") { it.first.lowercase() },
            ocrText = ocr,
            topConfidence = labels.firstOrNull()?.second ?: 0f,
            analyzedAtMs = System.currentTimeMillis(),
            version = ANALYSIS_VERSION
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
                        width = c.getInt(wCol),
                        height = c.getInt(hCol)
                    )
                )
            }
        }
        return result
    }

    private companion object {
        const val ANALYSIS_VERSION = 4
        const val CONFIDENCE_THRESHOLD = 0.5f
        const val MAX_ANALYSIS_SIDE = 1600
        const val OCR_CAP = 2000
        val scanLock = Mutex()
    }
}
