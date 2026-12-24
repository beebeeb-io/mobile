package io.beebeeb.drive.live.backup

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.provider.MediaStore
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Photo backup's WorkManager pieces: a one-time run when MediaStore changes or the app asks, and once a day.
 * Wi-Fi only is the UNMETERED constraint; when mobile data is allowed, CONNECTED.
 */
internal object PhotoBackupWork {
    const val PREFS = "drive_backup"
    const val KEY_WIFI_ONLY = "wifi_only"
    private const val ONE_TIME = "photo-backup"
    private const val DAILY = "photo-backup-daily"

    fun wifiOnly(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_WIFI_ONLY, true)

    fun schedule(context: Context, wifiOnly: Boolean) {
        val request = PeriodicWorkRequestBuilder<PhotoBackupWorker>(24, TimeUnit.HOURS, 1, TimeUnit.HOURS)
            .setConstraints(constraints(wifiOnly))
            .addTag(DAILY)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(DAILY, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun trigger(context: Context, wifiOnly: Boolean = wifiOnly(context)) {
        val request = OneTimeWorkRequestBuilder<PhotoBackupWorker>()
            .setConstraints(constraints(wifiOnly))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .addTag(ONE_TIME)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(ONE_TIME, ExistingWorkPolicy.KEEP, request)
    }

    fun cancel(context: Context) {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(ONE_TIME)
        wm.cancelUniqueWork(DAILY)
    }

    private fun constraints(wifiOnly: Boolean): Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .build()

    /** Watches MediaStore images (and videos when on); debounced calls go to [onChange] on the main thread. */
    fun observe(c: io.beebeeb.drive.live.LiveContext, h: Handler, videos: Boolean, onChange: Runnable): ContentObserver {
        val obs = object : ContentObserver(h) {
            override fun onChange(selfChange: Boolean) {
                h.removeCallbacks(onChange)
                h.postDelayed(onChange, 2000)
            }

            override fun onChange(selfChange: Boolean, uri: Uri?) {
                onChange(selfChange)
            }
        }
        val resolver = c.app.contentResolver
        runCatching { resolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, obs) }
        if (videos) {
            runCatching { resolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, obs) }
        }
        return obs
    }
}

/** Runs one photo backup pass when the vault is open; returns retry while pages or uploads remain. */
class PhotoBackupWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val pb = PhotoBackup.active() ?: return Result.success()
        return when (pb.run(shouldStop = { isStopped })) {
            PassResult.Done -> Result.success()
            PassResult.More -> {
                pb.kickUploads()
                Result.retry()
            }
            PassResult.Deferred -> Result.success()
            PassResult.Stopped -> Result.success()
            PassResult.NoAccess -> Result.success()
            PassResult.Failed -> Result.retry()
        }
    }
}
