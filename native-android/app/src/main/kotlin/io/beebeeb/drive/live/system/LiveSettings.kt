package io.beebeeb.drive.live.system

import android.app.KeyguardManager
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import io.beebeeb.account.AccountState
import io.beebeeb.drive.core.AppTheme
import io.beebeeb.drive.core.CacheKind
import io.beebeeb.drive.core.CacheUse
import io.beebeeb.drive.core.DownloadLimit
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FirstRunState
import io.beebeeb.drive.core.FolderView
import io.beebeeb.drive.core.NotificationSettings
import io.beebeeb.drive.core.PhotoLoading
import io.beebeeb.drive.core.SettingsService
import io.beebeeb.drive.core.SpeedResult
import io.beebeeb.drive.core.SpeedSummary
import io.beebeeb.drive.core.StorageLocation
import io.beebeeb.drive.core.ThumbnailJob
import io.beebeeb.drive.core.UsageSlice
import io.beebeeb.drive.core.ViewMode
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.toDriveError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class LiveSettings internal constructor(
    private val c: LiveContext,
    private val scope: CoroutineScope,
    private val store: DataStore<Preferences>,
) : SettingsService {
    constructor(c: LiveContext) : this(c, CoroutineScope(SupervisorJob() + Dispatchers.IO), SettingsStore.of(c.app))

    private val network = Networks.of(c.app)
    private val storage = PhoneStorage(c)
    private val stored: StateFlow<Preferences> = store.data
        .catch { error -> if (error is IOException) emit(emptyPreferences()) else throw error }
        .stateIn(scope, SharingStarted.Eagerly, emptyPreferences())

    private val keyguard = c.app.getSystemService(KeyguardManager::class.java)
    private val _canLock = MutableStateFlow(keyguard?.isDeviceSecure == true)
    override val canLock: StateFlow<Boolean> = _canLock.asStateFlow()

    override val theme: StateFlow<AppTheme> =
        stored.map { SettingsCodec.themeOf(it[Keys.theme]) }.stateIn(scope, SharingStarted.Eagerly, AppTheme.System)
    override val viewMode: StateFlow<ViewMode> =
        stored.map { if (it[Keys.viewMode] == "grid") ViewMode.Grid else ViewMode.List }
            .stateIn(scope, SharingStarted.Eagerly, ViewMode.List)
    // The lock itself is the kit's; this only shows what it says.
    override val lockOn: StateFlow<Boolean> =
        c.account.lock.settings.map { it.on }.stateIn(scope, SharingStarted.Eagerly, c.account.lock.settings.value.on)
    override val lockDelay: StateFlow<Int> =
        c.account.lock.settings.map { it.after.delay.inWholeSeconds.toInt() }
            .stateIn(scope, SharingStarted.Eagerly, c.account.lock.settings.value.after.delay.inWholeSeconds.toInt())
    override val photoLoading: StateFlow<PhotoLoading> =
        stored.map { SettingsCodec.photoLoadingOf(it[Keys.photoLoading]) }.stateIn(scope, SharingStarted.Eagerly, PhotoLoading.Balanced)
    override val photoColumns: StateFlow<Int> =
        stored.map { it[Keys.photoColumns] ?: 3 }.stateIn(scope, SharingStarted.Eagerly, 3)
    override val recentSearches: StateFlow<List<String>> =
        stored.map { SettingsCodec.parseSearches(it[Keys.recentSearches]) }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    override val thumbnailJob: StateFlow<ThumbnailJob> = ThumbnailJobs.state

    private val api = NotificationApi(c)
    private val saving = AtomicInteger(0)
    private val serverPrefs = MutableStateFlow(ServerPrefs())
    override val notifications: StateFlow<NotificationSettings> =
        combine(stored, serverPrefs) { prefs, server ->
            NotificationSettings(
                fileUpdated = server.fileUpdated,
                shareReceived = server.shareReceived,
                storageWarning = server.storageWarning,
                newDeviceLogin = server.newDeviceLogin,
                backupComplete = server.backupComplete,
                push = prefs[Keys.notificationsOff] != true,
                dailySummary = prefs[Keys.noticeDailySummary] != false,
                weeklyCheckIn = prefs[Keys.noticeWeeklyCheckIn] != false,
                needsAttention = prefs[Keys.noticeNeedsAttention] != false,
            )
        }.stateIn(scope, SharingStarted.Eagerly, NotificationSettings(false, true, true, true, false))

    private val folderViews = MutableStateFlow<Map<String, FolderView>>(emptyMap())

    override val firstRun: StateFlow<FirstRunState> =
        combine(stored, c.account.state) { prefs, state ->
            val uid = (state as? AccountState.SignedIn)?.profile?.userId
            if (uid == null) FirstRunState(done = true) else SettingsCodec.parseFirstRun(prefs[Keys.firstRun(uid)])
        }.stateIn(scope, SharingStarted.Eagerly, FirstRunState(done = true))

    init {
        scope.launch {
            stored.collect { prefs -> folderViews.value = SettingsCodec.parseFolderViews(prefs[Keys.folderViews]) }
        }
        c.onOpen {
            _canLock.value = keyguard?.isDeviceSecure == true
            loadPreferences()
        }
        c.onSignOut("search history", needsServer = false) {
            forgetAccount()
            true
        }
        c.onRevoked { forgetAccount() }
    }

    /** What was searched and how folders were shown says something about the account: it does not stay for the next one. */
    private suspend fun forgetAccount() {
        serverPrefs.value = ServerPrefs()
        write {
            it.remove(Keys.recentSearches)
            it.remove(Keys.folderViews)
        }
    }

    // Choices

    override suspend fun setTheme(theme: AppTheme) {
        write {
            it[Keys.theme] = when (theme) {
                AppTheme.Light -> "light"
                AppTheme.Dark -> "dark"
                AppTheme.System -> "system"
            }
        }
    }

    override suspend fun setViewMode(mode: ViewMode) {
        write { it[Keys.viewMode] = if (mode == ViewMode.Grid) "grid" else "list" }
    }

    override suspend fun setLockOn(on: Boolean) { write { it[Keys.lockOn] = on } }

    override suspend fun setLockDelay(seconds: Int) { write { it[Keys.lockDelay] = seconds } }

    override suspend fun setPhotoLoading(loading: PhotoLoading) {
        write {
            it[Keys.photoLoading] = when (loading) {
                PhotoLoading.DataSaver -> "light"
                PhotoLoading.Balanced -> "balanced"
                PhotoLoading.Smooth -> "smooth"
            }
        }
    }

    override suspend fun setPhotoColumns(columns: Int) { write { it[Keys.photoColumns] = columns } }

    override suspend fun setRecentSearches(searches: List<String>) {
        val kept = searches.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(10)
        write { it[Keys.recentSearches] = JSONArray(kept).toString() }
    }

    override suspend fun setFirstRun(state: FirstRunState) {
        val uid = (c.account.state.value as? AccountState.SignedIn)?.profile?.userId ?: c.userId ?: return
        val json = JSONObject()
            .put("done", state.done)
            .put("cardDismissed", state.cardDismissed)
            .put("remaining", JSONArray(state.remaining.map { SettingsCodec.setupKey(it) }))
        write { it[Keys.firstRun(uid)] = json.toString() }
    }

    // Thumbnail job

    override suspend fun startThumbnailJob() { ThumbnailJobs.start() }
    override suspend fun pauseThumbnailJob() { ThumbnailJobs.pause() }

    // Notifications

    override suspend fun saveNotifications(new: NotificationSettings) {
        val old = notifications.value
        val before = serverPrefs.value
        saving.incrementAndGet()
        try {
            write { prefs ->
                prefs[Keys.notificationsOff] = !new.push
                prefs[Keys.noticeDailySummary] = new.dailySummary
                prefs[Keys.noticeWeeklyCheckIn] = new.weeklyCheckIn
                prefs[Keys.noticeNeedsAttention] = new.needsAttention
            }
            val fields = JSONObject()
            if (old.fileUpdated != new.fileUpdated) fields.put("file_updated", new.fileUpdated)
            if (old.shareReceived != new.shareReceived) fields.put("share_received", new.shareReceived)
            if (old.storageWarning != new.storageWarning) fields.put("storage_warning", new.storageWarning)
            if (old.newDeviceLogin != new.newDeviceLogin) fields.put("new_device_login", new.newDeviceLogin)
            if (old.backupComplete != new.backupComplete) fields.put("backup_complete", new.backupComplete)
            if (fields.length() > 0) serverPrefs.value = api.save(fields)
            if (old.push && !new.push) unregisterStoredDevices(c, store)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            serverPrefs.value = before
            write { prefs ->
                prefs[Keys.notificationsOff] = !old.push
                prefs[Keys.noticeDailySummary] = old.dailySummary
                prefs[Keys.noticeWeeklyCheckIn] = old.weeklyCheckIn
                prefs[Keys.noticeNeedsAttention] = old.needsAttention
            }
            throw e.toDriveError()
        } finally {
            saving.decrementAndGet()
        }
    }

    private suspend fun loadPreferences() {
        if (saving.get() > 0) return
        try {
            serverPrefs.value = api.load()
        } catch (e: CancellationException) {
            throw e
        } catch (_: DriveError) {
            // Offline or refused at open: the screen shows the last preferences it had.
        }
    }

    // Storage

    override suspend fun cacheUse(): List<CacheUse> = storage.cacheUse()
    override suspend fun clear(kind: CacheKind) = storage.clear(kind)
    override suspend fun usage(): List<UsageSlice> = storage.usage()
    override suspend fun locations(): List<StorageLocation> = storage.locations()

    override suspend fun downloadLimit(): DownloadLimit {
        val prefs = currentPreferences()
        val limit = SettingsCodec.downloadLimitOf(prefs)
        val free = FreeSpace.on(c.app.filesDir) ?: 0L
        val top = maxOf(limit, free / 2, 5L shl 30)
        return DownloadLimit(limit = limit, range = (150L shl 20)..top, used = storage.downloadedBytes())
    }

    override suspend fun setDownloadLimit(bytes: Long) {
        val limit = bytes.coerceAtLeast(150L shl 20)
        write { it[Keys.downloadLimit] = limit }
        if (storage.downloadedBytes() > limit) storage.clear(CacheKind.Temporary)
    }

    // Speed test

    override suspend fun lastSpeedTest(): SpeedSummary? = SettingsCodec.parseSpeedSummary(currentPreferences()[Keys.speedSummary])

    override suspend fun speedTest(): Flow<SpeedResult> = speedTest(includeUpload = !network.onMobileData.value)

    override suspend fun speedTest(includeUpload: Boolean): Flow<SpeedResult> {
        if (c.userId == null) throw DriveError(DriveError.Kind.Locked, "Unlock Beebeeb first.", "locked")
        return SpeedTest(c, network, ::saveSpeedSummary).run(includeUpload)
    }

    private suspend fun saveSpeedSummary(summary: SpeedSummary) {
        val json = JSONObject()
            .put("date", summary.date.toEpochMilli())
            .put("onWifi", summary.onWifi)
            .put("latency", summary.latency)
            .put("latencyMin", summary.latencyMin)
            .put("latencyMax", summary.latencyMax)
            .put("jitter", summary.jitter)
            .put("download", summary.download)
            .put("upload", summary.upload ?: JSONObject.NULL)
            .put("encryption", summary.encryption ?: JSONObject.NULL)
        write { it[Keys.speedSummary] = json.toString() }
    }

    // Folder views

    override fun folderView(folder: FileID?): FolderView? = folderViews.value[folder ?: ""]

    override fun setFolderView(folder: FileID?, view: FolderView) {
        val key = folder ?: ""
        folderViews.update { it + (key to view) }
        scope.launch {
            val all = SettingsCodec.parseFolderViews(currentPreferences()[Keys.folderViews]) + (key to view)
            val json = JSONObject()
            for ((id, v) in all) {
                json.put(
                    id,
                    JSONObject()
                        .put("mode", if (v.mode == ViewMode.Grid) "grid" else "list")
                        .put("sort", SettingsCodec.sortKey(v.sort))
                        .put("reversed", v.reversed)
                        .put("foldersFirst", v.foldersFirst),
                )
            }
            write { it[Keys.folderViews] = json.toString() }
        }
    }

    // Reading and writing the file

    private suspend fun currentPreferences(): Preferences = try {
        store.data.first()
    } catch (_: IOException) {
        emptyPreferences()
    }

    private suspend fun write(change: (MutablePreferences) -> Unit) {
        try {
            store.edit { change(it) }
        } catch (_: IOException) {
            // A phone without room keeps the old choice; that is no reason to stop.
        }
    }

}
