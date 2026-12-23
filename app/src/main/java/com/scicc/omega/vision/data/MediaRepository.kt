package com.scicc.omega.vision.data

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import java.io.File

enum class MediaKind { IMAGE, VIDEO, AUDIO }

/** A photo, video or audio file straight from MediaStore (not stored in the database). */
data class MediaItem(
    val uri: String,
    val name: String,
    val bucket: String,
    val dateSec: Long,
    val durationMs: Long,
    val sizeBytes: Long,
    val mime: String,
    val kind: MediaKind
)

fun ImageObservation.toMediaItem(): MediaItem = MediaItem(
    uri = uri,
    name = displayName,
    bucket = bucketName,
    dateSec = dateAddedSec,
    durationMs = 0L,
    sizeBytes = sizeBytes,
    mime = mimeType,
    kind = MediaKind.IMAGE
)

object MediaRepository {

    @Suppress("DEPRECATION")
    fun query(context: Context, kind: MediaKind): List<MediaItem> {
        val collection = when (kind) {
            MediaKind.IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            MediaKind.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            MediaKind.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }
        val projection = ArrayList<String>()
        projection.add(MediaStore.MediaColumns._ID)
        projection.add(MediaStore.MediaColumns.DISPLAY_NAME)
        projection.add(MediaStore.MediaColumns.DATA)
        projection.add(MediaStore.MediaColumns.SIZE)
        projection.add(MediaStore.MediaColumns.MIME_TYPE)
        projection.add(MediaStore.MediaColumns.DATE_ADDED)
        if (kind != MediaKind.AUDIO) projection.add("datetaken")
        if (kind != MediaKind.IMAGE) projection.add("duration")

        val result = ArrayList<MediaItem>()
        try {
            context.contentResolver.query(
                collection, projection.toTypedArray(), null, null, "date_added DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val dataCol = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                val sizeCol = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val mimeCol = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val addedCol = c.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val takenCol = c.getColumnIndex("datetaken")
                val durCol = c.getColumnIndex("duration")
                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val path = if (dataCol >= 0) c.getString(dataCol) else null
                    val bucket = if (path.isNullOrBlank()) "" else (File(path).parentFile?.name ?: "")
                    val added = if (addedCol >= 0) c.getLong(addedCol) else 0L
                    val taken = if (takenCol >= 0) c.getLong(takenCol) else 0L
                    val dateSec = if (taken > 0L) taken / 1000L else added
                    result.add(
                        MediaItem(
                            uri = ContentUris.withAppendedId(collection, id).toString(),
                            name = (if (nameCol >= 0) c.getString(nameCol) else null) ?: "file",
                            bucket = bucket,
                            dateSec = dateSec,
                            durationMs = if (durCol >= 0) c.getLong(durCol) else 0L,
                            sizeBytes = if (sizeCol >= 0) c.getLong(sizeCol) else 0L,
                            mime = (if (mimeCol >= 0) c.getString(mimeCol) else null) ?: "",
                            kind = kind
                        )
                    )
                }
            }
        } catch (e: Exception) {
            // permission missing or provider error: return what we have
        }
        result.sortByDescending { it.dateSec }
        return result
    }
}
