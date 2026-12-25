package io.beebeeb.drive.live.transfers

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import io.beebeeb.drive.MainActivity
import io.beebeeb.drive.R
import io.beebeeb.drive.core.UploadItem
import io.beebeeb.drive.core.UploadState
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.account.AccountState
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/** "Uploading 3 of 5" and "53 MB left" for the notification; null when nothing is on its way. */
internal data class UploadProgress(val step: Int, val total: Int, val leftBytes: Long, val percent: Int)

/** The notification of the upload bar (DA-0426): progress only, no file name, and a tap opens Uploads. */
internal object UploadNotifications {
    const val CHANNEL = "uploads"
    const val ID = 4207
    const val EXTRA_OPEN_UPLOADS = "open_uploads"

    @Volatile
    private var last: UploadProgress? = null

    fun latest(): UploadProgress? = last

    fun progressOf(items: List<UploadItem>): UploadProgress? {
        val active = items.any {
            it.state is UploadState.Waiting || it.state is UploadState.Sending ||
                it.state is UploadState.Preparing || it.state is UploadState.WaitingForWifi
        }
        if (!active) return null
        val total = items.size
        val done = items.count { it.state is UploadState.Done }
        val step = minOf(done + 1, maxOf(total, 1))
        var left = 0.0
        var all = 0.0
        for (item in items) {
            if (item.state is UploadState.Done) continue
            val size = (item.size ?: 0L).toDouble()
            all += size
            left += size * (1.0 - item.progress.coerceIn(0.0, 1.0))
        }
        val leftBytes = left.toLong().coerceAtLeast(0L)
        val percent = if (all > 0.0) ((1.0 - left / all) * 100.0).toInt().coerceIn(0, 100) else 0
        return UploadProgress(step, total, leftBytes, percent)
    }

    fun ensure(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) != null) return
        val channel = NotificationChannel(
            CHANNEL,
            context.getString(R.string.uploads_notify_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        // There is no file name in it, so the lock screen may show it as it is.
        channel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
    }

    fun build(context: Context, progress: UploadProgress?): Notification {
        ensure(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_UPLOADS, true)
        }
        val pending = PendingIntent.getActivity(
            context,
            ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(pending)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (progress == null) {
            builder.setContentTitle(context.getString(R.string.add_uploads_title))
            builder.setProgress(0, 0, true)
        } else {
            builder.setContentTitle(context.getString(R.string.uploads_notify_title, progress.step, progress.total))
            if (progress.leftBytes > 0L) {
                builder.setContentText(context.getString(R.string.uploads_notify_left, formatSize(progress.leftBytes)))
            }
            builder.setProgress(100, progress.percent, false)
        }
        return builder.build()
    }

    fun sync(context: Context, items: List<UploadItem>) {
        val progress = progressOf(items)
        last = progress
        if (progress == null) cancel(context) else show(context, progress)
    }

    fun show(context: Context, progress: UploadProgress) {
        if (!allowed(context)) return
        runCatching { NotificationManagerCompat.from(context).notify(ID, build(context, progress)) }
    }

    fun cancel(context: Context) {
        last = null
        runCatching { NotificationManagerCompat.from(context).cancel(ID) }
    }

    private fun allowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}

/**
 * Keeps uploads going outside the app: a user-initiated transfer job on Android 14 and later, WorkManager in the
 * foreground (type dataSync) before that. Both show the notification of [UploadNotifications].
 */
internal object UploadBackground {
    private const val WORK_NAME = "uploads"
    private const val JOB_ID = 4208

    /** True when Android took the work. */
    fun start(context: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val job = runCatching { startJob(context) }.getOrDefault(false)
            if (job) return@runCatching true
            startWork(context)
            true
        } else {
            startWork(context)
            true
        }
    }.getOrDefault(false)

    fun stop(context: Context) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
            }
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun startJob(context: Context): Boolean {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
        if (scheduler.getPendingJob(JOB_ID) != null) return true
        val info = JobInfo.Builder(JOB_ID, ComponentName(context, UploadJobService::class.java))
            .setUserInitiated(true)
            // Android refuses a user-initiated job that names no network.
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setEstimatedNetworkBytes(-1L, -1L)
            .build()
        return scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS
    }

    private fun startWork(context: Context) {
        val request = OneTimeWorkRequestBuilder<UploadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(WORK_NAME)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    internal fun liveTransfers(): LiveTransfers? = runCatching { DriveLive.services.transfers as? LiveTransfers }.getOrNull()
    internal fun isLiveMissing(): Boolean = liveTransfers() == null

    /** Runs the live layer's upload step until nothing is left or [shouldStop] says so. True when work remains. */
    internal suspend fun drain(shouldStop: () -> Boolean, onUpdate: (List<UploadItem>) -> Unit): Boolean {
        val live = liveTransfers() ?: return false
        // A new process starts here: wait for the account, then open the session and its queue.
        runCatching { DriveLive.context.account.state.first { it !is AccountState.Loading } }
        runCatching {
            live.c.open()
            live.ready()
        }
        return live.drainInBackground(shouldStop, onUpdate)
    }
}
