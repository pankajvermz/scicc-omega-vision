package com.scicc.omega.vision.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import org.json.JSONArray

@Entity(tableName = "image_observations")
data class ImageObservation(
    @PrimaryKey val uri: String,
    val displayName: String,
    val bucketName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateAddedSec: Long,
    val width: Int,
    val height: Int,
    /** One or more categories separated by '|', best match first. */
    val category: String,
    /** JSON array of strings formatted like "Label (92%)". */
    val labelsJson: String,
    /** Space separated lowercase label names, used for fast search. */
    val rawLabels: String,
    /** OCR text, capped at 2000 chars. */
    val ocrText: String,
    val topConfidence: Float,
    val analyzedAtMs: Long,
    val version: Int = 1,
    /** What the image actually shows (Gemini deep analysis). */
    val summary: String = "",
    /** Searchable tags, lowercase, separated by ", ". */
    val keywords: String = "",
    /** Objects and scenes, lowercase, separated by ", ". */
    val objectsAndScenes: String = "",
    /** Category chosen by the deep analysis; blank when unclear. */
    val aiCategory: String = "",
    val aiConfidence: Float = 0f,
    /** pending | completed | failed */
    val analysisStatus: String = "pending",
    val deepAnalyzedAtMs: Long = 0L,
    val deepAttempts: Int = 0,
    val deepVersion: Int = 0
) {
    /** Stable id of the image inside MediaStore (last path segment of the content URI). */
    val imageId: String get() = uri.substringAfterLast('/')

    /** Keeps the deep-analysis result when the on-device scan runs again on an unchanged file. */
    fun withDeepFrom(old: ImageObservation): ImageObservation =
        if (old.sizeBytes != sizeBytes) this else copy(
            summary = old.summary,
            keywords = old.keywords,
            objectsAndScenes = old.objectsAndScenes,
            aiCategory = old.aiCategory,
            aiConfidence = old.aiConfidence,
            analysisStatus = old.analysisStatus,
            deepAnalyzedAtMs = old.deepAnalyzedAtMs,
            deepAttempts = old.deepAttempts,
            deepVersion = old.deepVersion,
            ocrText = if (old.ocrText.length > ocrText.length) old.ocrText else ocrText
        )

    fun labelList(): List<String> = try {
        val arr = JSONArray(labelsJson)
        List(arr.length()) { arr.getString(it) }
    } catch (e: Exception) {
        emptyList()
    }

    /** All categories this image belongs to; the first one is the primary. */
    fun categories(): List<String> =
        category.split('|').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("Uncategorized") }
}
