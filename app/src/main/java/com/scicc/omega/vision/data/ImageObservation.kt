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
    val category: String,
    /** JSON array of strings formatted like "Label (92%)". */
    val labelsJson: String,
    /** Space separated lowercase label names, used for fast search. */
    val rawLabels: String,
    /** OCR text, capped at 2000 chars. */
    val ocrText: String,
    val topConfidence: Float,
    val analyzedAtMs: Long,
    val version: Int = 1
) {
    fun labelList(): List<String> = try {
        val arr = JSONArray(labelsJson)
        List(arr.length()) { arr.getString(it) }
    } catch (e: Exception) {
        emptyList()
    }
}
