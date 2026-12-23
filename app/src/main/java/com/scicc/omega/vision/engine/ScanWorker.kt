package com.scicc.omega.vision.engine

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.scicc.omega.vision.data.AppDatabase
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Remembers an unfinished "re-analyze everything" run. Photos analyzed after [pendingSince] are
 * already done, so an interrupted run continues where it stopped instead of starting over.
 */
object ScanState {
    private const val PREFS = "scan_state"
    private const val KEY = "reanalyze_since"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun begin(context: Context) {
        val p = prefs(context)
        if (p.getLong(KEY, 0L) == 0L) p.edit().putLong(KEY, System.currentTimeMillis()).apply()
    }

    fun pendingSince(context: Context): Long = prefs(context).getLong(KEY, 0L)

    fun finish(context: Context) {
        prefs(context).edit().remove(KEY).apply()
    }
}

/** Keeps analyzing the gallery when the app is closed. Progress is saved after every photo. */
class ScanWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (!hasMediaPermission(ctx)) return Result.success()
        return try {
            val dao = AppDatabase.get(ctx).imageDao()
            GalleryAnalyzer(ctx, dao).scan(forceReanalyze = false)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.retry()
        }
    }

    companion object {
        private const val ONE_TIME = "scan_background"
        private const val PERIODIC = "scan_periodic"

        private fun constraints() = Constraints.Builder().setRequiresBatteryNotLow(true).build()

        fun hasMediaPermission(context: Context): Boolean {
            val permission = if (Build.VERSION.SDK_INT >= 33) {
                Manifest.permission.READ_MEDIA_IMAGES
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
            return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }

        /** Continue (or finish) the scan in the background, for example when the app is left. */
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<ScanWorker>().setConstraints(constraints()).build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(ONE_TIME, ExistingWorkPolicy.KEEP, request)
        }

        /** The app is open and scans in the foreground itself. */
        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(ONE_TIME)
        }

        /** Picks up new photos every few hours, also after the phone was off or restarted. */
        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<ScanWorker>(6, TimeUnit.HOURS)
                .setConstraints(constraints())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
