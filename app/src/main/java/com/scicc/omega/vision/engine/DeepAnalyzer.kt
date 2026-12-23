package com.scicc.omega.vision.engine

import android.content.Context
import android.net.Uri
import com.scicc.omega.vision.data.ImageObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class DeepResult(
    val summary: String,
    val ocrText: String,
    val keywords: String,
    val objectsAndScenes: String,
    val category: String,
    val confidence: Float
)

/** One multimodal Gemini pass per photo; its result is stored in the local database. */
class DeepAnalyzer(private val context: Context, private val core: GeminiCore) {

    suspend fun analyze(apiKey: String, obs: ImageObservation, knownCategories: List<String>): DeepResult {
        val base64 = withContext(Dispatchers.IO) {
            ImageEncoder.toJpegBase64(context, Uri.parse(obs.uri), MAX_SIDE, 80)
        } ?: throw GeminiException(GeminiException.Kind.BAD_REQUEST, 0, "Could not read ${obs.displayName}.")
        val known = knownCategories.filter { it.isNotBlank() && it != CategoryClassifier.UNCATEGORIZED }
            .take(40).joinToString(", ").ifEmpty { "none yet" }
        val prompt = "File name: ${obs.displayName}\nFolder: ${obs.bucketName}\n" +
            "Categories already in use: $known\n\nAnalyse the attached photo and answer with the JSON object only."
        val result = core.generate(
            apiKey, SYSTEM,
            listOf(GeminiPart.Text(prompt), GeminiPart.Image(base64)),
            useWebSearch = false
        )
        return parse(result.text)
    }

    internal fun parse(raw: String): DeepResult {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) {
            throw GeminiException(GeminiException.Kind.EMPTY, 200, "Gemini analysis was not in the expected format.")
        }
        val j = try {
            JSONObject(raw.substring(start, end + 1))
        } catch (e: Exception) {
            throw GeminiException(GeminiException.Kind.EMPTY, 200, "Gemini analysis was not in the expected format.")
        }
        fun list(key: String): String {
            val v = j.opt(key)
            val items = when (v) {
                is JSONArray -> (0 until v.length()).map { v.optString(it) }
                is String -> v.split(',')
                else -> emptyList()
            }
            return items.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct().take(40).joinToString(", ")
        }
        val ocr = when (val v = j.opt("ocr_text")) {
            is JSONArray -> (0 until v.length()).joinToString("\n") { v.optString(it) }
            is String -> v
            else -> ""
        }.trim().take(6000)
        val category = j.optString("category").trim().take(40)
        return DeepResult(
            summary = j.optString("summary").trim().take(600),
            ocrText = ocr,
            keywords = list("keywords"),
            objectsAndScenes = list("objects_and_scenes"),
            category = if (category.equals("null", true)) "" else category,
            confidence = j.optDouble("confidence", 0.0).toFloat().coerceIn(0f, 1f)
        )
    }

    companion object {
        /** Bump to re-analyse every photo with a better prompt. */
        const val VERSION = 1
        private const val MAX_SIDE = 1024
        private const val SYSTEM =
            "You index photos from a phone gallery so they can be searched. Look carefully at the image and " +
                "reply with ONE JSON object, no other text, with these keys: " +
                "\"summary\" (1-2 sentences on what the image actually shows), " +
                "\"ocr_text\" (all visible words, lines, numbers, receipts and screenshot text, one line per text line, empty string if none), " +
                "\"keywords\" (array of 8-20 lowercase searchable tags and entities: things, people types, places, brands, document types, colours), " +
                "\"objects_and_scenes\" (array of lowercase objects and scene types really visible), " +
                "\"category\" (one short real category such as Family, Pets, Food, Documents, Receipts & Bills, Screenshots, Nature, Vehicles, Selfies, Events; " +
                "prefer one already in use; only use Pets for a pet visible in the image and Vehicles for a vehicle visible in the image; " +
                "use \"Uncategorized\" when nothing fits), " +
                "\"confidence\" (0 to 1). Never invent text or objects that are not visible."
    }
}
