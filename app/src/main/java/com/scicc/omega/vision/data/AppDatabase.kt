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
        /** Adds the deep-analysis record (summary, keywords, objects, status...) to every photo. */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val t = "image_observations"
                db.execSQL("ALTER TABLE $t ADD COLUMN summary TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE $t ADD COLUMN keywords TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE $t ADD COLUMN objectsAndScenes TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE $t ADD COLUMN aiCategory TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE $t ADD COLUMN aiConfidence REAL NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE $t ADD COLUMN analysisStatus TEXT NOT NULL DEFAULT 'pending'")
                db.execSQL("ALTER TABLE $t ADD COLUMN deepAnalyzedAtMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE $t ADD COLUMN deepAttempts INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE $t ADD COLUMN deepVersion INTEGER NOT NULL DEFAULT 0")
            }
        }

        @Volatile
        private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "scicc_omega_vision.db"
                ).addMigrations(MIGRATION_1_2).build().also { instance = it }
            }
    }
}
