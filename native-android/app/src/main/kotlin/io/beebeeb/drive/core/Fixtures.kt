package io.beebeeb.drive.core

import android.net.Uri
import java.io.File
import java.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

private const val gb: Long = 1_000_000_000L
private const val appURL: String = "https://app.beebeeb.io"

private fun at(text: String): Instant = Instant.parse(text)

/**
 * The content of the frames, for previews and stand-ins: one account, the same on every screen.
 * @Preview only. Nothing here talks to the network, the core or the disk.
 */
object Fixtures {
    // Files and folders, in the order the lists show them.

    val backupsFolder: FileItem = FileItem(id = "backups", name = "Backups", isFolder = true, kind = FileKind.Folder, isBackupsRoot = true)
    val folder: FileItem = FileItem(id = "documents", name = "Documents", isFolder = true, modified = at("2026-11-07T16:42:00Z"), kind = FileKind.Folder, itemCount = 48)

    private val invoices = FileItem(id = "invoices", name = "Invoices 2026", isFolder = true, modified = at("2026-10-28T12:00:00Z"), kind = FileKind.Folder, itemCount = 11)
    private val lisbonFolder = FileItem(id = "lisbon", name = "Lisbon trip", isFolder = true, modified = at("2026-10-12T18:00:00Z"), kind = FileKind.Folder, itemCount = 212)
    private val shoot = FileItem(id = "shoot", name = "Shoot selects", isFolder = true, modified = at("2026-10-03T12:00:00Z"), kind = FileKind.Folder, itemCount = 64)
    private val budget = FileItem(id = "budget", name = "Budget 2026.xlsx", size = 84_000, modified = at("2026-11-08T09:12:00Z"), kind = FileKind.Excel)
    private val contract = FileItem(id = "contract", name = "Contract draft.pdf", size = 1_200_000, modified = at("2026-11-07T15:00:00Z"), kind = FileKind.Pdf)
    private val harbour = FileItem(id = "harbour", name = "Harbour.heic", size = 3_100_000, modified = at("2026-11-01T10:00:00Z"), kind = FileKind.Image)

    /** My files: the Backups root first, then the rest of the root. Trash is drawn from [trashSummary]. */
    val files: List<FileItem> = listOf(backupsFolder, folder, invoices, lisbonFolder, shoot, budget, contract, harbour)

    private val day1 = FileItem(id = "day1", name = "Day 1", isFolder = true, parent = "lisbon", modified = at("2026-10-09T12:00:00Z"), kind = FileKind.Folder, itemCount = 48)
    private val day2 = FileItem(id = "day2", name = "Day 2", isFolder = true, parent = "lisbon", modified = at("2026-10-10T12:00:00Z"), kind = FileKind.Folder, itemCount = 61)
    private val tickets = FileItem(id = "tickets", name = "Tickets.pdf", parent = "lisbon", size = 220_000, modified = at("2026-10-08T12:00:00Z"), kind = FileKind.Pdf)
    private val alfama = FileItem(id = "alfama", name = "Alfama.heic", parent = "lisbon", size = 3_400_000, modified = at("2026-10-09T14:00:00Z"), kind = FileKind.Image)
    private val belem = FileItem(id = "belem", name = "Belem.heic", parent = "lisbon", size = 4_100_000, modified = at("2026-10-09T16:00:00Z"), kind = FileKind.Image)
    val video: FileItem = FileItem(id = "tram", name = "Tram 28.mov", parent = "lisbon", size = 82_000_000, modified = at("2026-10-10T11:00:00Z"), kind = FileKind.Video, duration = 24.0)
    private val sunset = FileItem(id = "sunset", name = "Sunset.heic", parent = "lisbon", size = 3_800_000, modified = at("2026-10-10T18:00:00Z"), kind = FileKind.Image)
    private val miradouro = FileItem(id = "miradouro", name = "Miradouro.heic", parent = "lisbon", size = 3_600_000, modified = at("2026-11-08T09:10:00Z"), kind = FileKind.Image, waitingUpload = true, uploadID = "miradouro")

    /** Lisbon trip when nothing is uploading: the list the folder screen is drawn with. */
    val lisbon: List<FileItem> = listOf(day1, day2, tickets, alfama, belem, video, sunset)

    /** Lisbon trip while Miradouro.heic is still uploading: Miradouro last, Sunset not there yet. */
    val lisbonUploading: List<FileItem> = listOf(day1, day2, tickets, alfama, belem, video, miradouro)

