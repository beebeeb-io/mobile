package io.beebeeb.drive.live.backup

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.beebeeb.drive.R
import io.beebeeb.drive.core.BackupSettings
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.photos.PreviewJob
import io.beebeeb.drive.live.system.NotificationChannels
import io.beebeeb.drive.live.system.Networks
import io.beebeeb.drive.live.toDriveError
import io.beebeeb.drive.live.transfers.UploadBackground
import io.beebeeb.drive.widget.WidgetRoute
import io.beebeeb.drive.widget.WidgetRouteActivity
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.beebeeb_uniffi.AssetKindData
import uniffi.beebeeb_uniffi.BackupConfigurationData
import uniffi.beebeeb_uniffi.BackupCopyStateData
import uniffi.beebeeb_uniffi.BackupServiceHandle
import uniffi.beebeeb_uniffi.ServiceCoordinatorHandle
import uniffi.beebeeb_uniffi.ServiceException
import uniffi.beebeeb_uniffi.UploadServiceHandle

/** How one backup pass ended. */
enum class PassResult { Done, More, Deferred, Stopped, Failed, NoAccess }

/**
 * Photo backup for one process: one [BackupServiceHandle] made on the upload service FileCore opened, the
 * MediaStore observer, the device and session registration, and the "Camera Roll" folder under Backups.
 *
 * `LiveBackup` (the screen side) calls [start] once, [update] with a person's settings, [runNow], [backUpAgain],
 * [relocateFolder] and reads [stoppedReason], [folder], [settingsOf]. Worker runs go through [run].
 */
object PhotoBackup {
    private const val PREFS = "drive_backup"
    private const val KEY_ENABLED = PhotoBackupWork.KEY_ENABLED
    private const val KEY_WIFI_ONLY = PhotoBackupWork.KEY_WIFI_ONLY
    private const val KEY_VIDEOS = "videos"
    private const val KEY_NOTICE = "backup_notice_state"
    private const val NOTICE_NONE = ""
    private const val NOTICE_FINISHED = "finished"
    private const val NOTICE_ATTENTION = "attention"
    private const val ID_FINISHED = 5204
    private const val ID_ATTENTION = 5205
    private const val MAX_PAGES = 500

    @Volatile
    private var installed: LiveContext? = null
    @Volatile
    private var backup: BackupServiceHandle? = null
    @Volatile
    private var coordinator: ServiceCoordinatorHandle? = null
    @Volatile
    private var manifest: ManifestStore? = null
    @Volatile
    private var source: MediaSource? = null
    @Volatile
    private var folderId: String? = null
    @Volatile
    private var observer: ContentObserver? = null
    @Volatile
    private var handler: Handler? = null

    private val passRunning = AtomicBoolean(false)
    private val opening = Mutex()
    private val change = Runnable { onMediaChanged() }

    /** True while a backup pass is running. */
    val running: Boolean get() = passRunning.get()

    /** Photos this phone could not read in this pass; they are passed over until the app starts again. */
    val unreadableCount: Int get() = source?.unreadable?.size ?: 0

    /** Ids of the photos this phone could not read in this pass. */
    val unreadableIds: Set<String> get() = source?.unreadable?.toSet().orEmpty()

    /** Set when the last stop came from core; cleared when a pass runs again. */
    @Volatile
    var stoppedReason: String? = null
        private set

    /** The last failure's words; null when the last call worked. */
    @Volatile
    var failure: String? = null
        private set

    /** Set when the device or session registration failed; backup keeps running regardless. */
    @Volatile
    var registrationFailure: String? = null
        private set

    /** The `Camera Roll` folder of this device under Backups, while the backup is open. */
    val folder: String? get() = folderId

    /** Hands a service coordinator made on this backup to [PhotoBackup]; it is closed before a new backup handle. */
    fun attachCoordinator(handle: ServiceCoordinatorHandle) {
        runCatching { coordinator?.close() }
        coordinator = handle
    }

    /** This object while a backup service is open; the worker checks it before running. */
    fun active(): PhotoBackup? = if (installed != null && backup != null) this else null

