package com.scicc.omega.vision.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class WikiHit(val title: String, val extract: String, val url: String)

/**
 * Online help that needs no account and no API key:
 *  - Wikipedia (official, keyless MediaWiki / REST APIs) for encyclopedia facts.
 *  - Pollinations free anonymous text endpoint (text only: it cannot see pixels, 1 request per ~45 s,
 *    about 100 replies a day per IP, best effort). Never used without the user's consent.
 *
 * A blocked or rate limited service is never retried until its Retry-After time has passed.
 */
object KeylessEngine {
    private const val PREFS = "scicc_keyless"
    private const val KEY_CONSENT = "online_help"
    private const val UA = "SCICC-OmegaVision/1.0 (Android photo gallery assistant)"
    private const val TEXT_ENDPOINT = "https://text.pollinations.ai/"

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(75, TimeUnit.SECONDS)
        .build()

    @Volatile private var textBlockedUntilMs = 0L

    fun hasConsent(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_CONSENT, false)

    fun setConsent(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_CONSENT, value).apply()
    }

    /** Milliseconds until the free text service may be called again (0 = available). */
    fun textBlockedForMs(): Long = (textBlockedUntilMs - System.currentTimeMillis()).coerceAtLeast(0L)

    /** Top Wikipedia articles for [query]. Returns an empty list on any failure. */
    suspend fun wikipedia(query: String, limit: Int = 2): List<WikiHit> {
        if (query.isBlank()) return emptyList()
        return try {
            val searchUrl = "https://en.wikipedia.org/w/api.php".toHttpUrl().newBuilder()
                .addQueryParameter("action", "query")
                .addQueryParameter("list", "search")
                .addQueryParameter("srsearch", query)
                .addQueryParameter("srlimit", limit.toString())
                .addQueryParameter("format", "json")
                .build()
            val titles = JSONObject(get(searchUrl.toString()))
                .getJSONObject("query").getJSONArray("search")
            val hits = ArrayList<WikiHit>()
            for (i in 0 until titles.length()) {
                val title = titles.getJSONObject(i).optString("title")
                if (title.isBlank()) continue
                val summaryUrl = "https://en.wikipedia.org/api/rest_v1/page/summary/".toHttpUrl().newBuilder()
                    .addPathSegment(title.replace(' ', '_')).build()
                val s = JSONObject(get(summaryUrl.toString()))
                val extract = s.optString("extract").trim()
                if (extract.isEmpty()) continue
                val page = s.optJSONObject("content_urls")?.optJSONObject("desktop")?.optString("page")
                    ?: "https://en.wikipedia.org/wiki/${title.replace(' ', '_')}"
                hits += WikiHit(title, extract.take(700), page)
            }
            hits
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** One free text completion. Throws [GeminiException] (with HTTP code) when unavailable. */
    suspend fun complete(system: String, prompt: String): String {
        val wait = textBlockedForMs()
        if (wait > 0) throw GeminiException("Free online AI is resting for about ${wait / 1000 + 1}s.", 429)
        val body = JSONObject().put(
            "messages",
            JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", prompt.take(14_000)))
        ).toString()
        val request = Request.Builder().url(TEXT_ENDPOINT).header("User-Agent", UA)
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        try {
            return runInterruptible(Dispatchers.IO) {
                http.newCall(request).execute().use { r ->
                    val raw = r.body?.string().orEmpty().trim()
                    when {
                        r.isSuccessful && raw.isNotEmpty() -> raw
                        r.code == 402 || r.code == 429 -> {
                            val ra = r.header("Retry-After")?.trim()?.toLongOrNull() ?: 60L
                            textBlockedUntilMs = System.currentTimeMillis() + ra.coerceIn(45L, 86_400L) * 1000L
                            throw GeminiException("Free online AI limit reached (HTTP ${r.code}).", r.code)
                        }
                        r.code in 500..599 -> {
                            textBlockedUntilMs = System.currentTimeMillis() + 60_000L
                            throw GeminiException("Free online AI is unavailable (HTTP ${r.code}).", r.code)
                        }
                        else -> throw GeminiException("Free online AI refused the request (HTTP ${r.code}).", r.code, fatal = true)
                    }
                }
            }
        } catch (e: IOException) {
            throw GeminiException("No connection to the free online AI (${e.javaClass.simpleName}).")
        }
    }

    private suspend fun get(url: String): String = runInterruptible(Dispatchers.IO) {
        val req = Request.Builder().url(url).header("User-Agent", UA).build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            r.body?.string().orEmpty()
        }
    }
}
