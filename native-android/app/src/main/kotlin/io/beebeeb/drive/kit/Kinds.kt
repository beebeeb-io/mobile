package io.beebeeb.drive.kit

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.beebeeb.drive.R
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.FileVersion
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.UploadItem
import io.beebeeb.drive.core.UploadState
import io.beebeeb.kit.AkIcon
import java.text.NumberFormat
import java.time.Instant
import java.util.Locale

/** Where a file row was opened; the actions around it differ per place. */
enum class FileContext { Drive, Search, Trash, Shared, Photos, Preview }

/** The icon a file kind wears in tiles, rows and viewers. */
val FileKind.symbol: AkIcon
    get() = when (this) {
        FileKind.Folder -> AkIcon.Folder
        FileKind.Image, FileKind.Svg -> AkIcon.Photo
        FileKind.Raw -> AkIcon.Camera
        FileKind.Video -> AkIcon.Video
        FileKind.Audio -> AkIcon.FileAudio
        FileKind.Pdf, FileKind.Word -> AkIcon.Doc
        FileKind.Excel -> AkIcon.Sheet
        FileKind.Powerpoint -> AkIcon.FilePresentation
        FileKind.Markdown -> AkIcon.Note
        FileKind.Code -> AkIcon.FileCode
        FileKind.Text -> AkIcon.File
        FileKind.Html -> AkIcon.Globe
        FileKind.Zip -> AkIcon.FileArchive
        FileKind.Archive -> AkIcon.Archive
        FileKind.Other -> AkIcon.File
    }

/** The spoken name of a file kind. */
@Composable
fun FileKind.label(): String = stringResource(
    when (this) {
        FileKind.Folder -> R.string.kit_folder
        FileKind.Image -> R.string.kit_kind_image
        FileKind.Raw -> R.string.kit_kind_raw
        FileKind.Svg -> R.string.kit_kind_svg
        FileKind.Video -> R.string.kit_kind_video
        FileKind.Audio -> R.string.kit_kind_audio
        FileKind.Pdf -> R.string.kit_kind_pdf
        FileKind.Word -> R.string.kit_kind_word
        FileKind.Excel -> R.string.kit_kind_excel
        FileKind.Powerpoint -> R.string.kit_kind_powerpoint
        FileKind.Markdown -> R.string.kit_kind_markdown
        FileKind.Code -> R.string.kit_kind_code
        FileKind.Text -> R.string.kit_kind_text
        FileKind.Html -> R.string.kit_kind_html
        FileKind.Zip -> R.string.kit_kind_zip
        FileKind.Archive -> R.string.kit_kind_archive
        FileKind.Other -> R.string.kit_kind_other
    }
)

/** Pictures, videos and photo kinds can show a thumbnail. */
val FileItem.isPicture: Boolean
    get() = !isFolder && when (kind) {
        FileKind.Image, FileKind.Raw, FileKind.Video, FileKind.Svg -> true
        else -> false
    }

/** The icon for this item, including the backups root. */
val FileItem.symbol: AkIcon
    get() = if (isBackupsRoot) AkIcon.Sync else kind.symbol

/**
 * The one line under a file name: size and time, or the state that overrides
 * them, as the list shows it.
 */
@Composable
fun FileItem.meta(now: Instant = Instant.now()): String {
    val bytes = formatSize(size)
    if (!isFolder) {
        when (val state = offline) {
            is OfflineState.Queued -> return stringResource(R.string.kit_waiting_download)
            is OfflineState.Loading -> {
                val done = (size * state.fraction.coerceIn(0.0, 1.0)).toLong()
                return stringResource(R.string.kit_downloading, formatSize(done), bytes)
            }
            OfflineState.Ready -> return stringResource(R.string.kit_on_this_phone)
            OfflineState.Failed -> return stringResource(R.string.kit_could_not_download)
            OfflineState.No -> Unit
        }
        if (waitingUpload) return stringResource(R.string.kit_waiting_upload, bytes)
    }
    val what = if (isFolder) {
        val count = itemCount
        if (count == null) {
            stringResource(R.string.kit_folder)
        } else {
            val formatted = NumberFormat.getIntegerInstance(Locale.UK).format(count)
            pluralStringResource(R.plurals.kit_items, count, formatted)
        }
    } else {
        bytes
    }
    val stamp = modified
    return if (stamp != null) stringResource(R.string.kit_meta_dot, what, stamp.listText(now)) else what
}

/** The newest older copy in a file's version list. */
val List<FileVersion>.previous: FileVersion?
    get() = filter { !it.current }.maxByOrNull { it.number }

/**
 * What opening a file starts: documents go to their viewer, everything else
 * to the preview pages, starting at this item.
 */
fun opening(item: FileItem, among: List<FileItem> = emptyList()): Route {
    return when (item.kind) {
        FileKind.Image, FileKind.Raw, FileKind.Video, FileKind.Audio -> {
            val sound = item.kind == FileKind.Audio
            val same = among.filter {
                !it.isFolder && !it.waitingUpload && (!it.locked || it.id == item.id) &&
                    (if (sound) it.kind == FileKind.Audio else it.kind == FileKind.Image || it.kind == FileKind.Raw || it.kind == FileKind.Video)
            }
            val at = same.indexOfFirst { it.id == item.id }
            val pages = if (at < 0) {
                listOf(item)
            } else {
                same.subList((at - 12).coerceAtLeast(0), (at + 13).coerceAtMost(same.size))
            }
            Route.Preview(items = pages.map { it.id }, start = item.id)
        }
        else -> Route.Document(item.id)
    }
}

/** Kept here so rows can resolve their queued upload without reaching into core. */
internal fun resolveUpload(item: FileItem, uploads: List<UploadItem>): UploadItem? {
    if (!item.waitingUpload || item.isFolder) return null
    return uploads.firstOrNull {
        it.folder == item.parent && it.name == item.name && it.state != UploadState.Done
    }
}

internal fun uploadConflict(queued: UploadItem?): String? {
    val failed = queued?.state as? UploadState.Failed ?: return null
    return if (failed.error.kind == DriveError.Kind.Conflict) queued.id else null
}