    /** Hooks the backup to a vault; call once from `LiveBackup`'s setup. */
    fun start(c: LiveContext) {
        if (installed === c) return
        installed = c
        c.onOpen { open() }
        c.onClose { close() }
        c.onSignOut("photo backup", needsServer = false) { signOut() }
        c.onRevoked { revoked() }
    }

    fun settingsOf(c: LiveContext? = installed): BackupSettings {
        val ctx = c ?: installed ?: return BackupSettings()
        val p = prefs(ctx)
        return BackupSettings(
            photos = p.getBoolean(KEY_ENABLED, false),
            videos = p.getBoolean(KEY_VIDEOS, true),
            wifiOnly = p.getBoolean(KEY_WIFI_ONLY, true),
            albums = p.getString("albums", null)?.let { raw ->
                runCatching { org.json.JSONArray(raw).let { a -> List(a.length()) { a.getString(it) } } }.getOrNull()
            },
        )
    }

    /** The person turned backup on or off, or changed Wi-Fi only or videos. [wasOn]: how the switch stood before. */
    suspend fun update(settings: BackupSettings, wasOn: Boolean) {
        val c = installed ?: return
        val p = prefs(c)
        p.edit()
            .putBoolean(KEY_ENABLED, settings.photos)
            .putBoolean(KEY_WIFI_ONLY, settings.wifiOnly)
            .putBoolean(KEY_VIDEOS, settings.videos)
            .apply()
        source?.let {
            it.videos = settings.videos
            it.albums = settings.albums
        }
        val userId = c.userId
        if (!settings.photos || userId == null) {
            stopObserver()
            PhotoBackupWork.cancel(c.app)
            if (userId != null) BackupRegister.stop(c, p)
            // The running pass sees the switch and ends; what it queued waits instead of being cancelled.
            withTimeoutOrNull(10_000) { while (passRunning.get()) delay(100) }
            holdUploads(true)
            closeHandle()
            return
        }
        if (!wasOn) BackupNotification.setPaused(c.app, false)
        startObserver(c)
        opening.withLock {
            val handle = backup
            val folder = folderId
            if (handle != null && folder != null) {
                val cfg = configuration(c, userId, folder, settings)
                try {
                    c.core { handle.configure(cfg) }
                    failure = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    failure = e.message ?: e.javaClass.simpleName
                }
                PhotoBackupWork.schedule(c.app, settings.wifiOnly)
            } else {
                openLocked(c, userId, settings, startup = false)
            }
        }
        // Switched on by the person: a stop from before does not hold any more. Outside the lock.
        if (!wasOn && stoppedReason != null) {
            relocateFolder()
            backUpAgain()
        }
        PhotoBackupWork.trigger(c.app, settings.wifiOnly, now = true)
    }

