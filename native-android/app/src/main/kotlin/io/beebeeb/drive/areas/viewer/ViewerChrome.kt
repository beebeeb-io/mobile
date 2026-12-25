package io.beebeeb.drive.areas.viewer

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.MediaInfo
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.kit.clockTime
import io.beebeeb.drive.kit.dayText
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.kit.AViewerChip
import kotlin.math.roundToInt

/** First word of the camera name plus the file extension, e.g. "Sony ARW". */
fun rawFormatName(item: FileItem, camera: String?): String {
    val ext = if (item.name.contains('.')) item.name.substringAfterLast('.').uppercase() else ""
    val vendor = camera?.trim()?.split(Regex("\\s+"))?.firstOrNull { it.isNotBlank() }
    return when {
        vendor != null && ext.isNotEmpty() -> "$vendor $ext"
        vendor != null -> vendor
        ext.isNotEmpty() -> ext
        else -> "RAW"
    }
}

@Composable
fun viewerDuration(seconds: Double): String {
    val total = seconds.roundToInt().coerceAtLeast(0)
    return stringResource(R.string.viewer_duration, total / 60, total % 60)
}

@Composable
fun viewerDay(item: FileItem, info: MediaInfo?): String {
    val at = info?.taken ?: item.modified
    return at?.dayText() ?: item.name
}

@Composable
fun viewerSub(item: FileItem, info: MediaInfo?): String {
    val at = info?.taken ?: item.modified
    val parts = mutableListOf<String>()
    at?.clockTime()?.let { parts += it }
    when (item.kind) {
        FileKind.Raw -> parts += item.name
        FileKind.Video -> {
            info?.from?.let { parts += it }
            item.duration?.let { parts += viewerDuration(it) }
        }
        else -> info?.from?.let { parts += it }
    }
    if (parts.isEmpty()) parts += item.name
    return parts.joinToString(" · ")
}

@Composable
fun viewerChips(
    item: FileItem,
    info: MediaInfo?,
    online: Boolean,
    showingOriginal: Boolean,
    hasOriginal: Boolean,
    fetchingOriginal: Boolean,
    fraction: Double?,
    onPreview: () -> Unit,
    onOriginal: () -> Unit,
    onCancelOriginal: () -> Unit,
): List<AViewerChip> {
    if (item.kind == FileKind.Video) return emptyList()
    if (item.kind == FileKind.Raw) {
        return listOf(
            AViewerChip(label = stringResource(R.string.viewer_camera_preview_chip, rawFormatName(item, info?.camera))),
            AViewerChip(label = stringResource(R.string.viewer_raw_chip, formatSize(item.size))),
        )
    }
    val whole = formatSize(item.size)
    val preview = info?.preview?.takeIf { it.isNotBlank() }
    val chips = mutableListOf<AViewerChip>()
    chips += AViewerChip(
        label = if (preview != null) stringResource(R.string.viewer_preview_chip, preview) else stringResource(R.string.viewer_preview_word),
        on = !showingOriginal,
        onClick = onPreview,
    )
    chips += when {
        fetchingOriginal -> AViewerChip(
            label = stringResource(
                R.string.viewer_original_part,
                formatSize(((fraction ?: 0.0).coerceIn(0.0, 1.0) * item.size).toLong()),
                whole,
            ),
            on = true,
            onClick = onCancelOriginal,
        )
        hasOriginal -> AViewerChip(
            label = stringResource(R.string.viewer_original_chip, whole),
            on = showingOriginal,
            onClick = onOriginal,
        )
        !online && item.offline != OfflineState.Ready -> AViewerChip(
            label = stringResource(R.string.viewer_original_connection),
        )
        else -> AViewerChip(
            label = stringResource(R.string.viewer_original_chip, whole),
            on = false,
            onClick = onOriginal,
        )
    }
    return chips
}
