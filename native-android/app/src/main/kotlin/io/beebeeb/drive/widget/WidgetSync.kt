package io.beebeeb.drive.widget

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.glance.appwidget.updateAll
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.beebeeb.drive.core.BackupSettings
import io.beebeeb.drive.core.BackupStatus
import io.beebeeb.drive.core.PlanInfo
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.backup.BackupNotification
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Counts, sizes and one time for the widgets. Nothing here says who the account is. */
internal object WidgetStore {
    private const val PREFS = "drive_widget"
    private const val K_SIGNED_IN = "signed_in"
    private const val K_PHOTOS_ON = "photos_on"
    private const val K_USED = "used"
    private const val K_TOTAL = "total"
    private const val K_DONE = "done"
    private const val K_COUNT = "count"
    private const val K_FAILED = "failed"
    private const val K_LAST = "last_backup_ms"
    private const val K_STATE = "state"
    private const val K_NEEDS_OPEN = "needs_open"

    fun read(context: Context): WidgetSnapshot {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val state = BackupState.entries.firstOrNull { it.name == p.getString(K_STATE, null) } ?: BackupState.SignedOut
        return WidgetSnapshot(
            signedIn = p.getBoolean(K_SIGNED_IN, false),
            photosOn = p.getBoolean(K_PHOTOS_ON, false),
            storageUsed = p.getLong(K_USED, 0L),
            storageTotal = p.getLong(K_TOTAL, 0L),
            done = p.getInt(K_DONE, 0),
            total = p.getInt(K_COUNT, 0),
            failed = p.getInt(K_FAILED, 0),
            lastBackupMs = p.getLong(K_LAST, 0L),
            state = state,
        )
    }

    fun write(context: Context, s: WidgetSnapshot) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(K_SIGNED_IN, s.signedIn)
            .putBoolean(K_PHOTOS_ON, s.photosOn)
            .putLong(K_USED, s.storageUsed)
            .putLong(K_TOTAL, s.storageTotal)
            .putInt(K_DONE, s.done)
            .putInt(K_COUNT, s.total)
            .putInt(K_FAILED, s.failed)
            .putLong(K_LAST, s.lastBackupMs)
            .putString(K_STATE, s.state.name)
            .apply()
    }

    fun lastBackupMs(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(K_LAST, 0L)

    fun setLastBackupMs(context: Context, ms: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(K_LAST, ms).apply()
    }

    fun needsOpen(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_NEEDS_OPEN, false)

    fun setNeedsOpen(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(K_NEEDS_OPEN, on).apply()
    }

    /** Asks both widgets to draw again. */
    suspend fun updateWidgets(context: Context) {
        runCatching { SmallWidget().updateAll(context) }
        runCatching { MediumWidget().updateAll(context) }
    }

    private fun choiceKey(appWidgetId: Int) = "choice_$appWidgetId"

    /** Storage or Backup for one small widget (DA-1001b). */
    fun choice(context: Context, appWidgetId: Int?): WidgetChoice {
        if (appWidgetId == null) return WidgetChoice.Storage
        val key = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(choiceKey(appWidgetId), null)
        return WidgetChoice.of(key)
    }

    /** Whether this widget was configured before: then the page says Save, else Add. */
    fun hasChoice(context: Context, appWidgetId: Int): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(choiceKey(appWidgetId))

    fun setChoice(context: Context, appWidgetId: Int, choice: WidgetChoice) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(choiceKey(appWidgetId), choice.key).apply()
    }

    fun clearChoice(context: Context, appWidgetId: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(choiceKey(appWidgetId)).apply()
    }
}

/**
 * Follows storage and the backup in the app and keeps the backup notification (DA-1002 to DA-1004) and the
 * widgets (DA-1005 to DA-1011) in step. Started at process start by [WidgetInitProvider].
 */
object WidgetSync {
    private const val STARTUP_GRACE_MS = 3000L
    private const val WIDGET_EVERY_MS = 10_000L
    private const val ONE_TIME = "photo-backup"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val started = AtomicBoolean(false)