    val trashed: FileItem = FileItem(id = "quote", name = "Quote 2025.pdf", size = 1_200_000, modified = at("2026-11-01T10:00:00Z"), kind = FileKind.Pdf, trashed = at("2026-11-01T10:00:00Z"))
    val mailFolder: FileItem = FileItem(id = "mail", name = "beebeeb Mail Backup", isFolder = true, kind = FileKind.Folder, managedBy = "mail_backup")
    val trashSummary: TrashSummary = TrashSummary(count = 12, bytes = 240_000_000)
    val trashProgress: TrashProgress = TrashProgress(done = 5, total = 12)
    val firstLoad: FirstLoad = FirstLoad(done = 18_240, total = 40_112, secondsLeft = 60, thumbnailsWaitingForWifi = true)

    val syncProblems: List<SyncProblem> = listOf(
        SyncProblem(id = "1", name = "Budget 2026.xlsx", reason = "Name is already in use", kind = FileKind.Excel),
        SyncProblem(
            id = "2", name = "Contract draft.pdf", reason = "Changed while offline",
            conflict = SyncProblem.Conflict(
                mine = SyncProblem.Side(device = null, date = at("2026-11-08T09:12:00Z"), size = 1_200_000),
                theirs = SyncProblem.Side(device = "Anna's tablet", date = at("2026-11-08T08:50:00Z"), size = 1_300_000),
            ),
            kind = FileKind.Pdf,
        ),
        SyncProblem(id = "3", name = "Tram 28.mov", reason = "Couldn't reach Beebeeb", kind = FileKind.Video),
    )

    val mediaInfo: MediaInfo = MediaInfo(
        taken = at("2026-11-08T14:20:00Z"), from = "Anna's phone", camera = "Sony A7R V", lens = "35 mm",
        width = 9504, height = 6336, preview = "4K HEIC", previewBytes = 1_000_000,
    )

    val proof: ProofInfo = ProofInfo(cipher = "AES-256-GCM", chunks = 1, place = "Europe")

    // Uploads in progress: Miradouro in Lisbon trip and the two photos of Today still going up.

    val uploads: List<UploadItem> = listOf(
        UploadItem(id = "today-1", name = "IMG_4101.heic", folder = null, progress = 0.35, state = UploadState.Sending, size = 3_100_000),
        UploadItem(id = "today-2", name = "IMG_4102.heic", folder = null, progress = 0.12, state = UploadState.Sending, size = 2_800_000),
        UploadItem(id = "miradouro", name = "Miradouro.heic", folder = "lisbon", progress = 0.58, state = UploadState.Sending, size = 3_600_000),
    )

    // The Photos timeline: Today, Sunday and 12 October in Lisbon.

    private val todayDay: Instant = at("2026-11-08T00:00:00Z")
    private val sundayDay: Instant = at("2026-11-01T00:00:00Z")
    private val lisbonDay: Instant = at("2026-10-12T00:00:00Z")

    private fun photoShot(id: String, name: String, day: Instant, index: Int, uploading: Boolean = false, size: Long = 2_400_000 + index * 150_000L): FileItem =
        FileItem(
            id = id, name = name, size = size, modified = day.plusSeconds((10 - index) * 600L), kind = FileKind.Image,
            waitingUpload = uploading, uploadID = if (uploading) id else null,
        )

    private fun videoShot(id: String, name: String, day: Instant, index: Int): FileItem =
        FileItem(id = id, name = name, size = 48_000_000, modified = day.plusSeconds((10 - index) * 600L), kind = FileKind.Video, duration = 24.0)

    private val todayPhotos: List<FileItem> = listOf(
        photoShot("today-1", "IMG_4101.heic", todayDay, 1, uploading = true, size = 3_100_000),
        photoShot("today-2", "IMG_4102.heic", todayDay, 2, uploading = true, size = 2_800_000),
        videoShot("today-3", "VID_4103.mov", todayDay, 3),
        photoShot("today-4", "IMG_4104.heic", todayDay, 4),
        photoShot("today-5", "IMG_4105.heic", todayDay, 5),
        photoShot("today-6", "IMG_4106.heic", todayDay, 6),
        photoShot("today-7", "IMG_4107.heic", todayDay, 7),
        photoShot("today-8", "IMG_4108.heic", todayDay, 8),
    )

    private val sundayPhotos: List<FileItem> = listOf(
        photoShot("sunday-1", "IMG_3901.heic", sundayDay, 1),
        photoShot("sunday-2", "IMG_3902.heic", sundayDay, 2),
        photoShot("sunday-3", "IMG_3903.heic", sundayDay, 3),
        photoShot("sunday-4", "IMG_3904.heic", sundayDay, 4),
        photoShot("sunday-5", "IMG_3905.heic", sundayDay, 5),
        photoShot("sunday-6", "IMG_3906.heic", sundayDay, 6),
        photoShot("sunday-7", "IMG_3907.heic", sundayDay, 7),
        videoShot("sunday-8", "VID_3908.mov", sundayDay, 8),
    )

