package com.scicc.omega.vision.data

import androidx.room.ColumnInfo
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
    /** What the image actually shows (Gemini, or a local summary when no key is saved). */
    @ColumnInfo(defaultValue = "''") val summary: String = "",
    /** JSON array of searchable tags / entities. */
    @ColumnInfo(defaultValue = "'[]'") val keywordsJson: String = "[]",
    /** Objects and scenes, comma separated. */
    @ColumnInfo(defaultValue = "''") val objectsAndScenes: String = "",
    /** Confidence (0..1) of the category / analysis. */
    @ColumnInfo(defaultValue = "0") val confidence: Float = 0f,
    /** pending | completed | failed */
    @ColumnInfo(defaultValue = "'completed'") val analysisStatus: String = STATUS_COMPLETED,
    /** gemini | local */
    @ColumnInfo(defaultValue = "'local'") val analysisSource: String = SOURCE_LOCAL,
    @ColumnInfo(defaultValue = "''") val analysisError: String = "",
    /** MediaStore DATE_MODIFIED (seconds), used to detect changed files. */
    @ColumnInfo(defaultValue = "0") val modifiedSec: Long = 0L
) {
    fun keywordList(): List<String> = try {
        val arr = JSONArray(keywordsJson)
        List(arr.length()) { arr.getString(it) }
    } catch (e: Exception) {
        emptyList()
    }

    fun labelList(): List<String> = try {
        val arr = JSONArray(labelsJson)
        List(arr.length()) { arr.getString(it) }
    } catch (e: Exception) {
        emptyList()
    }

    /** All categories this image belongs to; the first one is the primary. */
    fun categories(): List<String> =
        category.split('|').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("Uncategorized") }

    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_COMPLETED = "completed"
        const val STATUS_FAILED = "failed"
        const val SOURCE_LOCAL = "local"
        const val SOURCE_GEMINI = "gemini"
    }
}
