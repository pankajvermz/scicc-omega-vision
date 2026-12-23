package com.scicc.omega.vision.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

/** The only Gemini model this app talks to. */
const val GEMINI_MODEL = "gemini-3.5-flash-lite"

/** Every Gemini problem ends up as one of these, with a message that is safe to show the user. */
class GeminiException(
    val kind: Kind,
    val httpCode: Int,
    message: String,
    val retryAfterMs: Long = 0L
) : Exception(message) {
    enum class Kind { NO_KEY, AUTH, RATE_LIMIT, MODEL, BAD_REQUEST, SERVER, NETWORK, BLOCKED, EMPTY }

    /** Worth another attempt after a short wait. */
    val retryable: Boolean
        get() = kind == Kind.RATE_LIMIT || kind == Kind.SERVER || kind == Kind.NETWORK

    /** Every following request would fail the same way, so a batch should stop. */
    val stopsBatch: Boolean
        get() = kind == Kind.NO_KEY || kind == Kind.AUTH || kind == Kind.MODEL ||
            kind == Kind.RATE_LIMIT || kind == Kind.NETWORK || kind == Kind.SERVER
}

sealed class GeminiPart {
    class Text(val text: String) : GeminiPart()
    class Image(val base64: String, val mime: String = "image/jpeg") : GeminiPart()
}

data class GeminiResult(val text: String, val sources: List<WebSource>)

/**
 * One place for every Gemini request: Interactions API, model [GEMINI_MODEL], a single user turn
 * (a request never ends with a model turn), no sampling parameters, retries with exponential
 * backoff on rate limits / server errors / network errors, and real cancellation.
 */
class GeminiCore(private val http: OkHttpClient = defaultClient()) {

    suspend fun generate(
        apiKey: String,
        system: String?,
        parts: List<GeminiPart>,
        useWebSearch: Boolean,
        maxAttempts: Int = MAX_ATTEMPTS
    ): GeminiResult {
        if (apiKey.isBlank()) {
            throw GeminiException(
                GeminiException.Kind.NO_KEY, 0,
                "No Gemini API key saved. Add one in More > Gemini AI."
            )
        }
        val body = buildBody(system, parts, useWebSearch)
        var attempt = 0
        while (true) {
            attempt++
            try {
                return execute(apiKey, body)
            } catch (e: GeminiException) {
                if (!e.retryable || attempt >= maxAttempts) throw e
                delay(backoffMs(attempt, e.retryAfterMs))
            }
        }
    }

    private fun buildBody(system: String?, parts: List<GeminiPart>, useWebSearch: Boolean): String {
        val input = JSONArray()
        for (p in parts) {
            when (p) {
                is GeminiPart.Text -> input.put(JSONObject().put("type", "text").put("text", p.text))
                is GeminiPart.Image -> input.put(
                    JSONObject().put("type", "image").put("data", p.base64).put("mime_type", p.mime)
                )
            }
        }
        val body = JSONObject()
            .put("model", GEMINI_MODEL)
            .put("input", input)
            .put("store", false)
        if (!system.isNullOrBlank()) body.put("system_instruction", system)
        if (useWebSearch) {
            body.put("tools", JSONArray().put(JSONObject().put("type", "google_search")))
        }
        return body.toString()
    }

