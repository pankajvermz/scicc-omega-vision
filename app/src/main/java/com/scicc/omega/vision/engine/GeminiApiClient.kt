package com.scicc.omega.vision.engine

import android.content.Context
import android.net.Uri
import com.scicc.omega.vision.data.ImageObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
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

/** Finds web links and domains in OCR text. */
object LinkExtractor {
    private val pattern = Regex(
        "(?<![@\\w.-])(?:https?://[^\\s<>\"')\\]]+|www\\.[^\\s<>\"')\\]]+|" +
            "[a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.(?:com|org|net|io|in|co|ai|app|dev|me|info|gov|edu|ly|tv|xyz|" +
            "online|site|store|shop|news|ru|de|uk|us)(?:/[^\\s<>\"')\\]]*)?)",
        RegexOption.IGNORE_CASE
    )

    fun links(text: String): List<String> =
        pattern.findAll(text).map { it.value.trimEnd('.', ',', ';', ':', '!', '?') }
            .filter { it.length >= 4 }.distinct().toList()
}

/**
 * Ask AI. Zero configuration: the answer chain is
 *   1. Gemini (only when the user optionally saved a key, and it is not cooling down),
 *   2. free online help (Wikipedia + a free text AI over the stored image records; needs one-time consent),
 *   3. a local search of the stored analysis (always available, works offline).
 * Gemini 429 / 5xx / network errors never surface as a dead end; they fall through to the next step.
 */
class GeminiApiClient(private val context: Context) {

    private val core = GeminiCore(context)