    private val lisbonPhotos: List<FileItem> = listOf(
        photoShot("lisbon-1", "IMG_3601.heic", lisbonDay, 1),
        photoShot("lisbon-2", "IMG_3602.heic", lisbonDay, 2),
        photoShot("lisbon-3", "IMG_3603.heic", lisbonDay, 3),
        photoShot("lisbon-4", "IMG_3604.heic", lisbonDay, 4),
        photoShot("lisbon-5", "IMG_3605.heic", lisbonDay, 5),
        photoShot("lisbon-6", "IMG_3606.heic", lisbonDay, 6),
        photoShot("lisbon-7", "IMG_3607.heic", lisbonDay, 7),
        photoShot("lisbon-8", "IMG_3608.heic", lisbonDay, 8),
    )

    val photoSections: List<PhotoSection> = listOf(
        PhotoSection(day = todayDay, count = todayPhotos.size),
        PhotoSection(day = sundayDay, count = sundayPhotos.size),
        PhotoSection(day = lisbonDay, count = lisbonPhotos.size),
    )

    fun photoDay(day: Instant): List<FileItem> = when (day) {
        todayDay -> todayPhotos
        sundayDay -> sundayPhotos
        lisbonDay -> lisbonPhotos
        else -> emptyList()
    }

    val photoTotals: PhotoTotals = PhotoTotals(photos = 24_742, videos = 842, bytes = 216 * gb)

    val cameraRoll: CameraRoll = CameraRoll(
        enabled = true,
        devices = listOf(
            CameraRoll.Device(id = "phone", name = "Anna's phone", count = 12_418, thisDevice = true),
            CameraRoll.Device(id = "old", name = "Old phone"),
            CameraRoll.Device(id = "tablet", name = "Anna's tablet", count = 4_120),
        ),
        selected = null,
    )

    // Backup.

    val backupStatus: BackupStatus = BackupStatus(
        phase = BackupStatus.Phase.Uploading, done = 0, total = 12, current = "IMG_4102.heic",
        lastBackup = at("2026-11-08T08:40:00Z"),
    )
    val backupSettings: BackupSettings = BackupSettings(photos = true, contacts = false, calendar = false, videos = true, wifiOnly = true)
    val backupInsights: BackupInsights = BackupInsights(
        onDevice = 24_742, backedUp = 24_730, waiting = 12, localMissing = 0, bytes = 216 * gb,
        lastScan = at("2026-11-08T09:12:00Z"), lastVerified = at("2026-11-01T09:00:00Z"),
    )
    val backupDevices: List<BackupDevice> = listOf(
        BackupDevice(id = "phone", name = "Anna's phone", kind = BackupDevice.Kind.Phone, thisDevice = true, signedIn = true, photos = 12_418),
        BackupDevice(id = "tablet", name = "Anna's tablet", kind = BackupDevice.Kind.Tablet, signedIn = true, photos = 4_120, bytes = 38 * gb, lastBackup = at("2026-10-19T08:00:00Z")),
        BackupDevice(id = "mac", name = "Anna's MacBook Pro", kind = BackupDevice.Kind.Computer, signedIn = true, bytes = 9_800_000_000),
        BackupDevice(id = "old", name = "Old phone", kind = BackupDevice.Kind.Phone, signedIn = false),
    )
    val mailBackup: MailBackup = MailBackup(on = true, folder = "mail", bytes = 6_200_000_000, lastBackup = at("2026-11-08T08:40:00Z"))

    // Sharing.

    /** What others shared with Anna: Studio assets, Brand review.pdf, Harbourlight shoot and Rates 2026.xlsx. */
    val received: List<SharedWithMe> = listOf(
        SharedWithMe(
            id = "studio-assets",
            item = FileItem(id = "studio-assets", name = "Studio assets", isFolder = true, kind = FileKind.Folder, itemCount = 34),
            from = "jonas@northwind.studio", date = at("2026-11-06T10:00:00Z"), role = FolderRole.View, fromName = "Jonas Meier",
        ),
        SharedWithMe(
            id = "brand-review",
            item = FileItem(id = "brand-review", name = "Brand review.pdf", size = 2_400_000, kind = FileKind.Pdf),
            from = "priya@northwind.studio", date = at("2026-11-07T14:00:00Z"), fromName = "Priya Shah",
        ),
        SharedWithMe(
            id = "harbourlight-shoot",
            item = FileItem(id = "harbourlight-shoot", name = "Harbourlight shoot", isFolder = true, kind = FileKind.Folder, itemCount = 118),
            from = "mara@northwind.studio", date = at("2026-11-04T09:00:00Z"), role = FolderRole.View, fromName = "Mara Jansen",
        ),
        SharedWithMe(
            id = "rates-2026",
            item = FileItem(id = "rates-2026", name = "Rates 2026.xlsx", size = 62_000, kind = FileKind.Excel),
            from = "tobias@northwind.studio", date = at("2026-11-03T12:00:00Z"), fromName = "Tobias Lang",
        ),
    )

