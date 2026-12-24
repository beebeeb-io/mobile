package io.beebeeb.drive.live.backup

import android.content.Context
import android.content.SharedPreferences
import io.beebeeb.drive.R
import io.beebeeb.drive.core.BackupAlbum
import io.beebeeb.drive.core.BackupDevice
import io.beebeeb.drive.core.BackupInsights
import io.beebeeb.drive.core.BackupService
import io.beebeeb.drive.core.BackupSettings
import io.beebeeb.drive.core.BackupStatus
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.MailBackup
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.system.Networks
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uniffi.beebeeb_uniffi.backupStopWords

/**
 * The screen side of backup: settings kept in the app's preferences, the status built from [PhotoBackup] and its
 * manifest, the device and mail lists, insights and the actions on them. Why a backup stopped is core's reason
 * and the text shown is core's words for it (`backupStopWords`).
 */
class LiveBackup(private val c: LiveContext) : BackupService {
    private val prefs: SharedPreferences = c.app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val _status = MutableStateFlow(BackupStatus())
    private val _settings = MutableStateFlow(BackupSettings())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val status: StateFlow<BackupStatus> = _status.asStateFlow()
    override val settings: StateFlow<BackupSettings> = _settings.asStateFlow()

    init {
        PhotoBackup.start(c)
        ContactsBackup.start(c)
        CalendarBackup.start(c)
        _settings.value = loadSettings()
        c.onOpen { refresh() }
        c.onClose {
            _status.value = BackupStatus()
            _settings.value = loadSettings()
        }
        c.onSignOut("backup settings", needsServer = false) {
            _status.value = BackupStatus()
            _settings.value = loadSettings()
            true
        }
        c.onRevoked {
            _status.value = BackupStatus()
            _settings.value = loadSettings()
        }
        scope.launch {
            while (true) {
                refresh()
                val s = _status.value
                val busy = s.phase == BackupStatus.Phase.Scanning || s.phase == BackupStatus.Phase.Uploading
                delay(if (busy) 2000L else 5000L)
            }
        }
    }

    /** Stops the status loop; called when the whole live layer closes. */
    fun close() {
        scope.cancel()
    }

    override suspend fun update(settings: BackupSettings) {
        val wasOn = _settings.value.photos
        prefs.edit()
            .putBoolean(KEY_ENABLED, settings.photos)
            .putBoolean(KEY_VIDEOS, settings.videos)
            .putBoolean(KEY_WIFI_ONLY, settings.wifiOnly)
            .putBoolean(KEY_CONTACTS, settings.contacts)
            .putBoolean(KEY_CALENDAR, settings.calendar)
            .putBoolean(KEY_WHILE_LOCKED, settings.whileLocked)
            .apply {
                if (settings.albums == null) remove(KEY_ALBUMS) else putString(KEY_ALBUMS, JSONArray(settings.albums).toString())
            }
            .apply()
        _settings.value = settings
        PhotoBackup.update(settings, wasOn)
        refresh()
        if (settings.photos && PhotoBackup.folder == null && PhotoBackup.failure != null &&
            (settings.albums?.any { it.startsWith("content://") } == true || MediaLibrary.hasAccess(c.app))) {
            throw DriveError(DriveError.Kind.Other, PhotoBackup.failure ?: NOT_STARTED)
        }
    }

    override suspend fun albums(): List<BackupAlbum> = withContext(Dispatchers.IO) {
        val chosen = _settings.value.albums
        when {
            chosen == null -> MediaLibrary.buckets(c.app, _settings.value.videos)
            chosen.isEmpty() -> emptyList()
            chosen == listOf(LIMITED_SENTINEL) -> emptyList()
            else -> {
                val names = MediaLibrary.names(c.app, chosen)
                chosen.map { BackupAlbum(it, names[it] ?: it.substringAfterLast('/'), 1) }
            }
        }
    }

    override suspend fun runNow(force: Boolean) {
        requireAccount()
        val wifiOnly = _settings.value.wifiOnly
        val net = runCatching { Networks.of(c.app) }.getOrNull()
        val mobile = net?.onMobileData?.value == true
        if (wifiOnly && mobile && !force) throw DriveError(DriveError.Kind.Refused, WAITING_FOR_WIFI)
        if (wifiOnly && mobile && force) {
            PhotoBackupWork.trigger(c.app, wifiOnly = false, now = true)
        } else {
            PhotoBackup.runNow()
        }
        val ignoreWifi = wifiOnly && mobile && force
        // Mobile data for once is not a yes to replacing a good backup by a much smaller one: that is [replaceRefused].
        if (_settings.value.contacts) ContactsBackup.runNow(false, ignoreWifi)
        if (_settings.value.calendar) CalendarBackup.runNow(false, ignoreWifi)
        refresh()
    }

