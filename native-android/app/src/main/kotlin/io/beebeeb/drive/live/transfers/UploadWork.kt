package io.beebeeb.drive.live.transfers

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/** Before Android 14: uploads in WorkManager, in the foreground with the dataSync type and the notification. */
class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (UploadBackground.isLiveMissing()) return Result.success()
        UploadNotifications.ensure(applicationContext)
        try {
            setForeground(foregroundOf(UploadNotifications.latest()))
        } catch (_: Throwable) {
            // Without the right to run in front the work still goes on while the system gives it time.
        }
        var more = true
        try {
            // Every refresh of the live layer updates the same notification number, so the bar follows the work.
            more = UploadBackground.drain(shouldStop = { isStopped }) { }
        } catch (_: CancellationException) {
            more = true
        }
        return if (more && !isStopped) Result.retry() else Result.success()
    }

    private fun foregroundOf(progress: UploadProgress?): ForegroundInfo {
        val notification = UploadNotifications.build(applicationContext, progress)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(UploadNotifications.ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(UploadNotifications.ID, notification)
        }
    }
}

/** Android 14 and later: a user-initiated data transfer job with the same notification and tap. */
class UploadJobService : JobService() {
    @Volatile
    private var stopping = false
    private var thread: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        stopping = false
        if (UploadBackground.isLiveMissing()) return false
        UploadNotifications.ensure(this)
        notifyJob(params, UploadNotifications.latest())
        val worker = Thread {
            val more = try {
                runBlocking {
                    UploadBackground.drain(shouldStop = { stopping }) { items ->
                        if (!stopping) notifyJob(params, UploadNotifications.progressOf(items))
                    }
                }
            } catch (_: Throwable) {
                true
            }
            jobFinished(params, more && !stopping)
        }
        thread = worker
        worker.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stopping = true
        thread?.interrupt()
        return true
    }

    private fun notifyJob(params: JobParameters, progress: UploadProgress?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val notification = UploadNotifications.build(this, progress)
        runCatching { attachNotification(params, notification) }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun attachNotification(params: JobParameters, notification: android.app.Notification) {
        setNotification(params, UploadNotifications.ID, notification, JOB_END_NOTIFICATION_POLICY_DETACH)
    }
}