    /** The invite waiting in the Shared tab: "Autumn shoot", from Lotte de Wit. */
    val autumnShoot: Invite = Invite(
        id = "autumn-shoot", name = "Autumn shoot", isFolder = true, email = "lotte@northwind.studio",
        incoming = true, status = Invite.Status.Pending, created = at("2026-11-08T08:30:00Z"), personName = "Lotte de Wit",
    )

    val safetyNumber: SafetyNumber = SafetyNumber(
        groups = listOf("04817", "55260", "19384", "70912", "36645", "82019", "47730", "10586", "93421", "26078", "58193", "61402"),
    )

    // Settings and storage.

    val speed: SpeedSummary = SpeedSummary(
        date = at("2026-11-08T09:12:00Z"), onWifi = true, latency = 24.0, latencyMin = 19.0, latencyMax = 31.0,
        jitter = 4.0, download = 11_750_000.0, upload = 4_400_000.0, encryption = 412_000_000.0,
    )
    val downloadLimit: DownloadLimit = DownloadLimit(limit = 5 * gb, range = gb..(93 * gb), used = 1_800_000_000)
    val filesStatus: FilesAppStatus = FilesAppStatus()
    val cacheSlices: List<CacheUse> = listOf(
        CacheUse(CacheKind.Thumbnails, 1_200_000_000),
        CacheUse(CacheKind.Previews, 2_400_000_000),
        CacheUse(CacheKind.Offline, 800_000_000),
        CacheUse(CacheKind.Temporary, 64_000_000),
    )
    val locations: List<StorageLocation> = listOf(StorageLocation(id = "europe", name = "Europe", selected = true, isDefault = true))
    val usage: List<UsageSlice> = listOf(UsageSlice("Files", 24 * gb), UsageSlice("Photos", 216 * gb))
    val plan: PlanInfo = PlanInfo(name = "Pro", used = 240 * gb, limit = 1000 * gb, mayUpload = true, readOnly = false, needsPlan = false)

    // Account's own settings data, kept for previews.

    val twoStep: TwoStepStatus = TwoStepStatus(
        on = true, added = at("2026-03-14T10:00:00Z"), lastUsed = at("2026-11-07T09:00:00Z"), codesLeft = 6, codesTotal = 8,
    )
    val security: SecurityOverview = SecurityOverview(passwordChanged = at("2026-06-02T10:00:00Z"), twoStepOn = true, sessions = 4)
    val checkup: List<CheckupFactor> = listOf(
        CheckupFactor(key = "email_verified", done = true),
        CheckupFactor(key = "two_factor_enabled", done = true),
        CheckupFactor(key = "all_devices_recognized", done = true),
    )
    val activity: List<AccountEvent> = listOf(
        AccountEvent(id = "1", what = "Signed in", at = at("2026-11-08T09:12:00Z"), country = "DE", device = "Anna's phone"),
    )
    val passwordVerdict: PasswordVerdict = PasswordVerdict(strong = true, text = "Strong.")
    val approval: ApprovalRequest = ApprovalRequest(
        code = "K7QM-4WTD", country = "DE", address = "203.0.113.24", requested = at("2026-11-08T09:12:00Z"),
        device = "Anna's MacBook Pro", app = "Drive", os = "macOS",
    )

    private val allItems: Map<FileID, FileItem> by lazy {
        (files + lisbon + listOf(miradouro, trashed, mailFolder) + todayPhotos + sundayPhotos + lisbonPhotos).associateBy { it.id }
    }

    fun itemIn(id: FileID): FileItem? = allItems[id]

    /** Every service at once, on the example account. Give each preview its own call. */
    fun services(): Services = Services(
        files = FixtureFiles(),
        transfers = FixtureTransfers(),
        preview = FixturePreview(),
        photos = FixturePhotos(),
        backup = FixtureBackup(),
        sharing = FixtureSharing(),
        requests = FixtureRequests(),
        settings = FixtureSettings(),
        system = FixtureSystem(),
        plan = MutableStateFlow(plan),
    )

