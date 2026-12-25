package io.beebeeb.drive.core

import android.net.Uri
import java.time.Instant

data class DeviceSession(
    val id: String,
    val name: String,
    val platform: String,
    val lastSeen: Instant? = null,
    val current: Boolean = false,
    /** Two letters. */
    val country: String? = null,
)

data class ExportState(
    val phase: Phase,
    val files: Int? = null,
    val bytes: Long? = null,
    val expires: Instant? = null,
) {
    enum class Phase { None, Building, Ready, Failed, Limited }
}

data class DeletionOverview(
    val email: String,
    val files: Int? = null,
    val bytes: Long? = null,
    /** The email with the link is out. */
    val emailSent: Boolean = false,
    /** The account has two-step on: asking and asking again need a code. */
    val needsCode: Boolean = false,
    /** Set once deletion is scheduled: it can be undone until then. */
    val scheduledUntil: Instant? = null,
)

/** Where the 12 words are kept (core's KeyEntryStatus). */
enum class WordsStatus { Stored, NotStored, Hidden }

enum class AppTheme { System, Light, Dark }
enum class ViewMode { List, Grid }

/** How hard photo grids load: data saver, balanced, smooth. */
enum class PhotoLoading { DataSaver, Balanced, Smooth }

/** What first-run setup can leave open. */
enum class SetupItem { AppLock, PhotoBackup, Contacts, Calendar, Notifications }

/** First-run setup of this account on this phone. Once [done], `.FirstRun` is not sent again. */
data class FirstRunState(
    val done: Boolean = false,
    /** Skipped, still shown under "Finish setup". */
    val remaining: Set<SetupItem> = emptySet(),
    val cardDismissed: Boolean = false,
)

data class NotificationSettings(
    val fileUpdated: Boolean,
    val shareReceived: Boolean,
    val storageWarning: Boolean,
    val newDeviceLogin: Boolean,
    val backupComplete: Boolean,
    /** The app's own switch over all of them; off also unregisters this phone from push. */
    val push: Boolean = true,
    /** The three below are made on this phone by photo backup. */
    val dailySummary: Boolean = true,
    val weeklyCheckIn: Boolean = true,
    val needsAttention: Boolean = true,
)

data class StorageLocation(
    val id: String,
    val name: String,
    val selected: Boolean,
    val subtitle: String? = null,
    val isDefault: Boolean = false,
    /** Listed, cannot be picked yet. */
    val comingSoon: Boolean = false,
    /** Countries are grouped under the Europe row. */
    val isCountry: Boolean = false,
    /** A ready line under the list, e.g. "only store in" set on web or desktop. */
    val note: String? = null,
)

enum class CacheKind { Thumbnails, Previews, Offline, Temporary }

data class CacheUse(val kind: CacheKind, val bytes: Long) {
    val id: CacheKind get() = kind
}

data class ThumbnailJob(
    val phase: Phase = Phase.Waiting,
    val done: Int = 0,
    val total: Int = 0,
    val failed: Int = 0,
) {
    enum class Phase { Waiting, Running, Paused, Failed, Done }
}

data class SpeedResult(
    val phase: Phase,
    /** Milliseconds for latency, bytes per second for the rest. */
    val value: Double? = null,
    val progress: Double = 0.0,
    /** The line under the value: "Ping 3/5", "Downloading 5 MB sample (2/3)". */
    val detail: String? = null,
    /** The test stopped: why, ready to show. */
    val error: String? = null,
) {
    enum class Phase { Connecting, Latency, Download, Upload, Encryption, Done }
}

data class UsageSlice(val name: String, val bytes: Long) {
    val id: String get() = name
}

enum class Permission { Photos, Contacts, Calendar, Notifications, Camera }

enum class PermissionState {
    /** `.Limited` is photos (selected photos only) and contacts (selected contacts only). */
    Granted, Limited, Denied, NotAsked;

    val allows: Boolean get() = this == Granted || this == Limited
}

data class Announcement(
    val id: String,
    val text: String,
    val url: Uri? = null,
)

/** The last finished speed test on this phone. Speeds in bytes per second, times in milliseconds. */
data class SpeedSummary(
    val date: Instant,
    val onWifi: Boolean,
    val latency: Double,
    val latencyMin: Double,
    val latencyMax: Double,
    val jitter: Double,
    val download: Double,
    /** null = skipped on mobile data. */
    val upload: Double?,
    val encryption: Double?,
)

/** How one folder is shown, remembered per folder. */
data class FolderView(
    val mode: ViewMode = ViewMode.List,
    val sort: FileSort = FileSort.Name,
    val reversed: Boolean = false,
    val foldersFirst: Boolean = true,
)

/** Room for downloaded files on this phone; the oldest go first. */
data class DownloadLimit(
    val limit: Long,
    val range: LongRange,
    val used: Long,
)

data class FilesAppStatus(
    val syncing: Boolean = false,
    val problems: List<SyncProblem> = emptyList(),
    /** Made in another app's file picker and not uploaded yet: lost when Beebeeb leaves the picker. null = something waits, how much is not known. */
    val waitingCount: Int? = 0,
    val waitingBytes: Long = 0,
)

data class TwoStepStatus(
    val on: Boolean,
    val added: Instant? = null,
    val lastUsed: Instant? = null,
    val codesLeft: Int? = null,
    val codesTotal: Int? = null,
)

/** The values on the rows of Sign-in and security. */
data class SecurityOverview(
    val passwordChanged: Instant? = null,
    val twoStepOn: Boolean,
    val sessions: Int,
)

/** One line of the security checkup; [key] is the server's name for the factor. */
data class CheckupFactor(val key: String, val done: Boolean) {
    val id: String get() = key
}

/** One row of Sign-in activity, never about files. */
data class AccountEvent(
    val id: String,
    val what: String,
    val at: Instant,
    val country: String? = null,
    /** The device as it reports itself. */
    val device: String? = null,
    /** The server's name for the event, for the row's icon; empty = not known. */
    val type: String = "",
)

/** Another device asking to sign in, found by the code it shows. */
data class ApprovalRequest(
    val code: String,
    /** Measured by Beebeeb. */
    val country: String? = null,
    val address: String,
    val requested: Instant? = null,
    val expires: Instant? = null,
    /** Reported by the device, not verified. */
    val device: String? = null,
    val app: String? = null,
    val os: String? = null,
)

data class PasswordVerdict(
    val strong: Boolean,
    /** Ready to show: "Strong.", or what is wrong with it. */
    val text: String,
)
