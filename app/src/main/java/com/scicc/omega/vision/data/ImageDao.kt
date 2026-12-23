package com.scicc.omega.vision.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** Minimal per-image state used to decide what a scan still has to analyze. */
data class ScanRow(
    val uri: String,
    val version: Int,
    val analyzedAtMs: Long,
    val sizeBytes: Long,
    val modifiedSec: Long,
    val analysisStatus: String,
    val analysisSource: String
)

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

    @Query(
        "SELECT uri, version, analyzedAtMs, sizeBytes, modifiedSec, analysisStatus, analysisSource " +
            "FROM image_observations"
    )
    suspend fun scanRows(): List<ScanRow>

    @Query("SELECT COUNT(*) FROM image_observations WHERE analysisStatus = 'failed'")
    fun observeFailedCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(observation: ImageObservation)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(observations: List<ImageObservation>)

    @Query("SELECT COUNT(*) FROM image_observations")
    suspend fun count(): Int

    @Query("DELETE FROM image_observations")
    suspend fun clearAll()
}