    private class FixtureFiles : FilesService {
        override val changes: Flow<FileID?> = emptyFlow()
        override val syncState: StateFlow<SyncState> = MutableStateFlow<SyncState>(SyncState.Idle(updated = at("2026-11-08T09:12:00Z")))
        override val firstLoad: StateFlow<FirstLoad?> = MutableStateFlow<FirstLoad?>(null)
        override val emptying: StateFlow<TrashProgress?> = MutableStateFlow<TrashProgress?>(null)

        private fun itemsIn(folder: FileID?): List<FileItem> = when (folder) {
            null -> Fixtures.files
            "lisbon" -> Fixtures.lisbonUploading
            else -> emptyList()
        }

        override suspend fun children(of: FileID?, sort: FileSort, reversed: Boolean, after: String?): Page<FileItem> = Page(itemsIn(of))

        override suspend fun children(of: FileID?, sort: FileSort, reversed: Boolean, foldersFirst: Boolean, after: String?): Page<FileItem> = Page(itemsIn(of))

        override suspend fun recent(): List<FileItem> = Fixtures.files.sortedByDescending { it.modified ?: Instant.MIN }

        override suspend fun unlock(id: FileID): Boolean = true

        override suspend fun refresh(folder: FileID?) {}

        override suspend fun search(query: String, filter: SearchFilter, after: String?): Page<FileItem> {
            val q = query.trim().lowercase()
            val found = Fixtures.allItems.values.filter { item ->
                (q.isEmpty() || item.name.lowercase().contains(q)) && when (filter) {
                    SearchFilter.All -> true
                    SearchFilter.Folders -> item.isFolder
                    SearchFilter.Photos -> item.kind == FileKind.Image || item.kind == FileKind.Raw
                    SearchFilter.Videos -> item.kind == FileKind.Video
                    SearchFilter.Documents -> item.kind in setOf(
                        FileKind.Pdf, FileKind.Word, FileKind.Excel, FileKind.Powerpoint,
                        FileKind.Markdown, FileKind.Text, FileKind.Code, FileKind.Html,
                    )
                }
            }
            return Page(found)
        }

        override suspend fun item(id: FileID): FileItem = Fixtures.itemIn(id) ?: throw DriveError(DriveError.Kind.NotFound, "This file is not here.")

        override suspend fun path(id: FileID): List<FileItem> =
            if (Fixtures.itemIn(id)?.parent == "lisbon") listOf(Fixtures.lisbonFolder) else emptyList()

        override suspend fun pins(): List<FileItem> = emptyList()

        override suspend fun newFolder(name: String, folder: FileID?): FileItem =
            FileItem(id = "new-folder", name = name, isFolder = true, parent = folder, kind = FileKind.Folder)

        override suspend fun rename(id: FileID, to: String) {}

        override suspend fun move(ids: List<FileID>, to: FileID?) {}

        override suspend fun duplicate(id: FileID) {}

        override suspend fun setPinned(id: FileID, on: Boolean) {}

        override suspend fun setLocked(id: FileID, on: Boolean) {}

        override suspend fun setOffline(id: FileID, on: Boolean) {}

        override suspend fun trash(ids: List<FileID>, confirmToken: String?) {}

        override suspend fun trashed(after: String?): Page<FileItem> = Page(listOf(Fixtures.trashed))

        override suspend fun restore(ids: List<FileID>) {}

        override suspend fun deleteForever(ids: List<FileID>) {}

        override suspend fun emptyTrash() {}

        override suspend fun details(id: FileID): FileDetails {
            val found = item(id)
            val versions = listOf(
                FileVersion(id = "v3", number = 3, date = at("2026-11-07T16:42:00Z"), size = found.size, device = "Anna's phone", current = true),
                FileVersion(id = "v2", number = 2, date = at("2026-11-06T10:00:00Z"), size = found.size, device = "Anna's tablet"),
                FileVersion(id = "v1", number = 1, date = at("2026-11-01T09:00:00Z"), size = found.size, device = "Anna's phone"),
            )
            return FileDetails(item = found, path = path(id), versions = versions, proof = Fixtures.proof)
        }

        override suspend fun restoreVersion(id: FileID, versionID: String) {}

        override suspend fun thumbnail(id: FileID, size: ThumbSize): ByteArray? = null

        override suspend fun exportCopy(ids: List<FileID>, zip: Boolean): List<File> = throw DriveError.notAvailable

        override suspend fun trashSummary(): TrashSummary = Fixtures.trashSummary

        override suspend fun offlineItems(): List<FileItem> = emptyList()

