package io.beebeeb.drive.kit

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FilesService
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.ThumbSize
import io.beebeeb.drive.core.UploadItem
import io.beebeeb.drive.core.UploadState
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.ALead
import io.beebeeb.kit.AProgress
import io.beebeeb.kit.ARow
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import java.text.Normalizer
import java.util.Locale

/**
 * One file in a list: a 40 px thumbnail or a check when selecting, the name
 * cut in the middle for a file and at the end for a folder (DA-0420b), with its badge, a second line (upload,
 * conflict, state or size and time), and the progress bar when it is moving. At least 68 high.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileRow(
    item: FileItem,
    files: FilesService,
    modifier: Modifier = Modifier,
    mark: String? = null,
    subtitle: String? = null,
    uploads: List<UploadItem> = emptyList(),
    selected: Boolean = false,
    selecting: Boolean = false,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    onMore: (() -> Unit)? = null,
    onConflict: ((String) -> Unit)? = null,
    reachable: Boolean = true,
) {
    val queued = resolveUpload(item, uploads)
    val upload = queued?.takeIf { it.state == UploadState.Sending }
    val choice = uploadConflict(queued)
    val uploadText: String? = if (upload != null) {
        val total = upload.size ?: item.size
        val (part, all) = uploadParts(upload.progress, total)
        stringResource(R.string.kit_uploading, part, all)
    } else {
        null
    }
    val second = when {
        !reachable -> stringResource(R.string.kit_meta_dot, formatSize(item.size), stringResource(R.string.files_needs_connection))
        choice != null -> stringResource(R.string.kit_two_versions)
        uploadText != null -> uploadText
        subtitle != null -> subtitle
        else -> item.meta()
    }
    val offline = item.offline
    val progress: Float? = when {
        upload != null -> upload.progress.coerceIn(0.0, 1.0).toFloat()
        offline is OfflineState.Loading -> offline.fraction.coerceIn(0.0, 1.0).toFloat()
        else -> null
    }
    val conflictClick: (() -> Unit)? = if (choice != null && onConflict != null) {
        { onConflict(choice) }
    } else {
        null
    }
    val handleClick = conflictClick ?: onClick
    val interactive = handleClick != null || onLongClick != null
    val isSelected = selected
    val clickModifier = if (interactive) {
        Modifier.combinedClickable(
            enabled = true,
            role = Role.Button,
            onClick = handleClick ?: {},
            onLongClick = onLongClick,
        )
    } else {
        Modifier
    }
    val large = LocalDensity.current.fontScale >= 1.5f
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = AkSize.rowTwoLines)
            .background(if (isSelected) Ak.colors.rowSel else Color.Transparent)
            .semantics(mergeDescendants = true) {
                if (isSelected || selecting) this.selected = isSelected
            }
            .then(clickModifier)
            .padding(horizontal = AkSize.gutter, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AkSize.gutter),
    ) {
        Box(
            modifier = Modifier.widthIn(min = AkSize.tile).alpha(if (reachable) 1f else 0.38f),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (isSelected || selecting) {
                SelectionMark(selected = isSelected)
            } else {
                FileThumbnail(item = item, size = ThumbSize.Row, files = files)
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = highlightedName(item.name, mark),
                    modifier = Modifier.weight(1f, fill = false).alpha(if (reachable) 1f else 0.38f),
                    style = Ak.type.body.copy(letterSpacing = (-0.005).em),
                    color = Ak.colors.ink,
                    maxLines = 1,
                    softWrap = false,
                    overflow = if (item.isFolder) TextOverflow.Ellipsis else TextOverflow.MiddleEllipsis,
                )
                FileBadges(item)
            }
            Text(
                text = second,
                style = Ak.type.sub,
                color = if (offline == OfflineState.Failed) Ak.colors.red else Ak.colors.sub,
                maxLines = if (large) 3 else 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (progress != null) {
                AProgress(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp, bottom = 2.dp),
                    value = progress,
                    tone = AkTone.Ink,
                )
            }
        }
        if (onMore != null) {
            val moreLabel = stringResource(R.string.kit_more_for, item.name)
            Box(
                modifier = Modifier
                    .size(AkSize.touch)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onMore),
                contentAlignment = Alignment.Center,
            ) {
                AIcon(
                    icon = AkIcon.MoreH,
                    size = AkSize.icon,
                    tint = Ak.colors.glyph,
                    label = moreLabel,
                )
            }
        }
    }
}

@Composable
private fun SelectionMark(selected: Boolean) {
    Box(
        modifier = Modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(if (selected) Ak.colors.ink else Color.Transparent)
            .border(
                width = 2.dp,
                color = if (selected) Ak.colors.ink else Ak.colors.ink3,
                shape = CircleShape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            AIcon(icon = AkIcon.Check, size = 14.dp, tint = Ak.colors.onInk)
        }
    }
}

@Composable
private fun highlightedName(name: String, mark: String?): AnnotatedString {
    val range = if (mark.isNullOrEmpty()) null else markRange(name, mark)
    if (range == null) return AnnotatedString(name)
    return buildAnnotatedString {
        append(name)
        addStyle(
            style = SpanStyle(background = Ak.colors.amber.copy(alpha = 0.18f)),
            start = range.first,
            end = range.last + 1,
        )
    }
}

private fun markRange(name: String, mark: String): IntRange? {
    val foldedName = foldForSearch(name)
    val foldedMark = foldForSearch(mark).text
    if (foldedMark.isEmpty()) return null
    val at = foldedName.text.indexOf(foldedMark)
    if (at < 0) return null
    val start = foldedName.starts[at]
    val end = foldedName.ends[at + foldedMark.length - 1]
    if (end <= start) return null
    return start until end
}

private class FoldedName(val text: String, val starts: IntArray, val ends: IntArray)

private fun foldForSearch(value: String): FoldedName {
    val built = StringBuilder()
    val starts = ArrayList<Int>()
    val ends = ArrayList<Int>()
    var i = 0
    while (i < value.length) {
        val codePoint = value.codePointAt(i)
        val count = Character.charCount(codePoint)
        val lowered = String(Character.toChars(codePoint))
            .lowercase(Locale.UK)
        val decomposed = Normalizer.normalize(lowered, Normalizer.Form.NFD)
        for (c in decomposed) {
            if (Character.getType(c) == Character.NON_SPACING_MARK.toInt()) continue
            built.append(c)
            starts.add(i)
            ends.add(i + count)
        }
        i += count
    }
    return FoldedName(built.toString(), starts.toIntArray(), ends.toIntArray())
}

/**
 * A row that opens a place rather than a file (Backups, Trash): the same 40
 * tile, title, optional second line and chevron, at least 68 high.
 */
@Composable
fun PlaceRow(
    title: String,
    icon: AkIcon,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    chevron: Boolean = false,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    val trail: (@Composable () -> Unit)? = if (chevron) {
        { AIcon(icon = AkIcon.ChevronRight, size = 16.dp, tint = Ak.colors.glyph) }
    } else {
        null
    }
    ARow(
        title = title,
        modifier = modifier.heightIn(min = AkSize.rowTwoLines),
        lead = ALead.Tile(icon = icon, tone = AkTone.Neutral),
        sub = subtitle,
        trailing = trail,
        onClick = onClick,
        onLongClick = onLongClick,
    )
}