    @Volatile
    private var startedAt = 0L

    @Volatile
    private var last: WidgetSnapshot? = null

    @Volatile
    private var lastWidgetUpdate = 0L

    fun start(context: Context) {
        val app = context.applicationContext
        if (!started.compareAndSet(false, true)) return
        startedAt = SystemClock.elapsedRealtime()
        last = WidgetStore.read(app)
        scope.launch {
            delay(500L)
            while (isActive) {
                runCatching { tick(app) }
                delay(1000L)
            }
        }
    }

    /** Runs one step at once, e.g. after Pause or Resume on the notification. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        start(app)
        scope.launch { runCatching { tick(app) } }
    }

    private suspend fun tick(app: Context) {
        val services = runCatching { DriveLive.services }.getOrNull() ?: return
        val userId = runCatching { DriveLive.context.userId }.getOrNull()
        var paused = BackupNotification.paused(app)
        if (userId == null) {
            if (SystemClock.elapsedRealtime() - startedAt < STARTUP_GRACE_MS) {
                // The app may still be reading the session: only a Pause made just now shows from what is stored.
                val stored = WidgetStore.read(app)
                if (stored.signedIn && paused) {
                    val snap = stored.copy(state = BackupState.Paused)
                    publish(app, snap)
                    notify(app, snap)
                }
                return
            }
            // Signed out: nothing of the account stays in the widgets or in this file.
            WidgetStore.setNeedsOpen(app, false)
            WidgetStore.setLastBackupMs(app, 0L)
            if (paused) {
                BackupNotification.setPaused(app, false)
                paused = false
            }
            val out = WidgetSnapshot(signedIn = false, state = BackupState.SignedOut)
            publish(app, out)
            notify(app, out)
            return
        }
        val plan = runCatching { DriveLive.plan.value }.getOrNull()
        val status = services.backup.status.value
        val settings = services.backup.settings.value
        val busy = status.phase == BackupStatus.Phase.Scanning || status.phase == BackupStatus.Phase.Uploading
        if (paused && !settings.photos) {
            BackupNotification.setPaused(app, false)
            paused = false
        }
        // The worker takes a moment to stop after Pause; if the app started a backup again after that, the pause is over.
        if (paused && busy && System.currentTimeMillis() - BackupNotification.pausedAt(app) > 8000L) {
            BackupNotification.setPaused(app, false)
            paused = false
        }
        val needsOpen = reconcileNeedsOpen(app, status, settings, paused)
        var snap = buildSnapshot(plan, status, settings, paused, needsOpen, WidgetStore.read(app), WidgetStore.lastBackupMs(app))
        if (snap.state == BackupState.BackedUp && last?.state != BackupState.BackedUp) {
            val now = status.lastBackup?.toEpochMilli() ?: System.currentTimeMillis()
            WidgetStore.setLastBackupMs(app, now)
            snap = snap.copy(lastBackupMs = now)
        }
        if (snap.state == BackupState.Off || snap.state == BackupState.BackedUp ||
            snap.state == BackupState.Failed || snap.state == BackupState.StorageFull
        ) {
            if (WidgetStore.needsOpen(app)) WidgetStore.setNeedsOpen(app, false)
        }
        publish(app, snap)
        notify(app, snap)
    }

    private fun reconcileNeedsOpen(
        app: Context,
        status: BackupStatus,
        settings: BackupSettings,
        paused: Boolean,
    ): Boolean {
        if (!settings.photos || paused) {
            if (WidgetStore.needsOpen(app)) WidgetStore.setNeedsOpen(app, false)
            return false
        }
        if (status.waitingForApp) {
            WidgetStore.setNeedsOpen(app, true)
            return true
        }
        val busy = status.phase == BackupStatus.Phase.Scanning || status.phase == BackupStatus.Phase.Uploading
        if (busy) {
            if (WidgetStore.needsOpen(app)) WidgetStore.setNeedsOpen(app, false)
            return false
        }
        if (status.phase == BackupStatus.Phase.Idle && status.total > 0 &&
            status.done >= status.total && status.failed == 0
        ) {
            if (WidgetStore.needsOpen(app)) WidgetStore.setNeedsOpen(app, false)
            return false
        }
        if (status.phase == BackupStatus.Phase.Idle && (status.waiting > 0 || status.done < status.total)) {
            if (stoppedByTimeout(app)) {
                WidgetStore.setNeedsOpen(app, true)
                return true
            }
        }
        return WidgetStore.needsOpen(app)
    }

    /** WorkManager stopped the worker because a dataSync service ran out of time (Android 15 and later, DA-1008). */
    private fun stoppedByTimeout(app: Context): Boolean = runCatching {
        val infos = WorkManager.getInstance(app).getWorkInfosForUniqueWork(ONE_TIME).get()
        infos.any { it.stopReason == WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT }
    }.getOrDefault(false)

