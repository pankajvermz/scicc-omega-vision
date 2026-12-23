package com.scicc.omega.vision.engine

import android.content.Context
import android.net.Uri
import com.scicc.omega.vision.data.ImageObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class WebSource(val title: String, val url: String)

data class AiAnswer(
    val text: String,
    val sources: List<WebSource> = emptyList(),
    val usedWebSearch: Boolean = false,
    val offline: Boolean = false
)

/** Ask AI over any set of photos (one, selected, a category, search results, all). */
class GeminiApiClient(private val context: Context, private val core: GeminiCore = GeminiCore()) {

    /**
     * Answers [question] about [images]. The stored records (summary, keywords, OCR text) of the
     * most relevant photos go in the prompt, plus a few thumbnails for visual questions.
     * Throws [GeminiException] on failure; the caller shows it as a banner.
     */
    suspend fun ask(
        apiKey: String,
        useWebSearch: Boolean,
        question: String,
        scopeLabel: String,
        images: List<ImageObservation>
    ): AiAnswer {
        if (apiKey.isBlank()) return offline(question, scopeLabel, images)
        if (images.isEmpty()) return AiAnswer("There are no images in this scope.", offline = true)

        val ranked = ImageSearch.rank(question, images, MAX_RECORDS)
        val single = images.size == 1
        val thumbCount = if (single) 1 else minOf(MAX_THUMBS, ranked.size)
        val side = if (single) 1024 else if (thumbCount <= 4) 512 else 384

        val breakdown = images.groupingBy { it.category }.eachCount().entries.sortedByDescending { it.value }
        val text = buildString {
            appendLine("Scope: $scopeLabel")
            appendLine("Images in scope: ${images.size}")
            if (!single) {
                appendLine("Category breakdown (exact counts):")
                breakdown.take(30).forEach { appendLine("- ${it.key}: ${it.value}") }
            }
            appendLine()
            appendLine("Stored analysis records of the ${ranked.size} most relevant images (use the exact counts above for totals):")
            ranked.forEachIndexed { i, o -> appendLine("${i + 1}. ${record(o)}") }
            appendLine()
            if (thumbCount > 0) appendLine("The first $thumbCount of these images are attached after this text, in the same order.")
        }
        val parts = ArrayList<GeminiPart>()
        parts.add(GeminiPart.Text(text))
        var attached = 0
        withContext(Dispatchers.IO) {
            for (o in ranked.take(thumbCount)) {
                val b64 = ImageEncoder.toJpegBase64(context, Uri.parse(o.uri), side, 75) ?: continue
                attached++
                parts.add(GeminiPart.Text("Attached image ${attached} = record number ${ranked.indexOf(o) + 1} (${o.displayName})"))
                parts.add(GeminiPart.Image(b64))
            }
        }
        // The user's question is always the last part of the single user turn.
        parts.add(GeminiPart.Text("User question: $question"))
        val r = core.generate(apiKey, SYSTEM_PROMPT, parts, useWebSearch)
        return AiAnswer(r.text, r.sources, usedWebSearch = useWebSearch)
    }

    /** Related search terms for a query (optional AI query expansion). Empty on any failure. */
    suspend fun expandQuery(apiKey: String, query: String): List<String> {
        if (apiKey.isBlank()) return emptyList()
        return try {
            val r = core.generate(
                apiKey,
                "Reply with up to 8 lowercase single words or short phrases that a photo about the user's search could be tagged with, comma separated, nothing else.",
                listOf(GeminiPart.Text("Search: $query")), useWebSearch = false, maxAttempts = 2
            )
            r.text.split(',', '\n').map { it.trim().trim('.', '-', '*').lowercase() }
                .filter { it.isNotEmpty() && it.length <= 40 }.take(8)
        } catch (e: GeminiException) {
            emptyList()
        }
    }

    private fun record(o: ImageObservation): String = buildString {
        append("${o.displayName} | folder: ${o.bucketName} | category: ${o.category} | date: ${formatDate(o.dateAddedSec)}")
        if (o.summary.isNotBlank()) append(" | summary: ${o.summary}")
        if (o.keywords.isNotBlank()) append(" | keywords: ${o.keywords.take(200)}")
        else if (o.labelList().isNotEmpty()) append(" | labels: ${o.labelList().joinToString(", ")}")
        if (o.objectsAndScenes.isNotBlank()) append(" | objects: ${o.objectsAndScenes.take(150)}")
        if (o.ocrText.isNotBlank()) append(" | ocr: ${o.ocrText.replace('\n', ' ').take(OCR_SNIPPET)}")
    }

    private fun offline(question: String, scopeLabel: String, images: List<ImageObservation>): AiAnswer {
        val matches = ImageSearch.matches(question, images)
        val text = buildString {
            appendLine("Offline mode - no Gemini API key saved, so this is a local search of the stored records ($scopeLabel, ${images.size} images).")
            appendLine()
            if (matches.isEmpty()) {
                append("No images match. Try keywords such as 'receipt', 'dog' or 'beach'.")
            } else {
                appendLine("${matches.size} image(s) match:")
                matches.take(OFFLINE_MAX).forEachIndexed { i, o ->
                    appendLine("${i + 1}. ${o.displayName} - ${o.category} - " +
                        o.summary.ifBlank { o.labelList().take(4).joinToString(", ").ifEmpty { "no details" } })
                }
                if (matches.size > OFFLINE_MAX) append("...and ${matches.size - OFFLINE_MAX} more.")
            }
        }.trim()
        return AiAnswer(text, offline = true)
    }

    private fun formatDate(sec: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(sec * 1000))

    private companion object {
        const val MAX_RECORDS = 45
        const val MAX_THUMBS = 8
        const val OCR_SNIPPET = 200
        const val OFFLINE_MAX = 15
        const val SYSTEM_PROMPT =
            "You are SCICC-OMEGA Vision, an assistant that answers questions about the user's phone photos. " +
                "Ground your answer in the supplied stored records (summary, keywords, OCR text) first, then in the attached images. " +
                "Be concise and accurate, mention file names when listing photos, and say so when the information is not enough. " +
                "If web search is available, use it only for facts outside the gallery."
    }
}
