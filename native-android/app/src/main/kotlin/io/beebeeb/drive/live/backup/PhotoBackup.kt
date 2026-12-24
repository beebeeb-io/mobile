package io.beebeeb.drive.live.backup

import android.content.Context
import android.content.SharedPreferences
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import io.beebeeb.drive.core.BackupSettings
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.photos.PreviewJob
import io.beebeeb.drive.live.system.Networks
import io.beebeeb.drive.live.transfers.UploadBackground
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import uniffi.beebeeb_uniffi.AssetKindData
import uniffi.beebeeb_uniffi.BackupConfigurationData
import uniffi.beebeeb_uniffi.BackupServiceHandle
import uniffi.beebeeb_uniffi.ServiceCoordinatorHandle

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
    private const val KEY_ENABLED = "photos_enabled"
    private const val KEY_WIFI_ONLY = PhotoBackupWork.KEY_WIFI_ONLY
    private const val KEY_VIDEOS = "videos"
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
    private val change = Runnable { onMediaChanged() }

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
        )
    }

    /** The person turned backup on or off, or changed Wi-Fi only or videos. */
    suspend fun update(settings: BackupSettings) {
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
            closeHandle()
            stopObserver()
            PhotoBackupWork.cancel(c.app)
            return
        }
        startObserver(c)
        val handle = backup
        val folder = folderId
        if (handle != null && folder != null) {
            val cfg = configuration(c, userId, folder, settings)
            try {
                c.core { handle.configure(cfg) }
                stoppedReason = null
                failure = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failure = e.message ?: e.javaClass.simpleName
            }
            PhotoBackupWork.schedule(c.app, settings.wifiOnly)
        } else {
            openHandle(c, userId, settings, startup = false)
        }
        PhotoBackupWork.trigger(c.app, settings.wifiOnly)
    }

    // MARK: Passes

    /** Runs backup pages until none remain, uploads are full (More), the network defers, or core stops. */
    suspend fun run(shouldStop: () -> Boolean): PassResult {
        val c = installed ?: return PassResult.Done
        val handle = backup ?: return PassResult.Done
        val src = source ?: return PassResult.Failed
        if (!passRunning.compareAndSet(false, true)) return PassResult.More
        try {
            src.accessLost = false
            stoppedReason = null
            var guard = 0
            while (guard++ < MAX_PAGES) {
                if (shouldStop()) return PassResult.More
                val net = networkName(c)
                if (net == "offline") return PassResult.Deferred
                val batch = try {
                    c.core { handle.nextBatch(AssetKindData.PHOTO, net, System.currentTimeMillis()) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    failure = e.message ?: e.javaClass.simpleName
                    return if (src.accessLost) PassResult.NoAccess else PassResult.Failed
                }
                batch.stoppedReason?.let {
                    stoppedReason = it
                    return PassResult.Stopped
                }
                if (batch.deferredForNetwork) return PassResult.Deferred
                if (batch.checkFailed) return PassResult.Failed
                if (batch.queued > 0u) kickUploadsFor(c)
                if (batch.snapshotComplete) return if (batch.queued > 0u) PassResult.More else PassResult.Done
                if (batch.queued == 0uL && batch.alreadyBackedUp == 0uL) {
                    return if (src.accessLost) PassResult.NoAccess else PassResult.More
                }
            }
            return PassResult.More
        } finally {
            passRunning.set(false)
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
        PhotoBackupWork.trigger(c.app, PhotoBackupWork.wifiOnly(c.app))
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
        PhotoBackupWork.trigger(c.app, PhotoBackupWork.wifiOnly(c.app))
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
        closeHandle()
        val p = prefs(c)
        try {
            val handles = FileCore.of(c).handles()
            val src = MediaSource(c.app, settings.videos, settings.albums)
            val store = ManifestStore(c.app, userId)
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
            backup = handle
            source = src
            manifest = store
            folderId = folder
            stoppedReason = runCatching { c.core { handle.stoppedReason() } }.getOrNull()
            failure = null
            PhotoBackupWork.schedule(c.app, settings.wifiOnly)
            registrationFailure = BackupRegister.register(c, p)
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