        override suspend fun exportVersion(id: FileID, versionID: String): File = throw DriveError.notAvailable

        override suspend fun syncProblems(): List<SyncProblem> = Fixtures.syncProblems

        override suspend fun retrySync(id: String?) {}

        override suspend fun resolveSync(id: String, choice: ConflictChoice) {}
    }

    private class FixtureTransfers : TransfersService {
        override val items: StateFlow<List<UploadItem>> = MutableStateFlow(Fixtures.uploads)
        override val conflicts: StateFlow<List<UploadConflict>> = MutableStateFlow<List<UploadConflict>>(emptyList())

        override suspend fun add(sources: List<UploadSource>, to: FileID?) {}

        override suspend fun freeName(base: String, folder: FileID?): String = base

        override suspend fun usable(folder: FileID?): FileID? = folder

        override suspend fun newText(name: String, kind: FileKind, folder: FileID?): FileItem =
            FileItem(id = "new-file", name = name, parent = folder, kind = kind)

        override suspend fun pause(id: String) {}

        override suspend fun resume(id: String) {}

        override suspend fun cancel(id: String) {}

        override suspend fun retry(id: String) {}

        override suspend fun drop(id: String) {}

        override suspend fun resolve(id: String, choice: ConflictChoice, all: Boolean) {}
    }

    private class FixturePreview : PreviewService {
        override val progress: StateFlow<Map<FileID, Double>> = MutableStateFlow<Map<FileID, Double>>(emptyMap())
        override val reduced: StateFlow<Set<FileID>> = MutableStateFlow<Set<FileID>>(emptySet())

        override suspend fun open(id: FileID): PreviewContent = PreviewContent.Unsupported

        override suspend fun openOriginal(id: FileID): PreviewContent = PreviewContent.Unsupported

        override fun close(id: FileID) {}

        override fun prefetch(ids: List<FileID>) {}

        override suspend fun saveText(document: TextDocument): TextDocument = document

        override fun sentVersion(id: FileID): String? = null

        override fun keepDraft(draft: TextDocument?, of: FileID) {}

        override fun draft(of: FileID): TextDocument? = null

        override suspend fun extract(entry: ArchiveEntry, from: FileID, to: FileID?) {}

        override suspend fun openEntry(entry: ArchiveEntry, from: FileID): File = throw DriveError.notAvailable

        override suspend fun extractAll(from: FileID, to: FileID?) {}

        override suspend fun mediaInfo(id: FileID): MediaInfo = Fixtures.mediaInfo
    }

    private class FixturePhotos : PhotosService {
        private val stored = MutableStateFlow(PreviewSettings(enabled = true, format = PreviewSettings.Format.Heic, pixels = 3840))

        override val changes: Flow<Unit> = emptyFlow()
        override val rebuildState: StateFlow<RebuildState> = MutableStateFlow(RebuildState())
        override val listingNotice: StateFlow<PhotoListingNotice?> = MutableStateFlow<PhotoListingNotice?>(null)

        override suspend fun sections(source: PhotoSource): List<PhotoSection> = Fixtures.photoSections

        override suspend fun photos(section: PhotoSection, from: PhotoSource, after: String?): Page<FileItem> = Page(Fixtures.photoDay(section.day))

        override suspend fun sources(): List<FileID> = emptyList()

        override suspend fun setSources(folders: List<FileID>) {}

        override suspend fun cameraRoll(): CameraRoll = Fixtures.cameraRoll

        override suspend fun setCameraRoll(cameraRoll: CameraRoll) {}

        override suspend fun previewSettings(): PreviewSettings = stored.value

        override suspend fun apply(settings: PreviewSettings) { stored.value = settings }

        override suspend fun rebuild() {}

        override fun stopRebuild() {}

        override suspend fun clear() {}

        override suspend fun compare(id: FileID, settings: PreviewSettings?): Pair<ByteArray, ByteArray> = Pair(ByteArray(0), ByteArray(0))

        override suspend fun usage(of: PreviewSettings): PreviewUsage = PreviewUsage(
            photos = 24_742, estimatedBytes = null, skipped = 0,
            cacheBytes = 1_500_000_000, cacheLimit = 4_000_000_000, cacheLimitRange = 500_000_000L..8_000_000_000L,
        )

        override suspend fun setCacheLimit(bytes: Long) {}

        override suspend fun totals(source: PhotoSource): PhotoTotals = Fixtures.photoTotals
    }

    private class FixtureBackup : BackupService {
        override val status: StateFlow<BackupStatus> = MutableStateFlow(Fixtures.backupStatus)
        override val settings: StateFlow<BackupSettings> = MutableStateFlow(Fixtures.backupSettings)

