package io.beebeeb.drive.areas.add

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.Services

/** The kind of a file that only has its name so far, for the tile beside it in Uploads (DA-0427) and Two versions (DA-0429). */
internal fun kindOf(name: String): FileKind {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "tif", "tiff" -> FileKind.Image
        "dng", "cr2", "cr3", "nef", "arw", "raf", "orf", "rw2" -> FileKind.Raw
        "svg" -> FileKind.Svg
        "mp4", "mov", "m4v", "webm", "mkv", "avi", "3gp" -> FileKind.Video
        "mp3", "m4a", "wav", "flac", "aac", "ogg", "opus" -> FileKind.Audio
        "pdf" -> FileKind.Pdf
        "doc", "docx", "odt", "rtf" -> FileKind.Word
        "xls", "xlsx", "ods", "csv" -> FileKind.Excel
        "ppt", "pptx", "odp" -> FileKind.Powerpoint
        "md", "markdown" -> FileKind.Markdown
        "txt", "text" -> FileKind.Text
        "html", "htm" -> FileKind.Html
        "zip" -> FileKind.Zip
        "rar", "7z", "tar", "gz", "bz2", "xz" -> FileKind.Archive
        "kt", "kts", "java", "swift", "py", "js", "ts", "rs", "go", "c", "h", "cpp", "json", "xml", "yaml", "yml", "sh" -> FileKind.Code
        else -> FileKind.Other
    }
}

/** Where an upload goes, for the line "To ...": Files at the top, the folder's own name, or "this folder". */
@Composable
internal fun rememberPlace(services: Services, folder: FileID?): String {
    val files = stringResource(R.string.add_place_files)
    val here = stringResource(R.string.add_place_here)
    var name by remember(folder) { mutableStateOf(if (folder == null) files else here) }
    LaunchedEffect(folder) {
        if (folder != null) {
            val known = runCatching { services.files.item(folder)?.name }.getOrNull()
            if (!known.isNullOrBlank()) name = known
        }
    }
    return name
}
