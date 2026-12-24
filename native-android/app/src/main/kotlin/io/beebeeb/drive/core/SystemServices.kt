package io.beebeeb.drive.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** The settings of the account and of this phone. */
interface SettingsService {
    val theme: StateFlow<AppTheme>

    suspend fun setTheme(theme: AppTheme)

    val viewMode: StateFlow<ViewMode>

    suspend fun setViewMode(mode: ViewMode)

    /** false = this phone has no screen lock and no app lock to offer. */
    val canLock: StateFlow<Boolean>

    /**
     * The two lock settings ask nothing: the App lock page asks the screen lock or the password before it turns the
     * lock off or lengthens the delay.
     */
    val lockOn: StateFlow<Boolean>

    suspend fun setLockOn(on: Boolean)

    /** Seconds away before the app locks. */
    val lockDelay: StateFlow<Int>

    suspend fun setLockDelay(seconds: Int)

    val notifications: StateFlow<NotificationSettings>

    val thumbnailJob: StateFlow<ThumbnailJob>

    val photoLoading: StateFlow<PhotoLoading>

    suspend fun setPhotoLoading(loading: PhotoLoading)

    val firstRun: StateFlow<FirstRunState>

    suspend fun setFirstRun(state: FirstRunState)

    suspend fun startThumbnailJob()

    suspend fun pauseThumbnailJob()

    suspend fun locations(): List<StorageLocation>

    suspend fun cacheUse(): List<CacheUse>

    suspend fun clear(kind: CacheKind)

    suspend fun speedTest(): Flow<SpeedResult>

    suspend fun usage(): List<UsageSlice>

    /** Columns of the photo grid: 3, 4, 5 or 7. */
    val photoColumns: StateFlow<Int>

    suspend fun setPhotoColumns(columns: Int)

    /** Up to 10, newest first, on this phone only. */
    val recentSearches: StateFlow<List<String>>

    suspend fun setRecentSearches(searches: List<String>)

    /** null = this folder was never set. */
    fun folderView(folder: FileID?): FolderView?

    fun setFolderView(folder: FileID?, view: FolderView)

    suspend fun downloadLimit(): DownloadLimit

    suspend fun setDownloadLimit(bytes: Long)

    suspend fun lastSpeedTest(): SpeedSummary?

    /** As [speedTest], with the upload also on mobile data. */
    suspend fun speedTest(includeUpload: Boolean): Flow<SpeedResult>

    /** Sets [notifications] and throws when the server did not take it, so the switch can go back. */
    suspend fun saveNotifications(new: NotificationSettings)
}

/** What the phone and Android itself do for the app. */
interface SystemService {
    /** Beebeeb inside Files. */
    val filesLocation: StateFlow<Boolean>

    val routes: Flow<Route>

    val announcement: StateFlow<Announcement?>

    val online: StateFlow<Boolean>

    suspend fun setFilesLocation(on: Boolean)

    suspend fun permission(permission: Permission): PermissionState

    suspend fun ask(permission: Permission): PermissionState

    fun openSettings()

    /** The system's picker for which photos a `.Limited` app may read. */
    suspend fun pickMorePhotos()

    /** true once after the Files app asked for an unlock: the person can go back to Files. */
    fun takeFilesUnlockRequest(): Boolean

    /** That request waits to be taken. */
    val filesAsked: StateFlow<Boolean>

    /** Copies, and clears the clipboard by itself. */
    fun copySecret(text: String)

    /** Free room on this phone, null = not known. */
    val freeSpace: StateFlow<Long?>

    val onMobileData: StateFlow<Boolean>

    /** The build of the encryption core, for About. */
    val coreVersion: StateFlow<String?>

    suspend fun filesStatus(): FilesAppStatus

    /** Beebeeb was added to Files and is switched off there. */
    val filesLocationOff: StateFlow<Boolean>
}