        override suspend fun update(settings: BackupSettings) {}

        override suspend fun albums(): List<BackupAlbum> = emptyList()

        override suspend fun runNow(force: Boolean) {}

        override suspend fun replaceRefused(category: BackupStatus.Kind) {}

        override suspend fun backUpAgain() {}

        override suspend fun setPaused(paused: Boolean) {}

        override suspend fun insights(): BackupInsights = Fixtures.backupInsights

        override suspend fun retryFailed() {}

        override suspend fun exportLog(): File = throw DriveError.notAvailable

        override suspend fun requestGuide(app: String) {}

        override suspend fun devices(): List<BackupDevice> = Fixtures.backupDevices

        override suspend fun mailBackup(): MailBackup? = Fixtures.mailBackup

        override suspend fun turnOffMailBackup(moveToTrash: Boolean) {}

        override suspend fun retry(failureID: String) {}
    }

    private class FixtureSharing : SharingService {
        override val preparing: StateFlow<LinkPreparing?> = MutableStateFlow<LinkPreparing?>(null)

        override suspend fun withMe(after: String?): Page<SharedWithMe> = Page(Fixtures.received)

        override suspend fun byMe(after: String?): Page<ShareLink> = Page(emptyList())

        override suspend fun invites(): List<Invite> = listOf(Fixtures.autumnShoot)

        override suspend fun answer(invite: Invite, accept: Boolean) {}

        override suspend fun links(of: FileID): List<ShareLink> = emptyList()

        override suspend fun createLink(id: FileID, options: LinkOptions): ShareLink =
            ShareLink(id = "new-link", item = Fixtures.itemIn(id), url = null)

        override suspend fun createLink(ids: List<FileID>, options: LinkOptions): ShareLink = ShareLink(
            id = "new-link",
            item = if (ids.size == 1) Fixtures.itemIn(ids.single()) else null,
            url = null,
            isBundle = ids.size > 1,
            label = if (ids.size > 1) "Shared files" else null,
        )

        override suspend fun setPaused(link: ShareLink, on: Boolean) {}

        override suspend fun revoke(link: ShareLink) {}

        override suspend fun invite(email: String, to: FileID, role: FolderRole) {}

        override suspend fun members(id: FileID): List<ShareMember> = emptyList()

        override suspend fun setRole(member: ShareMember, role: FolderRole) {}

        override suspend fun remove(member: ShareMember) {}

        override suspend fun activity(folder: FileID?, after: String?): Page<FolderEvent> = Page(emptyList())

        override suspend fun openReceived(token: String, secret: String?, passphrase: String?): ReceivedLink =
            ReceivedLink(token = token, name = "Shared files", size = 0, kind = FileKind.Folder, browserURL = webURL(token, secret))

        override suspend fun save(link: ReceivedLink, to: FileID?): FileItem =
            FileItem(id = "saved", name = link.name, isFolder = link.kind == FileKind.Folder, parent = to, kind = link.kind)

        override fun webURL(token: String, secret: String?): Uri =
            Uri.parse("$appURL/s/$token" + (secret?.let { "#key=$it" } ?: ""))

        override suspend fun keyWarning(email: String): KeyWarning? = null

        override suspend fun accept(warning: KeyWarning) {}

        override suspend fun safetyNumber(email: String): SafetyNumber = Fixtures.safetyNumber

        override suspend fun setSafetyMatch(email: String, match: Boolean) {}

        override suspend fun leave(shared: SharedWithMe) {}

        override suspend fun setExpiry(link: ShareLink, hours: Int?) {}

        override suspend fun folderSharing(): Boolean = true
    }

    private class FixtureRequests : RequestsService {
        override suspend fun list(after: String?): Page<FileRequest> = Page(emptyList())

        override suspend fun create(options: RequestOptions): FileRequest = FileRequest(
            id = "new-request", title = options.title, note = options.note, folder = options.folder,
            maxFiles = options.maxFiles ?: 100, maxBytes = options.maxBytes, created = at("2026-11-08T09:12:00Z"),
        )

        override suspend fun link(request: FileRequest): Uri? = null

        override suspend fun close(request: FileRequest) {}

        override suspend fun remove(request: FileRequest) {}
    }

    private class FixtureSettings : SettingsService {
        private val _theme = MutableStateFlow(AppTheme.System)
        override val theme: StateFlow<AppTheme> = _theme.asStateFlow()
        override suspend fun setTheme(theme: AppTheme) { _theme.value = theme }

