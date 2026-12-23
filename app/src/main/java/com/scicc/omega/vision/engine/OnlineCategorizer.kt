package com.scicc.omega.vision.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.util.Base64
import com.scicc.omega.vision.data.CategoryNames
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
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Online second opinion for photos the offline classifier left in Uncategorized.
 * Returns a validated category name, "Uncategorized" when the image is unclear, or null on any
 * network/format problem (so the photo is simply tried again next time).
 */
class OnlineCategorizer(private val context: Context) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun suggest(apiKey: String, obs: ImageObservation, existing: List<String>): String? =
        withContext(Dispatchers.IO) {
            try {
                val base64 = encode(Uri.parse(obs.uri))
                if (base64 == null) {
                    null
                } else {
                    val prompt = "Classify this photo into exactly ONE gallery category.\n" +
                        "Existing categories: ${existing.joinToString(", ").ifEmpty { "none yet" }}.\n" +
                        "Choose an existing category only if it truly fits. If none fits, invent a short new " +
                        "category name of 1-3 words. If the image is unclear, answer Uncategorized.\n" +
                        "Rules: only use an animal category if an animal is visible; only use a vehicle " +
                        "category if a vehicle is visible; photos of several people together are group " +
                        "photos; family photos go to a family/people category.\n" +
                        "On-device labels: ${obs.labelList().joinToString(", ").ifEmpty { "none" }}.\n" +
                        "Reply with ONLY the category name."
                    val parts = JSONArray()
                        .put(JSONObject().put("text", prompt))
                        .put(
                            JSONObject().put(
                                "inline_data",
                                JSONObject().put("mime_type", "image/jpeg").put("data", base64)
                            )
                        )
                    val body = JSONObject()
                        .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                        .put("generationConfig", JSONObject().put("temperature", 0))
                    val request = Request.Builder()
                        .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent")
                        .header("x-goog-api-key", apiKey)
                        .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    http.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            null
                        } else {
                            val text = JSONObject(response.body?.string().orEmpty())
                                .optJSONArray("candidates")?.optJSONObject(0)
                                ?.optJSONObject("content")?.optJSONArray("parts")
                                ?.optJSONObject(0)?.optString("text")
                            CategoryNames.cleanCategory(text)
                        }
                    }
                }
            } catch (e: Exception) {
                null
            }
        }

    private fun encode(uri: Uri): String? {
        val loaded = ImageLoader.load(context, uri, MAX_SIDE) ?: return null
        var bitmap = loaded.bitmap
        if (loaded.rotation != 0) {
            val m = Matrix().apply { postRotate(loaded.rotation.toFloat()) }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
            if (rotated !== bitmap) bitmap.recycle()
            bitmap = rotated
        }
        val longest = max(bitmap.width, bitmap.height)
        if (longest > MAX_SIDE) {
            val scale = MAX_SIDE.toFloat() / longest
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
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
        bitmap.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private companion object {
        const val MAX_SIDE = 768
    }
}
