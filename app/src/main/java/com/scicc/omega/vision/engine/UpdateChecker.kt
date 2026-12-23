package com.scicc.omega.vision.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class UpdateInfo(val build: Int, val apkUrl: String)

/**
 * Looks for a newer GitHub release (tag build-N). The APK link is only accepted when it points at
 * this project's own release downloads. Android itself refuses to install an update that is not
 * signed with the same key as the installed app.
 */
object UpdateChecker {
    private const val RELEASE_API =
        "https://api.github.com/repos/pankajvermz/scicc-omega-vision/releases/latest"
    private const val DOWNLOAD_PREFIX =
        "https://github.com/pankajvermz/scicc-omega-vision/releases/download/"

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun check(currentBuild: Int): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(RELEASE_API)
                .header("Accept", "application/vnd.github+json")
                .build()
            http.newCall(request).execute().use { response -> parse(response.isSuccessful, response.body?.string(), currentBuild) }
        } catch (e: Exception) {
            null
        }
    }

    private fun parse(ok: Boolean, body: String?, currentBuild: Int): UpdateInfo? {
        if (!ok || body == null) return null
        val json = JSONObject(body)
        val build = json.optString("tag_name").removePrefix("build-").toIntOrNull() ?: return null
        if (build <= currentBuild) return null
        val assets = json.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val url = assets.getJSONObject(i).optString("browser_download_url")
            if (url.startsWith(DOWNLOAD_PREFIX) && url.endsWith(".apk")) return UpdateInfo(build, url)
        }
        return null
    }
}