        private val _viewMode = MutableStateFlow(ViewMode.List)
        override val viewMode: StateFlow<ViewMode> = _viewMode.asStateFlow()
        override suspend fun setViewMode(mode: ViewMode) { _viewMode.value = mode }

        override val canLock: StateFlow<Boolean> = MutableStateFlow(true)

        private val _lockOn = MutableStateFlow(true)
        override val lockOn: StateFlow<Boolean> = _lockOn.asStateFlow()
        override suspend fun setLockOn(on: Boolean) { _lockOn.value = on }

        private val _lockDelay = MutableStateFlow(300)
        override val lockDelay: StateFlow<Int> = _lockDelay.asStateFlow()
        override suspend fun setLockDelay(seconds: Int) { _lockDelay.value = seconds }

        private val _notifications = MutableStateFlow(
            NotificationSettings(fileUpdated = true, shareReceived = true, storageWarning = true, newDeviceLogin = true, backupComplete = true),
        )
        override val notifications: StateFlow<NotificationSettings> = _notifications.asStateFlow()

        override val thumbnailJob: StateFlow<ThumbnailJob> = MutableStateFlow(ThumbnailJob())

        private val _photoLoading = MutableStateFlow(PhotoLoading.Balanced)
        override val photoLoading: StateFlow<PhotoLoading> = _photoLoading.asStateFlow()
        override suspend fun setPhotoLoading(loading: PhotoLoading) { _photoLoading.value = loading }

        private val _firstRun = MutableStateFlow(FirstRunState(done = true))
        override val firstRun: StateFlow<FirstRunState> = _firstRun.asStateFlow()
        override suspend fun setFirstRun(state: FirstRunState) { _firstRun.value = state }

        override suspend fun startThumbnailJob() {}

        override suspend fun pauseThumbnailJob() {}

        override suspend fun locations(): List<StorageLocation> = Fixtures.locations

        override suspend fun cacheUse(): List<CacheUse> = Fixtures.cacheSlices

        override suspend fun clear(kind: CacheKind) {}

        override suspend fun speedTest(): Flow<SpeedResult> = emptyFlow()

        override suspend fun usage(): List<UsageSlice> = Fixtures.usage

        private val _photoColumns = MutableStateFlow(4)
        override val photoColumns: StateFlow<Int> = _photoColumns.asStateFlow()
        override suspend fun setPhotoColumns(columns: Int) { _photoColumns.value = columns }

        private val _recentSearches = MutableStateFlow<List<String>>(emptyList())
        override val recentSearches: StateFlow<List<String>> = _recentSearches.asStateFlow()
        override suspend fun setRecentSearches(searches: List<String>) { _recentSearches.value = searches }

        private val views = mutableMapOf<FileID?, FolderView>()
        override fun folderView(folder: FileID?): FolderView? = views[folder]
        override fun setFolderView(folder: FileID?, view: FolderView) { views[folder] = view }

        override suspend fun downloadLimit(): DownloadLimit = Fixtures.downloadLimit

        override suspend fun setDownloadLimit(bytes: Long) {}

        override suspend fun lastSpeedTest(): SpeedSummary? = Fixtures.speed

        override suspend fun speedTest(includeUpload: Boolean): Flow<SpeedResult> = emptyFlow()

        override suspend fun saveNotifications(new: NotificationSettings) { _notifications.value = new }
    }

    private class FixtureSystem : SystemService {
        private val _filesLocation = MutableStateFlow(true)
        override val filesLocation: StateFlow<Boolean> = _filesLocation.asStateFlow()

        override val routes: Flow<Route> = emptyFlow()

        override val announcement: StateFlow<Announcement?> = MutableStateFlow<Announcement?>(null)

        override val online: StateFlow<Boolean> = MutableStateFlow(true)

        override suspend fun setFilesLocation(on: Boolean) { _filesLocation.value = on }

        override suspend fun permission(permission: Permission): PermissionState = PermissionState.Granted

        override suspend fun ask(permission: Permission): PermissionState = PermissionState.Granted

        override fun openSettings() {}

        override fun takeFilesUnlockRequest(): Boolean = false

        override val filesAsked: StateFlow<Boolean> = MutableStateFlow(false)

        override fun copySecret(text: String) {}

        override val freeSpace: StateFlow<Long?> = MutableStateFlow<Long?>(64 * gb)

        override val onMobileData: StateFlow<Boolean> = MutableStateFlow(false)

        override val coreVersion: StateFlow<String?> = MutableStateFlow<String?>("1.0.0")

        override suspend fun filesStatus(): FilesAppStatus = Fixtures.filesStatus

        override val filesLocationOff: StateFlow<Boolean> = MutableStateFlow(false)
    }
}