    suspend fun ask(
        apiKey: String,
        useWebSearch: Boolean,
        question: String,
        scopeLabel: String,
        scope: List<ImageObservation>,
        galleryTotal: Int
    ): AiAnswer {
        consentCommand(question)?.let { return it }
        if (scope.isEmpty()) return AiAnswer("There are no analyzed images in this scope yet.", offline = true)
        if (apiKey.isBlank()) return fallback(question, scopeLabel, scope, "no Gemini key needed or saved")

        val cooldownLeftMs = cooldownUntilMs - System.currentTimeMillis()
        if (cooldownLeftMs > 0) {
            return fallback(
                question, scopeLabel, scope,
                "Gemini is cooling down after a rate limit (about ${(cooldownLeftMs / 1000) + 1}s left)"
            )
        }

        return try {
            askGemini(apiKey, useWebSearch, question, scopeLabel, scope, galleryTotal)
        } catch (e: CancellationException) {
            throw e
        } catch (e: GeminiException) {
            if (e.httpCode == 429) cooldownUntilMs = System.currentTimeMillis() + COOLDOWN_MS
            fallback(question, scopeLabel, scope, e.message ?: "Gemini unavailable")
        } catch (e: Exception) {
            fallback(question, scopeLabel, scope, "Gemini failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    // ---------------------------------------------------------------- consent by chat

    private fun consentCommand(question: String): AiAnswer? {
        val q = question.trim()
        return when {
            ENABLE_CMD.containsMatchIn(q) -> {
                KeylessEngine.setConsent(context, true)
                AiAnswer(
                    "Online help is ON. When you ask a question, the app may send your question, the text stored " +
                        "about the matching images (OCR text, labels, summaries, file names) to the free Pollinations text AI, " +
                        "and a few keywords to Wikipedia. Photo pixels are never uploaded. " +
                        "The free service is best effort and limited (about 1 request per 45 seconds and ~100 a day); " +
                        "when it is busy the app answers locally. Type \"disable online help\" to turn it off.",
                    offline = true
                )
            }
            DISABLE_CMD.containsMatchIn(q) -> {
                KeylessEngine.setConsent(context, false)
                AiAnswer("Online help is OFF. Nothing is sent anywhere; answers come from your on-device index.", offline = true)
            }
            else -> null
        }
    }

    // ---------------------------------------------------------------- fallback chain

    private suspend fun fallback(
        question: String,
        label: String,
        scope: List<ImageObservation>,
        reason: String
    ): AiAnswer {
        val localAnswer = local(question, label, scope, reason)
        if (!KeylessEngine.hasConsent(context)) {
            return localAnswer.copy(text = localAnswer.text + "\n\n" + CONSENT_HINT)
        }
        val wait = KeylessEngine.textBlockedForMs()
        if (wait > 0) {
            return localAnswer.copy(
                text = localAnswer.text + "\n\nFree online AI is resting (provider limit), about ${wait / 1000 + 1}s left."
            )
        }
        return try {
            onlineText(question, label, scope)
        } catch (e: CancellationException) {
            throw e
        } catch (e: GeminiException) {
            localAnswer.copy(text = localAnswer.text + "\n\nFree online AI was not used: ${e.message}")
        } catch (e: Exception) {
            localAnswer.copy(text = localAnswer.text + "\n\nFree online AI was not used: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Text-only reasoning over stored records (+ Wikipedia facts). It cannot see pixels, and says so. */
    private suspend fun onlineText(question: String, label: String, scope: List<ImageObservation>): AiAnswer {
        val t = tokens(question)
        val ordered = rank(question, scope)
        val single = scope.size == 1
        val shown = ordered.take(if (single) 1 else 12)
        val breakdown = scope.flatMap { it.categories() }.groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }.take(10)

        val wikiQuery = (t + if (single) shown[0].keywordList().take(2) else emptyList()).take(6).joinToString(" ")
        val wanted = single || KNOWLEDGE.containsMatchIn(question)
        val wiki = if (wanted) KeylessEngine.wikipedia(wikiQuery) else emptyList()

        val prompt = buildString {
            appendLine("Scope: $label (${scope.size} image(s)).")
            if (!single) {
                appendLine("Category counts (exact):")
                breakdown.forEach { appendLine("- ${it.key}: ${it.value}") }
            }
            appendLine("Stored records of the most relevant images:")
            shown.forEachIndexed { i, o -> appendLine(record(i + 1, o, if (single) 1200 else 250)) }
            if (wiki.isNotEmpty()) {
                appendLine("Wikipedia extracts:")
                wiki.forEach { appendLine("- ${it.title}: ${it.extract}") }
            }
            appendLine("User question: $question")
        }
        val reply = KeylessEngine.complete(ONLINE_SYSTEM_PROMPT, prompt)
        val footer = "\n\n(Free online AI, text only: based on stored image descriptions, not on the picture itself." +
            (if (wiki.isNotEmpty()) " Wikipedia was searched for facts." else "") + ")"
        return AiAnswer(
            reply + footer,
            sources = wiki.map { WebSource(it.title + " - Wikipedia", it.url) },
            usedWebSearch = wiki.isNotEmpty()
        )
    }

    private suspend fun askGemini(
        apiKey: String,
        useWebSearch: Boolean,
        question: String,
        scopeLabel: String,
        scope: List<ImageObservation>,
        galleryTotal: Int
    ): AiAnswer {
        val t = tokens(question)
        val ordered = rank(question, scope)
        val single = scope.size == 1
        val recordLimit = if (scope.size <= SMALL_SCOPE) scope.size else MAX_RECORDS
        val shown = ordered.take(recordLimit)
        val ocrLimit = when {
            single -> 2000
            scope.size <= SMALL_SCOPE -> 700
            else -> 220
        }

        val thumbs: List<ImageObservation> = when {
            single -> shown
            scope.size <= MAX_THUMBS -> shown
            isVisualQuestion(question) || t.isEmpty() -> shown.take(MAX_THUMBS)
            else -> shown.filter { score(it, t) > 0 }.take(MAX_THUMBS)
        }

        val breakdown = scope.flatMap { it.categories() }.groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }
        val links = LinkedHashMap<String, MutableList<String>>()
        for (o in ordered) {
            for (l in LinkExtractor.links(o.ocrText)) links.getOrPut(l.lowercase(Locale.ROOT)) { mutableListOf() }.add(o.displayName)
        }

        val prompt = buildString {
            appendLine("Scope: $scopeLabel (${scope.size} image(s); the whole gallery has $galleryTotal analyzed images).")
            appendLine("Answer from the stored analysis records below first. Refer to images by number and file name.")
            if (!single) {
                appendLine("Category breakdown for this scope (exact counts):")
                breakdown.take(25).forEach { appendLine("- ${it.key}: ${it.value}") }
            }
            if (links.isNotEmpty()) {
                appendLine("Links/sites found in the OCR text of this scope (exact, with the images they appear in):")
                links.entries.take(MAX_LINKS).forEach { (l, names) ->
                    appendLine("- $l  [${names.distinct().take(3).joinToString(", ")}]")
                }
            }
            if (shown.size < scope.size) {
                appendLine("Records for the ${shown.size} images most relevant to the question (of ${scope.size}):")
            } else {
                appendLine("Records:")
            }
            shown.forEachIndexed { i, o ->
                appendLine(record(i + 1, o, ocrLimit))
            }
        }

        val input = JSONArray().put(core.textItem(prompt))
        for (o in thumbs) {
            val side = if (single) SINGLE_SIDE else THUMB_SIDE
            val b64 = withContext(Dispatchers.IO) { core.encodeImage(Uri.parse(o.uri), side, if (single) 82 else 70) }
                ?: continue
            val number = shown.indexOf(o) + 1
            input.put(core.textItem("Image $number: ${o.displayName}"))
            input.put(core.imageItem(b64))
        }
        input.put(core.textItem("User question: $question"))
        return core.interact(apiKey, SYSTEM_PROMPT, input, useWebSearch)
    }

    /** Optional AI query expansion for search: related words and synonyms. */
    suspend fun expandQuery(apiKey: String, query: String): List<String> {
        val input = JSONArray().put(
            core.textItem(
                "A user searches their photo gallery for: \"$query\". Reply with ONLY a JSON array of up to 8 " +
                    "short related search words or synonyms (strings), no markdown."
            )
        )
        val text = core.interact(apiKey, "You expand photo search queries. Answer with a JSON array only.", input).text
        return try {
            val arr = JSONArray(text.substring(text.indexOf('['), text.lastIndexOf(']') + 1))
            List(arr.length()) { arr.optString(it).trim() }.filter { it.isNotEmpty() }.take(8)
        } catch (e: Exception) {
            throw GeminiException("Gemini returned search words that could not be read.")
        }
    }

    // ---------------------------------------------------------------- records

    private fun record(n: Int, o: ImageObservation, ocrLimit: Int): String = buildString {
        append("$n. file: ${o.displayName} | folder: ${o.bucketName} | date: ${formatDate(o.dateAddedSec)}")
        append(" | category: ${o.categories().joinToString(" + ")}")
        if (o.summary.isNotBlank()) append(" | summary: ${o.summary}")
        val kw = o.keywordList()
        if (kw.isNotEmpty()) append(" | keywords: ${kw.joinToString(", ")}")
        if (o.objectsAndScenes.isNotBlank()) append(" | objects/scenes: ${o.objectsAndScenes}")
        val ocr = o.ocrText.replace('\n', ' ').take(ocrLimit)
        append(" | text in image: ${ocr.ifBlank { "none" }}")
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
        val kw = (o.keywordsJson + " " + o.rawLabels).lowercase(Locale.ROOT)
        val sum = (o.summary + " " + o.objectsAndScenes).lowercase(Locale.ROOT)
        var s = 0.0
        for (t in tokens) {
            if (name.contains(t)) s += 3.0
            if (category.contains(t)) s += 2.0
            if (kw.contains(t)) s += 2.5
            if (sum.contains(t)) s += 1.5
            if (ocr.contains(t)) s += 1.0
        }
        return s
    }

    private fun rank(question: String, all: List<ImageObservation>): List<ImageObservation> {
        val t = tokens(question)
        return all.sortedWith(
            compareByDescending<ImageObservation> { score(it, t) }.thenByDescending { it.dateAddedSec }
        )
    }

    private fun isVisualQuestion(q: String): Boolean = VISUAL.containsMatchIn(q)

    // ---------------------------------------------------------------- local answers

    private fun local(question: String, label: String, scope: List<ImageObservation>, reason: String): AiAnswer =
        if (scope.size == 1) offlineSingle(question, scope[0], reason) else offlineScope(question, label, scope, reason)

    private fun offlineScope(question: String, label: String, all: List<ImageObservation>, reason: String): AiAnswer {
        val t = tokens(question)
        val breakdown = all.flatMap { it.categories() }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
        val wantsLinks = LINK_WORDS.containsMatchIn(question)
        val text = buildString {
            appendLine("Answered locally from your stored image index ($reason).")
            appendLine()
            appendLine("Scope: $label - ${all.size} analyzed images.")
            appendLine("Categories:")
            breakdown.take(20).forEach { appendLine("- ${it.key}: ${it.value}") }
            appendLine()
            if (wantsLinks) {
                val found = LinkedHashMap<String, MutableList<String>>()
                all.forEach { o -> LinkExtractor.links(o.ocrText).forEach { found.getOrPut(it) { mutableListOf() }.add(o.displayName) } }
                if (found.isEmpty()) appendLine("No links or sites were found in the text of these images.")
                else {
                    appendLine("${found.size} link(s)/site(s) found in image text:")
                    found.entries.take(60).forEach { (l, n) -> appendLine("- $l  [${n.distinct().take(3).joinToString(", ")}]") }
                }
                appendLine()
            }
            if (t.isEmpty()) {
                appendLine("Most recent images in this scope:")
                all.sortedByDescending { it.dateAddedSec }.take(OFFLINE_MAX_MATCHES).forEachIndexed { i, o ->
                    appendLine("${i + 1}. ${o.displayName} - ${o.categories().first()} - " + describe(o))
                }
                if (all.size > OFFLINE_MAX_MATCHES) appendLine("...and ${all.size - OFFLINE_MAX_MATCHES} more.")
                append("Type keywords (for example 'receipt', 'dog', 'beach', or a name in the text) to narrow it down.")
            } else {
                val matches = all.map { it to score(it, t) }.filter { it.second > 0 }
                    .sortedWith(compareByDescending<Pair<ImageObservation, Double>> { it.second }
                        .thenByDescending { it.first.dateAddedSec })
                if (matches.isEmpty()) {
                    append("No images match: ${t.joinToString(", ")}.")
                } else {
                    appendLine("${matches.size} image(s) match: ${t.joinToString(", ")}")
                    matches.take(OFFLINE_MAX_MATCHES).forEachIndexed { i, (o, _) ->
                        appendLine("${i + 1}. ${o.displayName} - ${o.categories().first()} - ${describe(o)}")
                        snippet(o, t)?.let { appendLine("   text: $it") }
                    }
                    if (matches.size > OFFLINE_MAX_MATCHES) append("...and ${matches.size - OFFLINE_MAX_MATCHES} more.")
                }
            }
        }.trim()
        return AiAnswer(text, offline = true)
    }

    private fun describe(o: ImageObservation): String =
        o.summary.ifBlank { o.labelList().filter { !it.startsWith("Why: ") }.take(4).joinToString(", ") }
            .ifBlank { "no description" }

    private fun snippet(o: ImageObservation, t: List<String>): String? {
        val line = o.ocrText.lines().firstOrNull { l -> t.any { l.lowercase(Locale.ROOT).contains(it) } } ?: return null
        return line.trim().take(120)
    }

    private fun offlineSingle(question: String, obs: ImageObservation, reason: String): AiAnswer {
        val t = tokens(question)
        val text = buildString {
            appendLine("Answered locally from the stored analysis ($reason). Here is what is known about this image:")
            appendLine()
            appendLine("File: ${obs.displayName}")
            appendLine("Category: ${obs.categories().joinToString(", ")}")
            appendLine("Folder: ${obs.bucketName}")
            appendLine("Resolution: ${obs.width}x${obs.height}")
            if (obs.summary.isNotBlank()) appendLine("Summary: ${obs.summary}")
            val kw = obs.keywordList().ifEmpty { obs.labelList().filter { !it.startsWith("Why: ") } }
            appendLine("Keywords: ${kw.joinToString(", ").ifEmpty { "none" }}")
            val links = LinkExtractor.links(obs.ocrText)
            if (links.isNotEmpty()) appendLine("Links in text: ${links.joinToString(", ")}")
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

    private fun formatDate(sec: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(sec * 1000))

    private companion object {
        const val SINGLE_SIDE = 1280
        const val THUMB_SIDE = 512
        const val MAX_THUMBS = 6
        const val SMALL_SCOPE = 12
        const val MAX_RECORDS = 60
        const val MAX_LINKS = 80
        const val OFFLINE_MAX_MATCHES = 15
        const val COOLDOWN_MS = 90_000L

        /** Shared across instances: after a 429 Gemini is not called again until this time. */
        @Volatile var cooldownUntilMs: Long = 0L

        val ENABLE_CMD = Regex("\\b(enable|turn on|allow|activate)\\s+online\\s+(help|ai)\\b", RegexOption.IGNORE_CASE)
        val DISABLE_CMD = Regex("\\b(disable|turn off|stop|deactivate)\\s+online\\s+(help|ai)\\b", RegexOption.IGNORE_CASE)
        val KNOWLEDGE = Regex(
            "\\b(what is|what are|who is|identify|explain|meaning|purpose|about|genuine|correct|true|origin|history|medicine|plant|animal|product)\\b",
            RegexOption.IGNORE_CASE
        )

        const val CONSENT_HINT =
            "Want smarter answers with no setup or API key? Type \"enable online help\". That sends your question and the " +
                "text stored about the matching images (OCR, labels, summaries) to a free online AI, and keywords to Wikipedia. " +
                "Photo pixels are never uploaded. Type \"disable online help\" any time."

        const val ONLINE_SYSTEM_PROMPT =
            "You answer questions about a user's phone photos. You CANNOT see the pictures: you only get text records " +
                "(file name, category, summary, keywords, OCR text) and sometimes Wikipedia extracts. Use only that. " +
                "Label each claim as confirmed (stated in the records or extracts) or probable/unverified. " +
                "If the records do not contain enough to answer, say so plainly and never invent facts. " +
                "Refer to images by number and file name. Use the exact counts given. Be concise."

        val VISUAL = Regex(
            "\\b(see|look|looks|show|shows|shown|color|colour|wear|wearing|wears|describe|picture|photo|image|" +
                "background|who|face|people|person|holding|doing|happening|compare|difference)\\b",
            RegexOption.IGNORE_CASE
        )
        val LINK_WORDS = Regex("\\b(link|links|url|urls|site|sites|website|websites|domain|domains|http|www)\\b", RegexOption.IGNORE_CASE)

        const val SYSTEM_PROMPT =
            "You are SCICC-OMEGA Vision, an assistant that answers questions about the user's phone photos. " +
                "You get stored analysis records per image (summary, OCR text, keywords, objects, category) and sometimes thumbnails. " +
                "Ground every answer in those records first, and use the thumbnails for visual details. " +
                "When asked for links, sites or URLs, list every one found in the records' text, with the image it appears in. " +
                "Use the exact counts given for totals. Be concise and accurate, and say so when the information is not enough. " +
                "If web search is available, use it only for facts outside the gallery."

        val STOP_WORDS = setOf(
            "the", "and", "for", "with", "what", "which", "how", "many", "show", "find", "all",
            "any", "are", "there", "images", "image", "photos", "photo", "pictures", "picture",
            "have", "has", "that", "this", "from", "about", "tell", "list", "give", "does", "did",
            "can", "you", "your", "please", "where", "when", "who", "them", "they", "these",
            "those", "into", "were", "was", "been", "not", "but", "gallery", "phone", "much", "got"
        )
    }
}
