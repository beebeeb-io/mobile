package io.beebeeb.drive.core

import android.net.Uri
import androidx.media3.exoplayer.source.MediaSource
import java.time.Instant

sealed interface UploadSource {
    /** A file of another app, given by its picker. */
    data class File(val url: Uri) : UploadSource
    data class Photo(val assetID: String) : UploadSource
    data class Data(val data: ByteArray, val name: String) : UploadSource
    /** Fetched when its turn comes: a copy in a folder of its own, which goes once it is queued. [name] shows until then. */
    data class Picked(val name: String, val load: suspend () -> java.io.File) : UploadSource
}

sealed interface UploadState {
    data object Waiting : UploadState
    data object WaitingForWifi : UploadState
    data object Preparing : UploadState
    data object Sending : UploadState
    data object Paused : UploadState
    data class Failed(val error: DriveError) : UploadState
    data object Done : UploadState
}

enum class ConflictChoice { KeepBoth, Overwrite, Skip }

data class UploadItem(
    val id: String,
    val name: String,
    val folder: FileID?,
    val progress: Double = 0.0,
    val state: UploadState = UploadState.Waiting,
    val size: Long? = null,
)

data class UploadConflict(
    val id: String,
    val name: String,
    val folder: FileID?,
    val newSize: Long? = null,
    val existingSize: Long? = null,
    val newDate: Instant? = null,
    val existingDate: Instant? = null,
    /** The device that made the existing file. */
    val existingDevice: String? = null,
)

data class TextDocument(
    val id: FileID,
    val text: String,
    val baseVersion: String?,
    val kind: FileKind,
    val editable: Boolean,
    val versionNumber: Int? = null,
    /** Set when `text` is only the start of a longer file. */
    val totalLines: Int? = null,
    /** Why the file cannot be edited; null = it can, or `FileItem.readOnly` says why not. `.Binary` and `.NotUTF8` come with an empty `text`. */
    val readOnlyReason: ReadOnlyReason? = null,
) {
    enum class ReadOnlyReason { TooLarge, Binary, NotUTF8 }
}

data class ArchiveEntry(
    val path: String,
    val name: String,
    val isFolder: Boolean,
    val size: Long,
    val modified: Instant? = null,
    /** The archive wants a password for it. */
    val encrypted: Boolean = false,
    /** Why taking out leaves it behind (a link, an unsafe name, too large), ready to show. */
    val refused: String? = null,
) {
    val id: String get() = path
}

sealed interface PreviewContent {
    data class Image(val data: ByteArray) : PreviewContent
    /** Media read through a data source, never written open to disk. */
    data class Stream(val source: MediaSource) : PreviewContent
    data class File(val file: java.io.File) : PreviewContent
    data class Text(val document: TextDocument) : PreviewContent
    data class Archive(val entries: List<ArchiveEntry>) : PreviewContent
    data object Unsupported : PreviewContent
}

/** The rows of Details for a photo or video. Each is null when the file does not say. */
data class MediaInfo(
    val taken: Instant? = null,
    /** The device it was backed up from. */
    val from: String? = null,
    val camera: String? = null,
    val lens: String? = null,
    /** Ready to show: "ISO 100 · 1/500 s · f/4". */
    val exposure: String? = null,
    val focalLength: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    /** Ready to show: "4K HEIC", or the camera's own preview of a RAW. */
    val preview: String? = null,
    val previewBytes: Long? = null,
)
