package com.scicc.omega.vision.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.util.Base64
import com.scicc.omega.vision.data.ImageObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.max

data class WebSource(val title: String, val url: String)

data class AiAnswer(
    val text: String,
    val sources: List<WebSource> = emptyList(),
    val usedWebSearch: Boolean = false,
    val offline: Boolean = false
)

class GeminiApiClient(private val context: Context) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    // ---------------------------------------------------------------- single image

    suspend fun askAboutImage(
        apiKey: String,
        useWebSearch: Boolean,
        question: String,
        obs: ImageObservation
    ): AiAnswer {
        if (apiKey.isBlank()) return offlineSingle(question, obs)

        val base64 = withContext(Dispatchers.IO) { encodeImage(Uri.parse(obs.uri)) }
        val prompt = buildString {
            appendLine("Scope: a single image from the user's phone gallery.")
            appendLine("File name: ${obs.displayName}")
            appendLine("Folder: ${obs.bucketName}")
            appendLine("On-device category: ${obs.category}")
            appendLine("Resolution: ${obs.width}x${obs.height}")
            appendLine("Size: ${formatSize(obs.sizeBytes)}")
            appendLine("Date added: ${formatDate(obs.dateAddedSec)}")
            appendLine("ML Kit labels: ${obs.labelList().joinToString(", ").ifEmpty { "none" }}")
            appendLine("OCR text: ${obs.ocrText.ifBlank { "none" }}")
            appendLine()
            append("User question: $question")
        }
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        if (base64 != null) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().put("mime_type", "image/jpeg").put("data", base64)
                )
            )
        }
        return callGemini(apiKey, useWebSearch, parts)
    }

    // ---------------------------------------------------------------- all images

    suspend fun askAboutAll(
        apiKey: String,
        useWebSearch: Boolean,
        question: String,
        all: List<ImageObservation>
    ): AiAnswer {
        if (apiKey.isBlank()) return offlineAll(question, all)

        val breakdown = all.groupingBy { it.category }.eachCount()
            .entries.sortedByDescending { it.value }
        val top = rank(question, all, MAX_IMAGES_IN_PROMPT)
        val prompt = buildString {
            appendLine("Scope: the user's ENTIRE phone gallery.")
            appendLine("Total analyzed images: ${all.size}")
            appendLine("Category breakdown (exact counts):")
            breakdown.forEach { appendLine("- ${it.key}: ${it.value}") }
            appendLine()
            appendLine(
                "Below are the ${top.size} images most relevant to the question " +
                    "(out of ${all.size}). Use the exact counts above for totals."
            )
            top.forEachIndexed { i, o ->
                appendLine(
                    "${i + 1}. ${o.displayName} | folder: ${o.bucketName} | category: ${o.category} | " +
                        "date: ${formatDate(o.dateAddedSec)} | labels: " +
                        "${o.labelList().joinToString(", ").ifEmpty { "none" }} | " +
                        "ocr: ${o.ocrText.replace('\n', ' ').take(OCR_SNIPPET).ifBlank { "none" }}"
                )
            }
            appendLine()
            append("User question: $question")
        }
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        return callGemini(apiKey, useWebSearch, parts)
    }

    // ---------------------------------------------------------------- HTTP

    private suspend fun callGemini(
        apiKey: String,
        useWebSearch: Boolean,
        parts: JSONArray
    ): AiAnswer = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT)))
            )
            .put(
                "contents",
                JSONArray().put(JSONObject().put("role", "user").put("parts", parts))
            )
        if (useWebSearch) {
            body.put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
        }

        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        try {
            http.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val message = try {
                        JSONObject(raw).getJSONObject("error").optString("message")
                    } catch (e: Exception) {
                        ""
                    }
                    return@use AiAnswer(
                        "Gemini request failed (HTTP ${response.code}). " +
                            message.ifBlank { "Check your API key in Settings." },
                        usedWebSearch = false
                    )
                }
                parseResponse(raw, useWebSearch)
            }
        } catch (e: IOException) {
            AiAnswer("Network error: ${e.message ?: "could not reach Gemini"}. Check your connection and try again.")
        }
    }

    private fun parseResponse(raw: String, useWebSearch: Boolean): AiAnswer {
        val json = JSONObject(raw)
        val candidates = json.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val reason = json.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            return AiAnswer(
                if (reason.isNotBlank()) "Gemini blocked the request ($reason)."
                else "Gemini returned no answer."
            )
        }
        val candidate = candidates.getJSONObject(0)
        val text = buildString {
            val partsArr = candidate.optJSONObject("content")?.optJSONArray("parts")
            if (partsArr != null) {
                for (i in 0 until partsArr.length()) append(partsArr.getJSONObject(i).optString("text"))
            }
        }.trim().ifEmpty { "Gemini returned an empty answer." }

        val sources = LinkedHashMap<String, WebSource>()
        val chunks = candidate.optJSONObject("groundingMetadata")?.optJSONArray("groundingChunks")
        if (chunks != null) {
            for (i in 0 until chunks.length()) {
                val web = chunks.optJSONObject(i)?.optJSONObject("web") ?: continue
                val url = web.optString("uri")
                if (url.isNotBlank() && url !in sources) {
                    sources[url] = WebSource(web.optString("title").ifBlank { url }, url)
                }
            }
        }
        return AiAnswer(text, sources.values.toList(), usedWebSearch = useWebSearch)
    }

    // ---------------------------------------------------------------- image encoding

    private fun encodeImage(uri: Uri): String? {
        val loaded = ImageLoader.load(context, uri, MAX_IMAGE_SIDE) ?: return null
        var bitmap = loaded.bitmap
        if (loaded.rotation != 0) {
            val m = Matrix().apply { postRotate(loaded.rotation.toFloat()) }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
            if (rotated !== bitmap) bitmap.recycle()
            bitmap = rotated
        }
        val longest = max(bitmap.width, bitmap.height)
        if (longest > MAX_IMAGE_SIDE) {
            val scale = MAX_IMAGE_SIDE.toFloat() / longest
            val scaled = Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true
            )
            if (scaled !== bitmap) bitmap.recycle()
            bitmap = scaled
        }
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        bitmap.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    // ---------------------------------------------------------------- ranking

    private fun tokens(question: String): List<String> =
        question.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 && it !in STOP_WORDS }
            .map { if (it.length > 3 && it.endsWith("s")) it.dropLast(1) else it }
            .distinct()

    private fun score(o: ImageObservation, tokens: List<String>): Double {
        val name = o.displayName.lowercase(Locale.ROOT)
        val category = o.category.lowercase(Locale.ROOT)
        val ocr = o.ocrText.lowercase(Locale.ROOT)
        var s = 0.0
        for (t in tokens) {
            if (name.contains(t)) s += 3.0
            if (category.contains(t)) s += 2.0
            if (o.rawLabels.contains(t)) s += 2.5
            if (ocr.contains(t)) s += 1.0
        }
        return s
    }

    /** Ranks by keyword match over filename, category, labels and OCR; ties go to newest. */
    private fun rank(question: String, all: List<ImageObservation>, limit: Int): List<ImageObservation> {
        val t = tokens(question)
        return all.sortedWith(
            compareByDescending<ImageObservation> { score(it, t) }.thenByDescending { it.dateAddedSec }
        ).take(limit)
    }

    // ---------------------------------------------------------------- offline fallback

    private fun offlineAll(question: String, all: List<ImageObservation>): AiAnswer {
        val t = tokens(question)
        val breakdown = all.groupingBy { it.category }.eachCount().entries.sortedByDescending { it.value }
        val text = buildString {
            appendLine("Offline mode - no Gemini API key saved, so this is a local keyword search.")
            appendLine()
            appendLine("Gallery: ${all.size} analyzed images.")
            appendLine("Categories:")
            breakdown.forEach { appendLine("- ${it.key}: ${it.value}") }
            appendLine()
            if (t.isEmpty()) {
                append("Type keywords (for example 'receipt', 'dog', 'beach') to find matching images.")
            } else {
                val matches = all.map { it to score(it, t) }.filter { it.second > 0 }
                    .sortedWith(compareByDescending<Pair<ImageObservation, Double>> { it.second }
                        .thenByDescending { it.first.dateAddedSec })
                if (matches.isEmpty()) {
                    append("No images match: ${t.joinToString(", ")}.")
                } else {
                    appendLine("${matches.size} image(s) match: ${t.joinToString(", ")}")
                    matches.take(OFFLINE_MAX_MATCHES).forEachIndexed { i, (o, _) ->
                        appendLine(
                            "${i + 1}. ${o.displayName} - ${o.category} - " +
                                o.labelList().take(4).joinToString(", ").ifEmpty { "no labels" }
                        )
                    }
                    if (matches.size > OFFLINE_MAX_MATCHES) {
                        append("...and ${matches.size - OFFLINE_MAX_MATCHES} more.")
                    }
                }
            }
        }.trim()
        return AiAnswer(text, offline = true)
    }

    private fun offlineSingle(question: String, obs: ImageObservation): AiAnswer {
        val t = tokens(question)
        val text = buildString {
            appendLine("Offline mode - no Gemini API key saved. Here is what was detected on-device:")
            appendLine()
            appendLine("File: ${obs.displayName}")
            appendLine("Category: ${obs.category}")
            appendLine("Folder: ${obs.bucketName}")
            appendLine("Resolution: ${obs.width}x${obs.height}")
            appendLine("Labels: ${obs.labelList().joinToString(", ").ifEmpty { "none above 55% confidence" }}")
            if (obs.ocrText.isBlank()) {
                append("Text: none detected")
            } else {
                val lines = obs.ocrText.lines()
                val hits = if (t.isEmpty()) emptyList()
                else lines.filter { line -> t.any { line.lowercase(Locale.ROOT).contains(it) } }
                if (hits.isNotEmpty()) {
                    appendLine("Text lines matching your question:")
                    hits.take(8).forEach { appendLine("- $it") }
                } else {
                    appendLine("Text found:")
                    append(obs.ocrText.take(600))
                }
            }
        }.trim()
        return AiAnswer(text, offline = true)
    }

    // ---------------------------------------------------------------- helpers

    private fun formatDate(sec: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(sec * 1000))

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1_048_576 -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private companion object {
        const val MAX_IMAGE_SIDE = 1024
        const val JPEG_QUALITY = 82
        const val MAX_IMAGES_IN_PROMPT = 45
        const val OCR_SNIPPET = 200
        const val OFFLINE_MAX_MATCHES = 15

        const val SYSTEM_PROMPT =
            "You are SCICC-OMEGA Vision, an assistant that answers questions about the user's phone photos. " +
                "Use the supplied metadata, on-device ML Kit labels and OCR text, and look at the attached image when present. " +
                "Be concise and accurate, and say so when the information is not enough. " +
                "If web search is available, use it only for facts outside the gallery."

        val STOP_WORDS = setOf(
            "the", "and", "for", "with", "what", "which", "how", "many", "show", "find", "all",
            "any", "are", "there", "images", "image", "photos", "photo", "pictures", "picture",
            "have", "has", "that", "this", "from", "about", "tell", "list", "give", "does", "did",
            "can", "you", "your", "please", "where", "when", "who", "them", "they", "these",
            "those", "into", "were", "was", "been", "not", "but", "gallery", "phone", "much"
        )
    }
}
