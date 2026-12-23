package com.scicc.omega.vision.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(entities = [ImageObservation::class], version = 2, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun imageDao(): ImageDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE image_observations ADD COLUMN summary TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE image_observations ADD COLUMN keywordsJson TEXT NOT NULL DEFAULT '[]'")
                db.execSQL("ALTER TABLE image_observations ADD COLUMN objectsAndScenes TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE image_observations ADD COLUMN confidence REAL NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE image_observations ADD COLUMN analysisStatus TEXT NOT NULL DEFAULT 'completed'")
                db.execSQL("ALTER TABLE image_observations ADD COLUMN analysisSource TEXT NOT NULL DEFAULT 'local'")
                db.execSQL("ALTER TABLE image_observations ADD COLUMN analysisError TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE image_observations ADD COLUMN modifiedSec INTEGER NOT NULL DEFAULT 0")
            }
        }

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "scicc_omega_vision.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    // The index is rebuilt by the scan, so never crash on an unexpected schema.
                    .fallbackToDestructiveMigration()
                    .build().also { instance = it }
            }
    }
}