    private fun buildSnapshot(
        plan: PlanInfo?,
        status: BackupStatus,
        settings: BackupSettings,
        paused: Boolean,
        needsOpen: Boolean,
        prev: WidgetSnapshot,
        lastMs: Long,
    ): WidgetSnapshot {
        val used = plan?.used ?: prev.storageUsed
        val total = plan?.limit ?: prev.storageTotal
        val full = plan != null && plan.limit > 0L && plan.used >= plan.limit
        val busy = status.phase == BackupStatus.Phase.Scanning || status.phase == BackupStatus.Phase.Uploading
        val state = when {
            !settings.photos -> BackupState.Off
            full -> BackupState.StorageFull
            paused || status.phase == BackupStatus.Phase.Paused -> BackupState.Paused
            busy -> BackupState.BackingUp
            status.phase == BackupStatus.Phase.WaitingForWifi -> BackupState.WaitingForWifi
            status.phase == BackupStatus.Phase.Idle && status.failed > 0 -> BackupState.Failed
            needsOpen || status.waitingForApp -> BackupState.NeedsAppOpen
            status.phase == BackupStatus.Phase.Blocked -> BackupState.NeedsAppOpen
            status.phase == BackupStatus.Phase.Off -> BackupState.Off
            status.total > 0 && status.done >= status.total && status.waiting == 0 -> BackupState.BackedUp
            status.total == 0 && status.phase == BackupStatus.Phase.Idle -> BackupState.BackedUp
            else -> BackupState.Ready
        }
        return WidgetSnapshot(
            signedIn = true,
            photosOn = settings.photos,
            storageUsed = used.coerceAtLeast(0L),
            storageTotal = total.coerceAtLeast(0L),
            done = status.done.coerceAtLeast(0),
            total = status.total.coerceAtLeast(0),
            failed = status.failed.coerceAtLeast(0),
            lastBackupMs = if (state == BackupState.BackedUp) lastMs else prev.lastBackupMs,
            state = state,
        )
    }

    private suspend fun publish(app: Context, snap: WidgetSnapshot) {
        val prev = last
        if (prev == snap) return
        WidgetStore.write(app, snap)
        last = snap
        val changed = prev == null || prev.state != snap.state ||
            prev.signedIn != snap.signedIn || prev.photosOn != snap.photosOn
        val now = SystemClock.elapsedRealtime()
        // A few times a minute at most, and at once when what a widget says has changed.
        if (changed || now - lastWidgetUpdate >= WIDGET_EVERY_MS) {
            lastWidgetUpdate = now
            WidgetStore.updateWidgets(app)
        }
    }

    private fun notify(app: Context, snap: WidgetSnapshot) {
        when (snap.state) {
            BackupState.BackingUp -> BackupNotification.showProgress(app, snap.done, snap.total)
            BackupState.Paused -> BackupNotification.showPaused(app, snap.done, snap.total)
            else -> BackupNotification.clear(app)
        }
    }
}

/** Runs at process start, before any window, and starts [WidgetSync]. */
class WidgetInitProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        val app = context?.applicationContext ?: return false
        Handler(Looper.getMainLooper()).post { WidgetSync.start(app) }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
