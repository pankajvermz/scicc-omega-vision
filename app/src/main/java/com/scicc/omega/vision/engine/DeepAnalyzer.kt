package com.scicc.omega.vision.engine

import android.content.Context
import android.net.Uri
import com.scicc.omega.vision.data.CategoryNames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Structured result of the multimodal analysis pass for one image. */
data class DeepAnalysis(
    val summary: String,
    val ocrText: String,
    val keywords: List<String>,
    val objectsAndScenes: List<String>,
    val category: String?,
    val confidence: Float
)

/** Full multimodal analysis (summary, OCR, keywords, objects, category) with Gemini. */
class DeepAnalyzer(private val context: Context) {

    private val core = GeminiCore(context)

    suspend fun analyze(
        apiKey: String,
        uri: Uri,
        fileName: String,
        mlLabels: List<String>,
        mlOcr: String,
        existingCategories: List<String>
    ): DeepAnalysis {
        val base64 = withContext(Dispatchers.IO) { core.encodeImage(uri, MAX_SIDE, 85) }
            ?: throw GeminiException("Could not read the image file.")
        val prompt = buildString {
            appendLine("Analyze this photo from a phone gallery. File name: $fileName.")
            appendLine("On-device hints (may be wrong): labels = ${mlLabels.joinToString(", ").ifEmpty { "none" }}.")
            if (mlOcr.isNotBlank()) appendLine("On-device OCR draft: ${mlOcr.take(600).replace('\n', ' ')}")
            appendLine("Existing categories: ${existingCategories.joinToString(", ").ifEmpty { "none yet" }}.")
            appendLine()
            appendLine("Reply with ONLY one JSON object, no markdown, with these keys:")
            appendLine("\"summary\": 1-3 sentences describing what the image actually shows,")
            appendLine("\"ocr_text\": ALL visible words, lines, numbers, URLs, prices and receipt/screenshot text, line by line (empty string if none),")
            appendLine("\"keywords\": array of 5-20 short searchable tags and named entities (people types, brands, places, sites, objects),")
            appendLine("\"objects_and_scenes\": array of the main objects and the scene type,")
            appendLine("\"category\": ONE gallery category of 1-3 words (reuse an existing one if it truly fits),")
            appendLine("\"confidence\": number 0..1 for how sure you are about the category.")
        }
        val input = JSONArray().put(core.textItem(prompt)).put(core.imageItem(base64))
        val answer = core.interact(apiKey, SYSTEM, input)
        return parse(answer.text)
    }

    private fun parse(text: String): DeepAnalysis {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        val obj = try {
            JSONObject(text.substring(start, end + 1))
        } catch (e: Exception) {
            throw GeminiException("Gemini returned an analysis that could not be read.")
        }
        return DeepAnalysis(
            summary = obj.optString("summary").trim().take(600),
            ocrText = obj.optString("ocr_text").trim().take(OCR_CAP),
            keywords = strings(obj.optJSONArray("keywords")).take(30),
            objectsAndScenes = strings(obj.optJSONArray("objects_and_scenes")).take(20),
            category = CategoryNames.cleanCategory(obj.optString("category")),
            confidence = obj.optDouble("confidence", 0.0).toFloat().coerceIn(0f, 1f)
        )
    }

    private fun strings(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val v = arr.optString(i).trim()
            if (v.isNotEmpty()) out.add(v)
        }
        return out.toList()
    }

    private companion object {
        const val MAX_SIDE = 1280
        const val OCR_CAP = 4000
        const val SYSTEM =
            "You are the analysis engine of a photo gallery app. Describe only what is really visible. " +
                "Transcribe text exactly. Answer with valid JSON only."
    }
}
