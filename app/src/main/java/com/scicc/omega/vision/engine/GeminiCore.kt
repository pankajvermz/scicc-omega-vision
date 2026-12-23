package com.scicc.omega.vision.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.CancellationException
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
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min

/** A Gemini failure with a message that is safe to show to the user. */
class GeminiException(
    message: String,
    val httpCode: Int = 0,
    /** True when retrying cannot help (bad key, unknown model, rejected request). */
    val fatal: Boolean = false
) : Exception(message)

object GeminiConfig {
    const val MODEL = "gemini-3.5-flash-lite"
    const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/interactions"
    const val API_REVISION = "2026-05-20"
}

/**
 * The single place that talks to Gemini (Interactions API).
 *
 * - One request is one user turn: `input` never ends with a model role.
 * - No sampling parameters (temperature, top_p, top_k, penalties) are ever sent.
 * - Retries with exponential backoff / Retry-After on 429 and 5xx and on network errors.
 * - Cancelling the calling coroutine cancels the in-flight HTTP call.
 */
class GeminiCore(private val context: Context) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .build()

    /** Sends [input] (text and image items) and returns the parsed answer. Throws [GeminiException]. */
    suspend fun interact(
        apiKey: String,
        systemInstruction: String?,
        input: JSONArray,
        useWebSearch: Boolean = false
    ): AiAnswer {
        if (apiKey.isBlank()) throw GeminiException("No Gemini API key saved. Add it in More > Gemini AI.", fatal = true)
        val body = JSONObject()
            .put("model", GeminiConfig.MODEL)
            .put("input", input)
            .put("store", false)
        if (!systemInstruction.isNullOrBlank()) body.put("system_instruction", systemInstruction)
        if (useWebSearch) {
            body.put("tools", JSONArray().put(JSONObject().put("type", "google_search")))
        }
        val payload = body.toString()

        var attempt = 0
        var lastError: GeminiException? = null
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            val request = Request.Builder()
                .url(GeminiConfig.ENDPOINT)
                .header("x-goog-api-key", apiKey)
                .header("Api-Revision", GeminiConfig.API_REVISION)
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            var waitMs = backoff(attempt)
            try {
                val response = http.newCall(request).await()
                response.use { r ->
                    val raw = withContext(Dispatchers.IO) { r.body?.string().orEmpty() }
                    if (r.isSuccessful) return parse(raw, useWebSearch)
                    val err = httpError(r.code, raw, attempt)
                    if (err.fatal || !isRetryable(r.code)) throw err
                    lastError = err
                    r.header("Retry-After")?.trim()?.toLongOrNull()?.let {
                        waitMs = max(waitMs, min(it, 60L) * 1000L)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: GeminiException) {
                if (e.fatal || e.httpCode !in RETRYABLE_CODES) throw e
                lastError = e
            } catch (e: IOException) {
                lastError = GeminiException(
                    "Network error: ${e.message ?: "could not reach Gemini"}. Check your connection."
                )
            }
            if (attempt < MAX_ATTEMPTS) delay(waitMs)
        }
        throw lastError ?: GeminiException("Gemini request failed.")
    }

    private fun backoff(attempt: Int): Long =
        min(1000L shl (attempt - 1), 16_000L) + (0..400).random()

    private fun isRetryable(code: Int) = code in RETRYABLE_CODES

    private fun httpError(code: Int, raw: String, attempt: Int): GeminiException {
        val detail = try {
            JSONObject(raw).getJSONObject("error").optString("message")
        } catch (e: Exception) {
            ""
        }
        return when (code) {
            400 -> GeminiException("Gemini rejected the request (HTTP 400). $detail".trim(), code, fatal = true)
            401, 403 -> GeminiException(
                "Gemini refused the API key (HTTP $code). Check the key in More > Gemini AI. $detail".trim(),
                code, fatal = true
            )
            404 -> GeminiException(
                "Gemini model ${GeminiConfig.MODEL} was not found (HTTP 404). $detail".trim(),
                code, fatal = true
            )
            429 -> GeminiException(
                "Gemini rate limit reached (HTTP 429)" +
                    (if (attempt >= MAX_ATTEMPTS) " after $attempt tries. Wait a minute and retry." else "."),
                code
            )
            in 500..599 -> GeminiException("Gemini is temporarily unavailable (HTTP $code). $detail".trim(), code)
            else -> GeminiException("Gemini request failed (HTTP $code). $detail".trim(), code, fatal = true)
        }
    }

    private fun parse(raw: String, useWebSearch: Boolean): AiAnswer {
        val json = try {
            JSONObject(raw)
        } catch (e: Exception) {
            throw GeminiException("Gemini returned an unreadable response.")
        }
        val text = StringBuilder()
        val sources = LinkedHashMap<String, WebSource>()
        val steps = json.optJSONArray("steps")
        if (steps != null) {
            for (i in 0 until steps.length()) {
                val step = steps.optJSONObject(i) ?: continue
                if (step.optString("type") != "model_output") continue
                val content = step.optJSONArray("content") ?: continue
                for (j in 0 until content.length()) {
                    val block = content.optJSONObject(j) ?: continue
                    if (block.optString("type") != "text") continue
                    if (text.isNotEmpty()) text.append('\n')
                    text.append(block.optString("text"))
                    val annotations = block.optJSONArray("annotations") ?: continue
                    for (k in 0 until annotations.length()) {
                        val a = annotations.optJSONObject(k) ?: continue
                        if (a.optString("type") != "url_citation") continue
                        val url = a.optString("url")
                        if (url.isNotBlank() && url !in sources) {
                            sources[url] = WebSource(a.optString("title").ifBlank { url }, url)
                        }
                    }
                }
            }
        }
        var answer = text.toString().trim()
        if (answer.isEmpty()) answer = json.optString("output_text").trim()
        if (answer.isEmpty()) {
            val status = json.optString("status")
            throw GeminiException(
                if (status.isNotBlank() && status != "completed") "Gemini returned no answer (status: $status)."
                else "Gemini returned an empty answer."
            )
        }
        return AiAnswer(answer, sources.values.toList(), usedWebSearch = useWebSearch && sources.isNotEmpty())
    }

    // ---------------------------------------------------------------- images

    fun textItem(text: String): JSONObject = JSONObject().put("type", "text").put("text", text)

    fun imageItem(base64: String): JSONObject =
        JSONObject().put("type", "image").put("data", base64).put("mime_type", "image/jpeg")

    /** Rotated, downscaled JPEG as base64, or null when the file cannot be read. */
    fun encodeImage(uri: Uri, maxSide: Int, quality: Int = 80): String? {
        val loaded = ImageLoader.load(context, uri, maxSide) ?: return null
        var bitmap = loaded.bitmap
        if (loaded.rotation != 0) {
            val m = Matrix().apply { postRotate(loaded.rotation.toFloat()) }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
            if (rotated !== bitmap) bitmap.recycle()
            bitmap = rotated
        }
        val longest = max(bitmap.width, bitmap.height)
        if (longest > maxSide) {
            val scale = maxSide.toFloat() / longest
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
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        bitmap.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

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

    private companion object {
        const val MAX_ATTEMPTS = 4
        val RETRYABLE_CODES = setOf(429, 500, 502, 503, 504)
    }
}
