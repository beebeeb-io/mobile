package io.beebeeb.drive.core

import java.time.Instant

typealias FileID = String

/** What went wrong: [kind] tells screens apart, [code] is the service's own when it has one, [text] is ready to show. */
data class DriveError(val kind: Kind, val text: String, val code: String = "") : Exception(text) {
    sealed interface Kind {
        data object Offline : Kind
        data object Unreachable : Kind
        data class WaitSeconds(val seconds: Int) : Kind
        data object SignedOut : Kind
        data object Locked : Kind
        data object NeedsPassword : Kind
        data object Conflict : Kind
        data object StorageFull : Kind
        data object ReadOnly : Kind
        data object NeedsPlan : Kind
        data object NotFound : Kind
        data object TooLarge : Kind
        data object Unreadable : Kind
        data object UpdateNeeded : Kind
        data object Refused : Kind
        data object Other : Kind
    }

    companion object {
        /** `code` of a fingerprint or face that did not match, as opposed to a cancelled prompt (empty `text`). */
        const val biometricFailed: String = "biometric_failed"

        /** What a call answers while its live class does not have it yet. Its text comes from the screen's strings. */
        val notAvailable: DriveError = DriveError(Kind.Other, "", "not_available")
    }
}

data class Page<T>(val items: List<T>, val next: String? = null)

enum class FileKind { Folder, Image, Raw, Svg, Video, Audio, Pdf, Word, Excel, Powerpoint, Markdown, Code, Text, Html, Zip, Archive, Other }

sealed interface OfflineState {
    data object No : OfflineState
    data object Queued : OfflineState
    data class Loading(val fraction: Double) : OfflineState
    data object Ready : OfflineState
    data object Failed : OfflineState
}

enum class FileSort { Name, Modified, Size, Kind }

/** What the file list is doing; [updated] is when it was last read whole. */
sealed interface SyncState {
    data class Idle(val updated: Instant? = null) : SyncState
    data object Reading : SyncState
    data object Reconnecting : SyncState
}

enum class SearchFilter { All, Folders, Photos, Videos, Documents }

enum class ThumbSize { Row, Tile, Screen }

data class FileItem(
    val id: FileID,
    val name: String,
    val isFolder: Boolean = false,
    val parent: FileID? = null,
    val size: Long = 0,
    val created: Instant? = null,
    val modified: Instant? = null,
    val kind: FileKind = FileKind.Other,
    val versionID: String? = null,
    val pinned: Boolean = false,
    val locked: Boolean = false,
    val shared: Boolean = false,
    val readOnly: Boolean = false,
    val offline: OfflineState = OfflineState.No,
    val waitingUpload: Boolean = false,
    /** Came in through a camera roll backup. */
    val fromBackup: Boolean = false,
    /** Folders: how many items are in it, null = not known. */
    val itemCount: Int? = null,
    /** When it was moved to Trash. */
    val trashed: Instant? = null,
    /** The Beebeeb service that manages it ("mail_backup"), null for the person's own. */
    val managedBy: String? = null,
    /** Length of a video in seconds, null = not known. */
    val duration: Double? = null,
    /** The Backups folder at the top of Files: it cannot be renamed, moved or trashed, and nothing is added to it. */
    val isBackupsRoot: Boolean = false,
    /** The `UploadItem.id` of a file that is still waiting to upload. */
    val uploadID: String? = null,
)

/** What `Router.pickFolder` gives back. A null [id] is My files. */
data class FolderPick(val id: FileID?, val name: String = "")

data class FileVersion(
    val id: String,
    val number: Int,
    val date: Instant,
    val size: Long,
    val device: String? = null,
    val current: Boolean = false,
)

data class ProofInfo(val cipher: String, val chunks: Int, val place: String)

data class FileDetails(
    val item: FileItem,
    val path: List<FileItem>,
    val versions: List<FileVersion>,
    val proof: ProofInfo,
)

data class AccountSummary(
    val userID: String,
    val email: String,
    val name: String,
    /** null = not known. */
    val emailVerified: Boolean? = null,
    val frozen: Boolean = false,
    /** Set while the account is scheduled to be deleted on this date. */
    val deletionDate: Instant? = null,
)

data class PlanInfo(
    val name: String,
    val used: Long,
    val limit: Long,
    val mayUpload: Boolean = true,
    val readOnly: Boolean = false,
    val needsPlan: Boolean = false,
    val notice: String? = null,
    val renews: Instant? = null,
    val billing: Billing? = null,
) {
    enum class Billing { Monthly, Yearly }
}

enum class AccountStep { ConfirmEmail, AcceptTerms, UpdateNeeded, Unknown }

sealed interface SessionState {
    data object Starting : SessionState
    data class Unreachable(val error: DriveError) : SessionState
    data class Wait(val until: Instant) : SessionState
    data class StorageError(val error: DriveError) : SessionState
    data object SignedOut : SessionState
    data object NeedsWords : SessionState
    data object WordsNotConfirmed : SessionState
    data class AccountStep(val step: io.beebeeb.drive.core.AccountStep) : SessionState
    data object Locked : SessionState
    data class Open(val summary: AccountSummary) : SessionState
}

/** The line over Trash and its row in Files: "12 items · 240 MB". */
data class TrashSummary(val count: Int, val bytes: Long)

/** Emptying Trash: "5 of 12 items deleted for good". */
data class TrashProgress(val done: Int, val total: Int) {
    companion object {
        /** The most one password confirmation deletes for good. */
        const val part: Int = 500
    }
}

/** The first read of the file list after signing in: "18,240 of 40,112 · about 1 min left". */
data class FirstLoad(
    val done: Int,
    val total: Int,
    val secondsLeft: Int? = null,
    val thumbnailsWaitingForWifi: Boolean = false,
)

/** One thing that did not sync, with why in plain words. */
data class SyncProblem(
    val id: String,
    val name: String,
    val reason: String,
    val conflict: Conflict? = null,
    val kind: FileKind = FileKind.Other,
) {
    data class Side(
        /** null = this phone. */
        val device: String? = null,
        val date: Instant,
        val size: Long,
    )

    /** Changed in two places at once: the two versions to choose from. */
    data class Conflict(val mine: Side, val theirs: Side)
}