    override suspend fun replaceRefused(category: BackupStatus.Kind) {
        requireAccount()
        val wifiOnly = _settings.value.wifiOnly
        val mobile = runCatching { Networks.of(c.app) }.getOrNull()?.onMobileData?.value == true
        if (wifiOnly && mobile) throw DriveError(DriveError.Kind.Refused, WAITING_FOR_WIFI)
        when (category) {
            BackupStatus.Kind.Contacts -> ContactsBackup.replaceRefused()
            BackupStatus.Kind.Calendar -> CalendarBackup.replaceRefused()
        }
        refresh()
    }

    override suspend fun backUpAgain() {
        requireAccount()
        PhotoBackup.relocateFolder()
        PhotoBackup.backUpAgain()
        refresh()
    }

    override suspend fun setPaused(paused: Boolean) {
        requireAccount()
        BackupNotification.setPaused(c.app, paused)
        PhotoBackup.holdUploads(paused)
        if (paused) {
            PhotoBackupWork.cancel(c.app)
            BackupNotification.showPaused(c.app, _status.value.done, _status.value.total)
        } else {
            val s = loadSettings()
            PhotoBackupWork.schedule(c.app, s.wifiOnly)
            PhotoBackupWork.trigger(c.app, s.wifiOnly, now = true)
        }
        refresh()
    }

    override suspend fun insights(): BackupInsights = withContext(Dispatchers.IO) {
        BackupInsightsStore.read(c.app, _settings.value)
    }

    override suspend fun retryFailed() {
        requireAccount()
        PhotoBackup.resetFailures { BackupInsightsStore.resetAllFailures(it) }
        refresh()
    }

    override suspend fun retry(failureID: String) {
        requireAccount()
        PhotoBackup.resetFailures { BackupInsightsStore.resetFailure(it, failureID) }
        refresh()
    }

    override suspend fun exportLog(): File = withContext(Dispatchers.IO) {
        BackupInsightsStore.exportLog(c, _settings.value, stoppedWords())
    }

    override suspend fun requestGuide(app: String) {
        requireAccount()
        c.http.json("POST", "/api/v1/feedback/app-requests", JSONObject().put("app_name", app.take(100)))
    }

    override suspend fun devices(): List<BackupDevice> = withContext(c.io) {
        Devices.of(c, PhotoBackup.folder)
    }

    override suspend fun mailBackup(): MailBackup? = withContext(c.io) {
        MailBackupFolders.of(c)
    }

    override suspend fun turnOffMailBackup(moveToTrash: Boolean) {
        withContext(c.io) { MailBackupFolders.turnOff(c, moveToTrash) }
        refresh()
    }

    // MARK: Status

    private suspend fun refresh() {
        val s = loadSettings()
        if (_settings.value != s) _settings.value = s
        _status.value = buildStatus(s)
    }