    /** Does [work] for each upload of this backup that still waits in core's queue. */
    private suspend fun eachQueued(c: LiveContext, work: (UploadServiceHandle, Long) -> Unit) {
        val waiting = manifest?.load().orEmpty().filter { it.state == BackupCopyStateData.QUEUED }.map { it.fileId }.toSet()
        if (waiting.isEmpty()) return
        try {
            val uploads = FileCore.of(c).handles().uploads
            c.core {
                for (row in uploads.list()) {
                    if (row.fileId !in waiting || row.state == "succeeded" || row.state == "cancelled") continue
                    runCatching { work(uploads, row.id) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failure = e.message ?: e.javaClass.simpleName
        }
    }

    /** Pause and Resume of the notification, for what was already queued. */
    suspend fun holdUploads(hold: Boolean) {
        val c = installed ?: return
        eachQueued(c) { uploads, id -> if (hold) uploads.pause(id) else uploads.resume(id) }
    }

    /** Tells the server that this phone's backup still works. */
    suspend fun beat() {
        val c = installed ?: return
        BackupRegister.beat(c, prefs(c))
    }

    /** Core reads its list once, when the service is made: it is changed only while none is open. */
    suspend fun resetFailures(change: (Context) -> Int): Int {
        val c = installed ?: return 0
        val userId = c.userId ?: return 0
        var waited = 0
        while (passRunning.get() && waited++ < 240) delay(250)
        closeHandle()
        val changed = withContext(Dispatchers.IO) { change(c.app) }
        openHandle(c, userId, settingsOf(c), startup = true)
        PhotoBackupWork.trigger(c.app, PhotoBackupWork.wifiOnly(c.app), now = true)
        return changed
    }

    // MARK: Passes

    /** Runs backup pages until none remain, uploads are full (More), the network defers, or core stops. */
    suspend fun run(shouldStop: () -> Boolean): PassResult {
        val c = installed ?: return PassResult.Done
        val handle = backup ?: return PassResult.Done
        val src = source ?: return PassResult.Failed
        if (!passRunning.compareAndSet(false, true)) return PassResult.More
        val pass = try {
            runPages(c, src, handle, shouldStop)
        } finally {
            passRunning.set(false)
        }
        try {
            noteOutcome(c, src, pass.result, pass.worked)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
        return pass.result
    }

    private class PassOutcome(val result: PassResult, val worked: Boolean)

    private suspend fun runPages(
        c: LiveContext,
        src: MediaSource,
        handle: BackupServiceHandle,
        shouldStop: () -> Boolean,
    ): PassOutcome {
        src.accessLost = false
        stoppedReason = null
        var pages = 0
        while (pages < MAX_PAGES) {
            if (shouldStop()) return PassOutcome(PassResult.More, false)
            if (BackupNotification.paused(c.app) || !settingsOf(c).photos) return PassOutcome(PassResult.Done, false)
            val net = networkName(c)
            if (net == "offline") return PassOutcome(PassResult.Deferred, false)
            src.reachedEnd = false
            val skipped = src.unreadable.size
            val batch = try {
                // Its own thread: copying photos takes long, and the rest of the app does not wait for it.
                withContext(Dispatchers.IO) { handle.nextBatch(AssetKindData.PHOTO, net, System.currentTimeMillis()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // A photo that can't be read is passed over in the next round. Ends by itself: each round adds one.
                if (!src.accessLost && src.unreadable.size > skipped) continue
                if (e is ServiceException.SessionExpired || e is ServiceException.SessionRequired) c.refused(null)
                failure = e.toDriveError().text
                return PassOutcome(if (src.accessLost) PassResult.NoAccess else PassResult.Failed, pages > 0)
            }
            pages++
            failure = null
            batch.stoppedReason?.let {
                stoppedReason = it
                return PassOutcome(PassResult.Stopped, true)
            }
            if (batch.deferredForNetwork) return PassOutcome(PassResult.Deferred, pages > 1)
            if (batch.checkFailed) return PassOutcome(PassResult.Failed, true)
            if (batch.queued > 0u) kickUploadsFor(c)
            if (batch.snapshotComplete || src.reachedEnd) {
                return PassOutcome(if (batch.queued > 0u) PassResult.More else PassResult.Done, true)
            }
            if (batch.queued == 0uL && batch.alreadyBackedUp == 0uL) {
                return PassOutcome(if (src.accessLost) PassResult.NoAccess else PassResult.More, true)
            }
        }
        return PassOutcome(PassResult.More, true)
    }

    /** Posts "backup finished" or "needs attention" once per change of state, when the switch and Android allow it. */
    private suspend fun noteOutcome(c: LiveContext, src: MediaSource, result: PassResult, worked: Boolean) {
        if (!worked && result == PassResult.Done) return
        val app = c.app
        val p = prefs(c)
        val last = p.getString(KEY_NOTICE, NOTICE_NONE) ?: NOTICE_NONE
        val counts = withContext(Dispatchers.IO) { BackupInsightsStore.counts(app) }
        val attention = counts.failed + src.unreadable.size > 0 || stoppedReason != null || src.accessLost
        val finished = !attention && result == PassResult.Done && worked && counts.queued == 0
        val state = when {
            attention -> NOTICE_ATTENTION
            finished -> NOTICE_FINISHED
            result == PassResult.Deferred -> last
            else -> NOTICE_NONE
        }
        if (state == NOTICE_NONE) {
            if (last != NOTICE_NONE) p.edit().putString(KEY_NOTICE, NOTICE_NONE).apply()
            return
        }
        if (state == last) return
        val wantFinished = state == NOTICE_FINISHED
        if (!notificationsWanted(wantFinished) || !notificationAllowed(app)) return
        postNotice(app, wantFinished)
        p.edit().putString(KEY_NOTICE, state).apply()
    }

    private fun notificationsWanted(finished: Boolean): Boolean {
        val s = runCatching { DriveLive.services.settings.notifications.value }.getOrNull()
        val push = s?.push ?: true
        if (!push) return false
        return if (finished) s?.backupComplete ?: false else s?.needsAttention ?: true
    }

    private fun notificationAllowed(app: Context): Boolean = runCatching {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        granted && NotificationManagerCompat.from(app).areNotificationsEnabled()
    }.getOrDefault(false)

    private fun postNotice(app: Context, finished: Boolean) {
        NotificationChannels.ensure(app)
        val id = if (finished) ID_FINISHED else ID_ATTENTION
        val other = if (finished) ID_ATTENTION else ID_FINISHED
        val channel = if (finished) NotificationChannels.backupFinished else NotificationChannels.backupAttention
        val title = app.getString(if (finished) R.string.notify_backup_done else R.string.notify_backup_attention)
        val text = app.getString(if (finished) R.string.backup_all_backed_up else R.string.backup_notify_attention)
        val open = PendingIntent.getActivity(
            app,
            id,
            WidgetRouteActivity.intent(app, WidgetRoute.Backups),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(app, channel)
            .setSmallIcon(R.drawable.ic_backup_status)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        runCatching {
            val nm = NotificationManagerCompat.from(app)
            nm.cancel(other)
            nm.notify(id, notification)
        }
    }

    /** Starts the upload worker for queued backups. */
    fun kickUploads() {
        installed?.let { kickUploadsFor(it) }
    }

    private fun kickUploadsFor(c: LiveContext) {
        runCatching { UploadBackground.start(c.app) }
    }

    /** A screen asked for a pass now. */
    fun runNow() {
        val c = installed ?: return
        cleanupOrphans(c)
        PhotoBackupWork.trigger(c.app, PhotoBackupWork.wifiOnly(c.app), now = true)
    }

    suspend fun backUpAgain() {
        val c = installed ?: return
        val handle = backup ?: return
        try {
            c.core { handle.backUpAgain() }
            stoppedReason = null
            failure = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failure = e.message ?: e.javaClass.simpleName
        }
        PhotoBackupWork.trigger(c.app, PhotoBackupWork.wifiOnly(c.app), now = true)
    }

    /** Finds this device's folder again after the configured one was deleted, and configures it. */
    suspend fun relocateFolder(): String? {
        val c = installed ?: return null
        val userId = c.userId ?: return null
        val p = prefs(c)
        p.edit().remove("device_folder_$userId").remove("roll_folder_$userId").apply()
        try {
            FileCore.of(c).handles()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failure = e.message ?: e.javaClass.simpleName
            return null
        }
        val found = BackupFolder.cameraRoll(c, userId, p, force = true) ?: return null
        folderId = found
        PreviewJob.ownDeviceFolder = found
        val handle = backup
        if (handle != null) {
            val cfg = configuration(c, userId, found, settingsOf(c))
            try {
                c.core { handle.configure(cfg) }
                stoppedReason = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failure = e.message ?: e.javaClass.simpleName
                return null
            }
        }
        return found
    }

    // MARK: Open / close

    private suspend fun open() {
        val c = installed ?: return
        val userId = c.userId ?: return
        val settings = settingsOf(c)
        if (!settings.photos) return
        cleanupOrphans(c)
        startObserver(c)
        PhotoBackupWork.schedule(c.app, settings.wifiOnly)
        openHandle(c, userId, settings, startup = true)
        PhotoBackupWork.trigger(c.app, settings.wifiOnly)
    }

    private fun close() {
        stopObserver()
        closeHandle()
    }

    private fun signOut(): Boolean {
        val c = installed
        clear(c)
        return true
    }

    private fun revoked() {
        clear(installed)
    }

    private fun clear(c: LiveContext?) {
        closeHandle()
        stopObserver()
        c?.let {
            PhotoBackupWork.cancel(it.app)
            prefs(it).edit().clear().apply()
            deleteStore(it.app)
        }
        folderId = null
        stoppedReason = null
        PreviewJob.ownDeviceFolder = null
        PreviewJob.manifestFile = null
    }

    private suspend fun openHandle(c: LiveContext, userId: String, settings: BackupSettings, startup: Boolean) {
        opening.withLock {
            if (!startup || backup == null) openLocked(c, userId, settings, startup)
        }
    }

    private suspend fun openLocked(c: LiveContext, userId: String, settings: BackupSettings, startup: Boolean) {
        closeHandle()
        // Core allows one backup service: the old one lives until its pass has ended.
        withTimeoutOrNull(30_000) { while (passRunning.get()) delay(100) }
        val p = prefs(c)
        try {
            val handles = FileCore.of(c).handles()
            val src = MediaSource(c.app, settings.videos, settings.albums)
            val store = ManifestStore(c.app, userId)
            store.onSettled = src::dropExports
            PreviewJob.manifestFile = store.file
            val folder = BackupFolder.cameraRoll(c, userId, p, force = false)
            if (folder == null) {
                failure = "backup folder unavailable"
                store.close()
                return
            }
            PreviewJob.ownDeviceFolder = folder
            val cfg = configuration(c, userId, folder, settings)
            val handle = c.core { c.client.backup(handles.uploads, src, store, cfg) }
            try {
                if (startup) c.core { handle.configureSaved(cfg) } else c.core { handle.configure(cfg) }
            } catch (e: Throwable) {
                runCatching { handle.close() }
                throw e
            }
            // Another account can have come in the meantime.
            if (c.userId != userId) { runCatching { handle.close() }; store.close(); return }
            backup = handle
            source = src
            manifest = store
            folderId = folder
            stoppedReason = runCatching { c.core { handle.stoppedReason() } }.getOrNull()
            failure = null
            PhotoBackupWork.schedule(c.app, settings.wifiOnly)
            registrationFailure = BackupRegister.register(c, p)
            PhotoBackupWork.trigger(c.app, settings.wifiOnly)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failure = e.message ?: e.javaClass.simpleName
            closeHandle()
        }
    }

    private fun closeHandle() {
        val coord = coordinator
        val handle = backup
        coordinator = null
        backup = null
        source = null
        if (coord != null) runCatching { coord.close() }
        if (handle != null) runCatching { handle.close() }
        manifest?.close()
        manifest = null
    }

    private fun configuration(c: LiveContext, userId: String, folder: String, settings: BackupSettings): BackupConfigurationData =
        BackupFolder.configuration(c, userId, folder, settings, prefs(c))

    // MARK: Media changes

    private fun onMediaChanged() {
        val c = installed ?: return
        if (active() == null) return
        PhotoBackupWork.trigger(c.app, PhotoBackupWork.wifiOnly(c.app))
    }

    private fun startObserver(c: LiveContext) {
        if (observer != null) return
        val h = Handler(Looper.getMainLooper())
        val obs = PhotoBackupWork.observe(c, h, settingsOf(c).videos, change)
        handler = h
        observer = obs
    }

    private fun stopObserver() {
        val obs = observer
        val h = handler
        observer = null
        handler = null
        h?.removeCallbacks(change)
        if (obs != null) runCatching { installed?.app?.contentResolver?.unregisterContentObserver(obs) }
    }

    // MARK: Helpers

    private fun networkName(c: LiveContext): String {
        val net = runCatching { Networks.of(c.app) }.getOrNull() ?: return "wifi"
        return when {
            !net.online.value -> "offline"
            net.onMobileData.value -> "cellular"
            else -> "wifi"
        }
    }

    private fun prefs(c: LiveContext): SharedPreferences = c.app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun cleanupOrphans(c: LiveContext) = BackupFolder.cleanupExports(c.app)

    private fun deleteStore(app: Context) {
        val dir = File(app.noBackupFilesDir, "backup")
        File(dir, "beebeeb-backup.db").delete()
        File(dir, "beebeeb-backup.db-wal").delete()
        File(dir, "beebeeb-backup.db-shm").delete()
        File(dir, "export").deleteRecursively()
    }
}
