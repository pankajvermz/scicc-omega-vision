package com.scicc.omega.vision.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ImageDao {
    @Query("SELECT * FROM image_observations ORDER BY dateAddedSec DESC")
    fun observeAll(): Flow<List<ImageObservation>>

    @Query("SELECT * FROM image_observations ORDER BY dateAddedSec DESC")
    suspend fun getAll(): List<ImageObservation>

    @Query("SELECT * FROM image_observations WHERE uri = :uri LIMIT 1")
    suspend fun getByUri(uri: String): ImageObservation?

    @Query("SELECT DISTINCT category FROM image_observations ORDER BY category ASC")
    fun observeCategories(): Flow<List<String>>

    /** Photos that are already analyzed with the current version (and after [since] if set). */
    @Query("SELECT uri FROM image_observations WHERE version >= :version AND analyzedAtMs >= :since")
    suspend fun scannedUris(version: Int, since: Long): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(observation: ImageObservation)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(observations: List<ImageObservation>)

    /** Photos that still need the Gemini deep analysis: new, outdated, or failed (a few attempts). */
    @Query(
        "SELECT * FROM image_observations WHERE analysisStatus = 'pending' " +
            "OR (analysisStatus = 'failed' AND deepAttempts < :maxAttempts) " +
            "OR (analysisStatus = 'completed' AND deepVersion < :version) " +
            "ORDER BY dateAddedSec DESC"
    )
    suspend fun getNeedingDeep(maxAttempts: Int, version: Int): List<ImageObservation>

    @Query("SELECT DISTINCT aiCategory FROM image_observations WHERE aiCategory != ''")
    suspend fun aiCategories(): List<String>

    @Query(
        "UPDATE image_observations SET summary = :summary, keywords = :keywords, " +
            "objectsAndScenes = :objects, aiCategory = :aiCategory, aiConfidence = :confidence, " +
            "analysisStatus = 'completed', deepAnalyzedAtMs = :at, deepAttempts = 0, " +
            "deepVersion = :version, ocrText = :ocr WHERE uri = :uri"
    )
    suspend fun saveDeep(
        uri: String, summary: String, keywords: String, objects: String, aiCategory: String,
        confidence: Float, at: Long, version: Int, ocr: String
    )

    @Query(
        "UPDATE image_observations SET analysisStatus = 'failed', deepAttempts = deepAttempts + 1, " +
            "deepAnalyzedAtMs = :at WHERE uri = :uri"
    )
    suspend fun markDeepFailed(uri: String, at: Long)

    @Query("UPDATE image_observations SET deepAttempts = 0 WHERE analysisStatus = 'failed'")
    suspend fun resetFailedDeep()

    @Query("SELECT COUNT(*) FROM image_observations")
    suspend fun count(): Int

    @Query("DELETE FROM image_observations")
    suspend fun clearAll()
}
