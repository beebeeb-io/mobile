package io.beebeeb.drive.core

import java.time.Instant

data class PhotoSection(val day: Instant, val count: Int) {
    val id: Instant get() = day
}

/** One of the chips over the grid. */
sealed interface PhotoSource {
    data object All : PhotoSource
    data object CameraRoll : PhotoSource
    data class Folder(val id: FileID) : PhotoSource
}

data class PhotoListingNotice(
    val text: String,
    /** Nothing is running: reading the sections again tries again. */
    val canRetry: Boolean,
)

data class CameraRoll(
    val enabled: Boolean,
    /** Every device that has backed up its camera roll. */
    val devices: List<Device> = emptyList(),
    /** null = all devices, also ones added later. */
    val selected: List<FileID>? = null,
) {
    data class Device(
        val id: FileID,
        val name: String,
        /** Photos and videos in its backup. */
        val count: Int? = null,
        val thisDevice: Boolean = false,
    )
}

data class PreviewUsage(
    val photos: Int,
    /** null = not known yet. */
    val estimatedBytes: Long? = null,
    /** Not on this phone, so no preview can be made. */
    val skipped: Int = 0,
    val cacheBytes: Long,
    val cacheLimit: Long,
    val cacheLimitRange: LongRange,
    /** Previews stored in the account, counted toward storage. */
    val storedPhotos: Int? = null,
    val storedBytes: Long? = null,
)

data class PreviewSettings(
    val enabled: Boolean,
    val format: Format,
    val pixels: Int,
) {
    enum class Format { Heic, Jpeg }

    companion object {
        /** The sizes a preview can be made in, in pixels. Their names come from the strings. */
        val sizes: List<Int> = listOf(1280, 1920, 2560, 3840)
    }
}

data class RebuildState(
    val phase: Phase = Phase.Idle,
    val done: Int = 0,
    val total: Int = 0,
    val failed: Int = 0,
) {
    enum class Phase { Idle, Running, Stopped, Partial, Done }
}

data class BackupStatus(
    val phase: Phase = Phase.Off,
    val done: Int = 0,
    val total: Int = 0,
    val failed: Int = 0,
    val current: String? = null,
    val lastBackup: Instant? = null,
    /** Ready to show: why nothing is being backed up. */
    val blocked: String? = null,
    val contacts: Category? = null,
    val calendar: Category? = null,
    /** Uploads wait until the person opens the app. */
    val waitingForApp: Boolean = false,
    /** Known on this phone and not sent yet. */
    val waiting: Int = 0,
    /** [blocked] because the system does not let Beebeeb read the photos. */
    val noAccess: Boolean = false,
) {
    enum class Phase { Off, Idle, Scanning, Uploading, WaitingForWifi, Paused, Blocked }
    enum class Fix { Retry, Anyway, OpenSettings }
    enum class Kind { Contacts, Calendar }

    data class Category(
        val count: Int,
        val lastBackup: Instant? = null,
        val problem: String? = null,
        val running: Boolean = false,
        /** What the person can do about [problem]: `.Retry` is `runNow(force: false)`, `.Anyway` is `replaceRefused`. */
        val fix: Fix? = null,
        /** A run that starts by itself on Wi-Fi. */
        val waitingForWifi: Boolean = false,
        /** There is nothing on this phone to back up; [problem] says so, and nothing failed. */
        val nothing: Boolean = false,
    ) {
        val failing: Boolean get() = problem != null && !nothing
        val waiting: Boolean get() = waitingForWifi || (!nothing && lastBackup == null)
    }
}

/**
 * How the backup is doing: photos, contacts and calendar together. Decided once, in `BackupService.summary`; every
 * screen that shows a backup state reads that, so none says it is fine while another does not.
 */
sealed interface BackupSummary {
    data object Off : BackupSummary
    data object NoAccess : BackupSummary
    data object Blocked : BackupSummary
    data object Paused : BackupSummary
    data object WaitingForWifi : BackupSummary
    data object Scanning : BackupSummary
    data object Failed : BackupSummary
    data object Waiting : BackupSummary
    data object Done : BackupSummary

    /** [left] photos; 0 while it is contacts or calendar. */
    data class Uploading(val left: Int) : BackupSummary
}

data class BackupSettings(
    val photos: Boolean = false,
    val contacts: Boolean = false,
    val calendar: Boolean = false,
    val videos: Boolean = true,
    val wifiOnly: Boolean = true,
    /** null = all photos. */
    val albums: List<String>? = null,
    /** Keep the backup key usable while the app is locked. */
    val whileLocked: Boolean = false,
)

data class BackupAlbum(
    val id: String,
    val name: String,
    val count: Int,
)

data class BackupInsights(
    val onDevice: Int,
    val backedUp: Int,
    val waiting: Int,
    val localMissing: Int = 0,
    val bytes: Long,
    val lastScan: Instant? = null,
    val lastVerified: Instant? = null,
    val recent: List<Day> = emptyList(),
    val failures: List<Failure> = emptyList(),
) {
    data class Day(val day: Instant, val count: Int, val bytes: Long) {
        val id: Instant get() = day
    }

    data class Failure(val id: String, val name: String, val reason: String)
}

/** The line under the Photos title: "12,430 photos · 842 videos · 216 GB". */
data class PhotoTotals(val photos: Int, val videos: Int, val bytes: Long)

/** One device's folder under Backups. */
data class BackupDevice(
    /** Its folder: `children(of:)` lists what it backs up. */
    val id: FileID,
    val name: String,
    val kind: Kind = Kind.Other,
    val thisDevice: Boolean = false,
    /** null = not known. */
    val signedIn: Boolean? = null,
    val photos: Int? = null,
    val bytes: Long? = null,
    val lastBackup: Instant? = null,
) {
    enum class Kind { Phone, Tablet, Computer, Other }
}

/** Mail Backup as this phone sees it. A computer runs it. */
data class MailBackup(
    val on: Boolean,
    /** Its folder, also the kept one after turning off. */
    val folder: FileID? = null,
    val bytes: Long = 0,
    val lastBackup: Instant? = null,
)
