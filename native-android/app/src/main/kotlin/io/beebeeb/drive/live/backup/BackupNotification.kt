package io.beebeeb.drive.live.backup

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.beebeeb.drive.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import io.beebeeb.drive.widget.WidgetRoute
import io.beebeeb.drive.widget.WidgetRouteActivity
import io.beebeeb.drive.widget.WidgetStore
import io.beebeeb.drive.widget.WidgetSync

/**
 * The backup notification on the lock screen, in the status bar and in the shade (DA-1002 to DA-1004), with Pause and
 * Resume, and the paused state that goes with it. [io.beebeeb.drive.widget.WidgetSync] drives it while the app runs.
 */
object BackupNotification {
    const val CHANNEL = "backup_progress"
    const val ID = 5202
    const val PAUSED_ID = 5203
    const val ACTION_PAUSE = "io.beebeeb.drive.action.BACKUP_PAUSE"
    const val ACTION_RESUME = "io.beebeeb.drive.action.BACKUP_RESUME"

    /** Same file as the backup worker's prefs, so everything about backup sits together. */
    private const val PREFS = "drive_backup"
    private const val KEY_PAUSED = "backup_paused"
    private const val KEY_PAUSED_AT = "backup_paused_at"

    @Volatile
    private var shown = SHOWN_NONE

    @Volatile
    private var lastDone = -1

    @Volatile
    private var lastTotal = -1

    @Volatile
    private var lastAt = 0L

    private const val SHOWN_NONE = 0
    private const val SHOWN_PROGRESS = 1
    private const val SHOWN_PAUSED = 2

    fun paused(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PAUSED, false)

    fun pausedAt(context: Context): Long =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_PAUSED_AT, 0L)

    fun setPaused(context: Context, paused: Boolean) {
        val edit = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (paused) {
            edit.putBoolean(KEY_PAUSED, true).putLong(KEY_PAUSED_AT, System.currentTimeMillis())
        } else {
            edit.putBoolean(KEY_PAUSED, false).remove(KEY_PAUSED_AT)
        }
        edit.apply()
    }

    /** Ongoing progress: "Backing up · 62%", "256 of 412 photos backed up", a bar and Pause. At most one post a second. */
    @Synchronized
    fun showProgress(context: Context, done: Int, total: Int) {
        val app = context.applicationContext
        if (paused(app)) return
        val now = SystemClock.elapsedRealtime()
        if (shown == SHOWN_PROGRESS && (now - lastAt < 1000L || (done == lastDone && total == lastTotal))) return
        if (!allowed(app)) return
        ensureChannel(app)
        if (shown != SHOWN_PROGRESS) NotificationManagerCompat.from(app).cancel(PAUSED_ID)

        val d = done.coerceAtLeast(0)
        val t = total.coerceAtLeast(0)
        val title = if (t > 0) {
            app.getString(R.string.widget_backing_up_pct, ((d.toLong() * 100L) / t.toLong()).toInt().coerceIn(0, 100))
        } else {
            app.getString(R.string.widget_backing_up)
        }
        val text = app.getString(R.string.widget_notify_text, d, t)
        val pause = PendingIntent.getBroadcast(
            app,
            1,
            Intent(app, BackupActionReceiver::class.java).setAction(ACTION_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pauseAction = NotificationCompat.Action.Builder(0, app.getString(R.string.widget_pause), pause)
            // Tapping Pause on the lock screen asks for the phone to be unlocked first (Android 12 and later).
            .setAuthenticationRequired(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            .build()
        val builder = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_backup_status)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent(app))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(pauseAction)
        if (t > 0) builder.setProgress(t, d.coerceIn(0, t), false) else builder.setProgress(0, 0, true)
        runCatching { NotificationManagerCompat.from(app).notify(ID, builder.build()) }
        shown = SHOWN_PROGRESS
        lastDone = done
        lastTotal = total
        lastAt = now
    }

    /** The notification after Pause: not ongoing, asks nothing, and offers Resume (DA-1004). */
    @Synchronized
    fun showPaused(context: Context, done: Int, total: Int) {
        val app = context.applicationContext
        if (!allowed(app)) return
        ensureChannel(app)
        if (shown == SHOWN_PAUSED && done == lastDone && total == lastTotal) return
        NotificationManagerCompat.from(app).cancel(ID)

        val d = done.coerceAtLeast(0)
        val t = total.coerceAtLeast(0)
        val resume = PendingIntent.getBroadcast(
            app,
            2,
            Intent(app, BackupActionReceiver::class.java).setAction(ACTION_RESUME),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_backup_status)
            .setContentTitle(app.getString(R.string.widget_backup_paused))
            .setContentIntent(contentIntent(app))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setAutoCancel(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(NotificationCompat.Action.Builder(0, app.getString(R.string.widget_resume), resume).build())
        if (t > 0) {
            builder.setContentText(app.getString(R.string.widget_notify_text, d, t))
            builder.setProgress(t, d.coerceIn(0, t), false)
        }
        runCatching { NotificationManagerCompat.from(app).notify(PAUSED_ID, builder.build()) }
        shown = SHOWN_PAUSED
        lastDone = done
        lastTotal = total
        lastAt = SystemClock.elapsedRealtime()
    }

    /** Takes both notifications away: backup is not running, or the person is signed out. */
    @Synchronized
    fun clear(context: Context) {
        val app = context.applicationContext
        runCatching {
            val nm = NotificationManagerCompat.from(app)
            nm.cancel(ID)
            nm.cancel(PAUSED_ID)
        }
        shown = SHOWN_NONE
        lastDone = -1
        lastTotal = -1
    }

    /** Tapping the notification opens Settings, Backups. */
    private fun contentIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        WidgetRouteActivity.intent(context, WidgetRoute.Backups),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun allowed(context: Context): Boolean = runCatching {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        granted && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }.getOrDefault(false)

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) != null) return
        val channel = NotificationChannel(
            CHANNEL,
            context.getString(R.string.widget_notify_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }
}

/** Pause and Resume from the notification (DA-1004). Keeps no state of its own beyond the paused flag. */
class BackupActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        when (intent.action) {
            BackupNotification.ACTION_PAUSE -> {
                BackupNotification.setPaused(app, true)
                PhotoBackupWork.cancel(app)
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try { PhotoBackup.holdUploads(true) } catch (_: Throwable) {} finally { pending.finish() }
                }
                val snap = WidgetStore.read(app)
                BackupNotification.showPaused(app, snap.done, snap.total)
                WidgetSync.refresh(app)
            }
            BackupNotification.ACTION_RESUME -> {
                BackupNotification.setPaused(app, false)
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        PhotoBackup.holdUploads(false)
                        PhotoBackupWork.schedule(app, PhotoBackupWork.wifiOnly(app))
                        PhotoBackupWork.trigger(app, now = true)
                        WidgetSync.refresh(app)
                    } catch (_: Throwable) {
                    } finally {
                        pending.finish()
                    }
                }
                BackupNotification.clear(app)
            }
        }
    }
}
