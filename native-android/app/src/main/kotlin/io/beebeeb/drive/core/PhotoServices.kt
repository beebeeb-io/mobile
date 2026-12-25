package io.beebeeb.drive.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Photos and the backups of the camera roll, in one timeline. */
interface PhotosService {
    val changes: Flow<Unit>

    val rebuildState: StateFlow<RebuildState>

    /** Set while the library is still being listed, or could not be listed whole. */
    val listingNotice: StateFlow<PhotoListingNotice?>

    suspend fun sections(source: PhotoSource): List<PhotoSection>

    suspend fun photos(section: PhotoSection, from: PhotoSource, after: String?): Page<FileItem>

    /** The Drive folders that show in Photos. */
    suspend fun sources(): List<FileID>

    suspend fun setSources(folders: List<FileID>)

    /** The camera roll backups that show in Photos, for the whole account. */
    suspend fun cameraRoll(): CameraRoll

    suspend fun setCameraRoll(cameraRoll: CameraRoll)

    suspend fun previewSettings(): PreviewSettings

    suspend fun apply(settings: PreviewSettings)

    suspend fun rebuild()

    /** Stops a running apply or rebuild; what is made stays. */
    fun stopRebuild()

    suspend fun clear()

    /** null = with the saved settings. */
    suspend fun compare(id: FileID, settings: PreviewSettings?): Pair<ByteArray, ByteArray>

    suspend fun usage(of: PreviewSettings): PreviewUsage

    /** Room for previews on this phone; lowering it trims at once. */
    suspend fun setCacheLimit(bytes: Long)

    suspend fun totals(source: PhotoSource): PhotoTotals

    /** As [sections], for [PhotoSource.All]. */
    suspend fun sections(): List<PhotoSection> = sections(PhotoSource.All)

    /** As [photos], for [PhotoSource.All]. */
    suspend fun photos(section: PhotoSection, after: String?): Page<FileItem> =
        photos(section, PhotoSource.All, after)

    /** As [compare], with the saved settings. */
    suspend fun compare(id: FileID): Pair<ByteArray, ByteArray> = compare(id, null)
}

/** Camera roll backup, contacts, calendar and mail, and how they are doing together. */
interface BackupService {
    val status: StateFlow<BackupStatus>

    val settings: StateFlow<BackupSettings>

    suspend fun update(settings: BackupSettings)

    suspend fun albums(): List<BackupAlbum>

    /** [force] allows mobile data for this run, nothing else. */
    suspend fun runNow(force: Boolean)

    /** Replaces a contacts or calendar backup that was refused (`Category.fix` `.Anyway`), with the network it is allowed. */
    suspend fun replaceRefused(category: BackupStatus.Kind)

    /** After core stopped the backup: find or make the folder again and start again. */
    suspend fun backUpAgain()

    /** Pause or resume photo backup, and hold or release what is already queued. */
    suspend fun setPaused(paused: Boolean)

    suspend fun insights(): BackupInsights

    suspend fun retryFailed()

    suspend fun exportLog(): java.io.File

    suspend fun requestGuide(app: String)

    /** The devices with a folder under Backups. */
    suspend fun devices(): List<BackupDevice>

    /** null = this account never had Mail Backup. */
    suspend fun mailBackup(): MailBackup?

    suspend fun turnOffMailBackup(moveToTrash: Boolean)

    /** One item of `insights().failures`. */
    suspend fun retry(failureID: String)

    /** `.Done` only when the library was looked through, nothing waits and nothing that is on failed. */
    val summary: BackupSummary get() {
        val s = status.value
        val st = settings.value
        val others = othersOf(s, st)
        when (s.phase) {
            BackupStatus.Phase.Blocked -> return if (s.noAccess) BackupSummary.NoAccess else BackupSummary.Blocked
            BackupStatus.Phase.Paused -> return BackupSummary.Paused
            BackupStatus.Phase.WaitingForWifi -> return BackupSummary.WaitingForWifi
            BackupStatus.Phase.Scanning -> return BackupSummary.Scanning
            BackupStatus.Phase.Uploading -> return BackupSummary.Uploading(maxOf(s.total - s.done, 0))
            BackupStatus.Phase.Idle -> if (s.failed > 0) return BackupSummary.Failed
            BackupStatus.Phase.Off -> Unit
        }
        if (others.any { it.failing }) return BackupSummary.Failed
        if (others.any { it.waitingForWifi }) return BackupSummary.WaitingForWifi
        if (others.any { it.running }) return BackupSummary.Uploading(0)
        if (s.phase == BackupStatus.Phase.Off) return BackupSummary.Off
        return if (restIsBackedUp) BackupSummary.Done else BackupSummary.Waiting
    }

    /** Everything but the photos in `status.failed` is backed up. */
    val restIsBackedUp: Boolean get() {
        val s = status.value
        val st = settings.value
        return s.phase == BackupStatus.Phase.Idle && s.waiting == 0 && !s.waitingForApp &&
            othersOf(s, st).none { it.failing || it.waiting || it.running }
    }

    private fun othersOf(s: BackupStatus, st: BackupSettings): List<BackupStatus.Category> =
        listOfNotNull(s.contacts.takeIf { st.contacts }, s.calendar.takeIf { st.calendar })
}
