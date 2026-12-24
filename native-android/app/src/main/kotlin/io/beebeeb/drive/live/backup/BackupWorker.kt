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
import io.beebeeb.account.AccountState
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.transfers.UploadBackground
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Photo backup's WorkManager pieces: a one-time run when MediaStore changes or the app asks, and once a day.
 * Wi-Fi only is the UNMETERED constraint; when mobile data is allowed, CONNECTED.
 */
internal object PhotoBackupWork {
    const val PREFS = "drive_backup"
    const val KEY_WIFI_ONLY = "wifi_only"
    const val KEY_ENABLED = "photos_enabled"
    private const val ONE_TIME = "photo-backup"
    private const val DAILY = "photo-backup-daily"
    private const val WATCH = "photo-backup-watch"

    fun wifiOnly(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_WIFI_ONLY, true)

    fun schedule(context: Context, wifiOnly: Boolean) {
        if (BackupNotification.paused(context)) return
        val request = PeriodicWorkRequestBuilder<PhotoBackupWorker>(12, TimeUnit.HOURS, 1, TimeUnit.HOURS)
            .setConstraints(constraints(wifiOnly))
            .addTag(DAILY)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(DAILY, ExistingPeriodicWorkPolicy.UPDATE, request)
        watch(context, ExistingWorkPolicy.KEEP)
    }

    /** [now]: the person asked, or something changed: a run that waits gives way to this one. */
    fun trigger(context: Context, wifiOnly: Boolean = wifiOnly(context), now: Boolean = false) {
        if (BackupNotification.paused(context)) return
        val request = OneTimeWorkRequestBuilder<PhotoBackupWorker>()
            .setConstraints(constraints(wifiOnly))
            .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES)
            .addTag(ONE_TIME)
            .build()
        val policy = if (now) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(context).enqueueUniqueWork(ONE_TIME, policy, request)
    }

    /** Android starts [PhotoChangeWorker] when a photo or video is added, also when the app is not running. */
    fun watch(context: Context, policy: ExistingWorkPolicy) {
        val changes = Constraints.Builder()
            .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
            .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
            .setTriggerContentUpdateDelay(10, TimeUnit.SECONDS)
            .setTriggerContentMaxDelay(2, TimeUnit.MINUTES)
            .build()
        val request = OneTimeWorkRequestBuilder<PhotoChangeWorker>().setConstraints(changes).build()
        WorkManager.getInstance(context).enqueueUniqueWork(WATCH, policy, request)
    }

    fun cancel(context: Context) {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(ONE_TIME)
        wm.cancelUniqueWork(DAILY)
        wm.cancelUniqueWork(WATCH)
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

/** Runs photo backup passes when the vault is open; returns retry while pages or uploads remain. */
class PhotoBackupWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        val on = app.getSharedPreferences(PhotoBackupWork.PREFS, Context.MODE_PRIVATE).getBoolean(PhotoBackupWork.KEY_ENABLED, false)
        if (!on || BackupNotification.paused(app)) return Result.success()
        val state = DriveLive.context.account.state.first { it !is AccountState.Loading }
        if (state !is AccountState.SignedIn) return Result.success()
        runCatching { DriveLive.context.open() }
        if (!PhotoBackup.settingsOf().photos) return Result.success()
        // In a fresh process the session and the backup service are still being opened.
        val pb = withTimeoutOrNull(60_000L) {
            while (PhotoBackup.active() == null) delay(500)
            PhotoBackup.active()
        } ?: return Result.retry()
        while (!isStopped) {
            when (pb.run(shouldStop = { isStopped })) {
                PassResult.More -> {
                    pb.kickUploads()
                    UploadBackground.drain(shouldStop = { isStopped }) { }
                    delay(5_000)
                }
                PassResult.Failed -> return Result.retry()
                PassResult.Done, PassResult.Deferred, PassResult.Stopped, PassResult.NoAccess -> {
                    pb.beat()
                    return Result.success()
                }
            }
        }
        return Result.retry()
    }
}

/** A photo or video was added: starts a pass and watches on. */
class PhotoChangeWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        PhotoBackupWork.trigger(applicationContext)
        PhotoBackupWork.watch(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }
}