    private suspend fun execute(apiKey: String, json: String): GeminiResult = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(URL)
            .header("x-goog-api-key", apiKey)
            .header("Api-Revision", API_REVISION)
            .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val response = try {
            http.newCall(request).await()
        } catch (e: IOException) {
            throw GeminiException(
                GeminiException.Kind.NETWORK, 0,
                "Network error: ${e.message ?: "could not reach Gemini"}. Check your connection."
            )
        }
        response.use { r ->
            val raw = try {
                r.body?.string().orEmpty()
            } catch (e: IOException) {
                throw GeminiException(
                    GeminiException.Kind.NETWORK, 0,
                    "Network error while reading the answer: ${e.message ?: "connection lost"}."
                )
            }
            if (!r.isSuccessful) throw httpError(r.code, raw, r.header("Retry-After"))
            parse(raw)
        }
    }

    private fun httpError(code: Int, raw: String, retryAfter: String?): GeminiException {
        val message = try {
            JSONObject(raw).getJSONObject("error").optString("message")
        } catch (e: Exception) {
            ""
        }.take(300)
        val retryMs = (retryAfter?.trim()?.toLongOrNull() ?: 0L).coerceIn(0L, 30L) * 1000L
        val keyProblem = message.contains("API key", ignoreCase = true)
        return when {
            code == 401 || code == 403 || (code == 400 && keyProblem) -> GeminiException(
                GeminiException.Kind.AUTH, code,
                "Gemini rejected the API key (HTTP $code). Check the key in More > Gemini AI. $message".trim()
            )
            code == 429 -> GeminiException(
                GeminiException.Kind.RATE_LIMIT, code,
                "Gemini rate limit reached (HTTP 429). Try again in a minute. $message".trim(),
                retryMs
            )
            code == 404 -> GeminiException(
                GeminiException.Kind.MODEL, code,
                "Gemini model or endpoint not available (HTTP 404) for $GEMINI_MODEL. $message".trim()
            )
            code in 500..599 -> GeminiException(
                GeminiException.Kind.SERVER, code,
                "Gemini is temporarily unavailable (HTTP $code). $message".trim(),
                retryMs
            )
            else -> GeminiException(
                GeminiException.Kind.BAD_REQUEST, code,
                "Gemini request failed (HTTP $code). $message".trim()
            )
        }
    }

    private fun parse(raw: String): GeminiResult {
        val json = try {
            JSONObject(raw)
        } catch (e: JSONException) {
            throw GeminiException(GeminiException.Kind.EMPTY, 200, "Gemini sent an answer the app could not read.")
        }
        val text = StringBuilder()
        val sources = LinkedHashMap<String, WebSource>()

        fun readBlocks(blocks: JSONArray?) {
            if (blocks == null) return
            for (i in 0 until blocks.length()) {
                val block = blocks.optJSONObject(i) ?: continue
                val t = block.optString("text")
                if (t.isNotEmpty() && (block.optString("type").let { it.isEmpty() || it == "text" })) {
                    text.append(t)
                }
                val notes = block.optJSONArray("annotations") ?: continue
                for (j in 0 until notes.length()) {
                    val n = notes.optJSONObject(j) ?: continue
                    if (n.optString("type") != "url_citation") continue
                    val url = n.optString("url")
                    if (url.startsWith("http") && url !in sources) {
                        sources[url] = WebSource(n.optString("title").ifBlank { url }, url)
                    }
                }
            }
        }

        val steps = json.optJSONArray("steps")
        if (steps != null) {
            for (i in 0 until steps.length()) {
                val step = steps.optJSONObject(i) ?: continue
                if (step.optString("type") == "model_output") readBlocks(step.optJSONArray("content"))
            }
        }
        if (text.isEmpty()) readBlocks(json.optJSONArray("outputs"))
        if (text.isEmpty()) text.append(json.optString("output_text"))

        val answer = text.toString().trim()
        if (answer.isEmpty()) {
            val reason = json.optJSONObject("error")?.optString("message").orEmpty()
            throw GeminiException(
                GeminiException.Kind.EMPTY, 200,
                if (reason.isNotBlank()) "Gemini returned no answer: $reason"
                else "Gemini returned an empty answer. Try rephrasing the question."
            )
        }
        return GeminiResult(answer, sources.values.toList())
    }

    private fun backoffMs(attempt: Int, retryAfterMs: Long): Long {
        val exp = minOf(16_000L, 1_000L shl (attempt - 1))
        return maxOf(exp + Random.nextLong(0, 500), retryAfterMs)
    }

    /** Suspends until the response arrives; cancelling the coroutine cancels the HTTP call. */
    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response) else response.close()
            }
        })
    }

    companion object {
        const val URL = "https://generativelanguage.googleapis.com/v1beta/interactions"
        const val API_REVISION = "2026-05-20"
        const val MAX_ATTEMPTS = 4

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
