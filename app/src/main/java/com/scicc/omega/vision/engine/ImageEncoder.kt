package com.scicc.omega.vision.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import kotlin.math.max

/** Downscaled, rotated JPEG (base64) of a photo, small enough to send to Gemini. */
internal object ImageEncoder {
    fun toJpegBase64(context: Context, uri: Uri, maxSide: Int, quality: Int = 80): String? {
        return try {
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
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (e: OutOfMemoryError) {
            null
        } catch (e: java.io.IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
    }
}