    private suspend fun buildStatus(s: BackupSettings): BackupStatus {
        if (c.userId == null) return BackupStatus(phase = BackupStatus.Phase.Off)
        if (!s.photos && !s.contacts && !s.calendar) return BackupStatus(phase = BackupStatus.Phase.Off)
        val contacts = ContactsBackup.category(c)
        val calendar = CalendarBackup.category(c)
        val counts = withContext(Dispatchers.IO) { BackupInsightsStore.counts(c.app) }
        val last = counts.lastBackupMs?.let { Instant.ofEpochMilli(it) }
        if (!s.photos) {
            return BackupStatus(
                phase = BackupStatus.Phase.Idle,
                done = 0,
                total = 0,
                lastBackup = last,
                contacts = contacts,
                calendar = calendar,
            )
        }
        val picked = s.albums?.count { it.startsWith("content://") } ?: 0
        if (picked == 0 && !MediaLibrary.hasAccess(c.app)) {
            return BackupStatus(
                phase = BackupStatus.Phase.Blocked,
                blocked = NO_ACCESS,
                noAccess = true,
                lastBackup = last,
                contacts = contacts,
                calendar = calendar,
            )
        }
        if (s.videos && !MediaLibrary.videosAllowed(c.app)) {
            return BackupStatus(
                phase = BackupStatus.Phase.Blocked,
                blocked = c.app.getString(R.string.backup_videos_no_access),
                lastBackup = last,
                contacts = contacts,
                calendar = calendar,
            )
        }
        val stopped = stoppedWords()
        if (stopped != null) {
            return BackupStatus(
                phase = BackupStatus.Phase.Blocked,
                blocked = stopped,
                lastBackup = last,
                contacts = contacts,
                calendar = calendar,
            )
        }
        if (s.albums != null && s.albums.isEmpty()) {
            return BackupStatus(
                phase = BackupStatus.Phase.Blocked,
                blocked = ALBUM_GONE,
                lastBackup = last,
                contacts = contacts,
                calendar = calendar,
            )
        }
        if (PhotoBackup.folder == null && PhotoBackup.failure != null) {
            return BackupStatus(
                phase = BackupStatus.Phase.Blocked,
                blocked = PhotoBackup.failure ?: NOT_STARTED,
                lastBackup = last,
                contacts = contacts,
                calendar = calendar,
            )
        }
        if (BackupNotification.paused(c.app)) {
            return BackupStatus(
                phase = BackupStatus.Phase.Paused,
                done = counts.uploaded,
                total = counts.uploaded + counts.queued + counts.failed,
                failed = counts.failed,
                lastBackup = last,
                waiting = counts.queued,
                contacts = contacts,
                calendar = calendar,
            )
        }
        val net = runCatching { Networks.of(c.app) }.getOrNull()
        if (net != null && !net.online.value) {
            return BackupStatus(
                phase = BackupStatus.Phase.Idle,
                done = counts.uploaded,
                total = counts.uploaded + counts.queued + counts.failed,
                failed = counts.failed,
                lastBackup = last,
                waiting = counts.queued,
                contacts = contacts,
                calendar = calendar,
            )
        }
        if (s.wifiOnly && net?.onMobileData?.value == true && counts.queued > 0) {
            return BackupStatus(
                phase = BackupStatus.Phase.WaitingForWifi,
                done = counts.uploaded,
                total = counts.uploaded + counts.queued + counts.failed,
                failed = counts.failed,
                lastBackup = last,
                waiting = counts.queued,
                contacts = contacts,
                calendar = calendar,
            )
        }
        val onDevice = if (picked > 0) picked else withContext(Dispatchers.IO) { MediaLibrary.count(c.app, s.videos) }
        val pending = counts.queued
        val unread = PhotoBackup.unreadableCount
        val known = (counts.total - counts.localMissing).coerceAtLeast(0)
        val unknown = (onDevice - known - unread).coerceAtLeast(0)
        val running = PhotoBackup.running
        val failed = counts.failed + unread
        val total = maxOf(counts.uploaded + pending + failed, (onDevice - counts.removed).coerceAtLeast(0))
        val trouble = PhotoBackup.failure
        if (!running && pending == 0 && trouble != null) {
            return BackupStatus(
                phase = BackupStatus.Phase.Blocked, blocked = trouble, done = counts.uploaded, total = total,
                failed = failed, lastBackup = last, waiting = unknown, contacts = contacts, calendar = calendar,
            )
        }
        val phase = when {
            pending > 0 -> BackupStatus.Phase.Uploading
            running || counts.lastBackupMs == null -> BackupStatus.Phase.Scanning
            else -> BackupStatus.Phase.Idle
        }
        return BackupStatus(
            phase = phase, done = counts.uploaded, total = total, failed = failed, lastBackup = last,
            waiting = pending + unknown, contacts = contacts, calendar = calendar,
        )
    }

    /** Core's own words for why the backup stopped, or null when it did not. */
    private suspend fun stoppedWords(): String? {
        val reason = PhotoBackup.stoppedReason ?: return null
        return try {
            c.core { backupStopWords(reason, BackupFolder.deviceName(c.app), CAMERA_ROLL) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            reason
        }
    }

    private fun requireAccount() {
        if (c.userId == null) throw DriveError(DriveError.Kind.SignedOut, NOT_SIGNED_IN)
    }

    private fun loadSettings(): BackupSettings {
        val albumsRaw = prefs.getString(KEY_ALBUMS, null)
        val albums = if (albumsRaw == null) null else runCatching {
            val arr = JSONArray(albumsRaw)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) out += arr.getString(i)
            out
        }.getOrNull()
        return BackupSettings(
            photos = prefs.getBoolean(KEY_ENABLED, false),
            contacts = prefs.getBoolean(KEY_CONTACTS, false),
            calendar = prefs.getBoolean(KEY_CALENDAR, false),
            videos = prefs.getBoolean(KEY_VIDEOS, true),
            wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, true),
            albums = albums,
            whileLocked = prefs.getBoolean(KEY_WHILE_LOCKED, false),
        )
    }

    private companion object {
        const val PREFS = "drive_backup"
        const val KEY_ENABLED = "photos_enabled"
        const val KEY_VIDEOS = "videos"
        const val KEY_WIFI_ONLY = "wifi_only"
        const val KEY_CONTACTS = "contacts_enabled"
        const val KEY_CALENDAR = "calendar_enabled"
        const val KEY_ALBUMS = "albums"
        const val KEY_WHILE_LOCKED = "while_locked"
        const val CAMERA_ROLL = "Camera Roll"
        const val LIMITED_SENTINEL = "selected"
        const val WAITING_FOR_WIFI = "Waiting for Wi-Fi."
        const val NO_ACCESS = "Beebeeb is not allowed to read your photos."
        const val ALBUM_GONE = "Beebeeb can't find the album you chose. Choose again what to back up."
        const val NOT_STARTED = "Backup could not start."
        const val NOT_SIGNED_IN = "Sign in to use backup."
    }
}
