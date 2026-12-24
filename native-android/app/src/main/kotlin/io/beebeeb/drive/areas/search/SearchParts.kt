package io.beebeeb.drive.areas.search

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FilesService
import io.beebeeb.drive.core.FirstLoad
import io.beebeeb.drive.core.SearchFilter
import io.beebeeb.drive.kit.FileRow
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.listText
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.ABanner
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AChip
import io.beebeeb.kit.AList
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ARing
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.text.NumberFormat
import java.util.Locale

/** One search that has settled: the trimmed words and the filter. */
internal data class SearchAsk(val text: String, val filter: SearchFilter)

internal fun formatCount(value: Int): String = NumberFormat.getIntegerInstance(Locale.getDefault()).format(value)

/** The four filters under the field, in the drawn order. */
@Composable
internal fun SearchFilters(filter: SearchFilter, onPick: (SearchFilter) -> Unit) {
    val all = stringResource(R.string.search_all)
    val folders = stringResource(R.string.search_folders)
    val photos = stringResource(R.string.search_photos)
    val documents = stringResource(R.string.search_documents)
    AChip(label = all, onClick = { onPick(SearchFilter.All) }, on = filter == SearchFilter.All)
    AChip(label = folders, onClick = { onPick(SearchFilter.Folders) }, on = filter == SearchFilter.Folders)
    AChip(label = photos, onClick = { onPick(SearchFilter.Photos) }, on = filter == SearchFilter.Photos)
    AChip(label = documents, onClick = { onPick(SearchFilter.Documents) }, on = filter == SearchFilter.Documents)
}

/** One result: the name with the typed part marked, then where it is with its size and date or item count. */
@Composable
internal fun SearchResultRow(
    item: FileItem,
    mark: String,
    files: FilesService,
    selecting: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMore: (() -> Unit)?,
) {
    val rootName = stringResource(R.string.search_root_place)
    var above by remember(item.id) { mutableStateOf<List<FileItem>?>(null) }
    LaunchedEffect(item.id, item.parent) {
        above = try {
            files.path(item.id)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            null
        }
    }
    val place = above?.let { path ->
        if (path.isEmpty()) rootName else path.joinToString(" / ") { it.name }
    }
    val subtitle = place?.let { resultSubtitle(item, it) }
    val blocked = selecting && item.isBackupsRoot
    FileRow(
        item = item,
        files = files,
        modifier = if (blocked) Modifier.alpha(0.38f) else Modifier,
        mark = mark,
        subtitle = subtitle,
        selected = selected,
        selecting = selecting && !blocked,
        onClick = onClick,
        onLongClick = if (selecting || blocked) null else onLongClick,
        onMore = if (selecting) null else onMore,
    )
}

@Composable
private fun resultSubtitle(item: FileItem, place: String): String {
    val context = LocalContext.current
    val parts = mutableListOf(place)
    if (item.isFolder) {
        val count = item.itemCount
        if (count != null) parts.add(pluralStringResource(R.plurals.kit_items, count, formatCount(count)))
    } else {
        parts.add(formatSize(item.size))
        val stamp = item.modified
        if (stamp != null) parts.add(stamp.listText())
    }
    return parts.reduce { acc, part -> context.getString(R.string.kit_meta_dot, acc, part) }
}

/** DA-0802b: the neutral banner above the results while a first sign-in is still getting the list ready. */
@Composable
internal fun IncompleteBanner(load: FirstLoad) {
    ABanner(
        title = stringResource(R.string.search_incomplete_title),
        text = stringResource(R.string.search_incomplete_text, formatCount(load.done), formatCount(load.total)),
    )
}

@Composable
internal fun SearchLoading() {
    Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
        ARing(size = 24.dp)
    }
}

@Composable
internal fun SearchFailure(failure: Throwable, onRetry: () -> Unit) {
    val kind = (failure as? DriveError)?.kind
    val icon = when (kind) {
        DriveError.Kind.Locked -> AkIcon.Lock
        DriveError.Kind.Offline -> AkIcon.CloudOff
        else -> AkIcon.Warn
    }
    val title = when (kind) {
        DriveError.Kind.Locked -> stringResource(R.string.kit_locked)
        DriveError.Kind.Offline -> stringResource(R.string.kit_needs_connection)
        else -> stringResource(R.string.kit_could_not_load)
    }
    Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
        StatePage(
            icon = icon,
            title = title,
            text = failure.words ?: "",
        ) {
            StateButton(
                title = stringResource(R.string.kit_try_again),
                style = StateButtonStyle.Glass,
                onClick = onRetry,
            )
        }
    }
}

/** The next page of results: a ring while it comes, a word to try again when it failed. */
@Composable
internal fun SearchMoreRow(failed: Boolean, onRetry: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().heightIn(min = AkSize.touch).padding(vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (failed) {
            ABtn(
                label = stringResource(R.string.kit_try_again),
                onClick = onRetry,
                kind = ABtnKind.Text,
                size = ABtnSize.Medium,
            )
        } else {
            ARing(size = 20.dp)
        }
    }
}

/**
 * A line that TalkBack says by itself after a short pause. The node carries the words for a moment and then lets go
 * of them, so a later look with the finger does not find it again.
 */
@Composable
internal fun Announcement(words: String) {
    var ready by remember(words) { mutableStateOf(false) }
    LaunchedEffect(words) {
        ready = false
        if (words.isNotEmpty()) {
            delay(300)
            ready = true
            delay(1600)
            ready = false
        }
    }
    Box(
        Modifier.size(1.dp).clearAndSetSemantics {
            liveRegion = LiveRegionMode.Polite
            if (ready) contentDescription = words
        },
    )
}

/** Holding a recent search: the search as the head and one row, Remove. */
@Composable
internal fun SearchRecentSheet(term: String, onRemove: () -> Unit, onDismiss: () -> Unit) {
    ASheet(
        onDismiss = onDismiss,
        title = term,
        lead = ALead.Icon(AkIcon.Search),
    ) {
        AList {
            item {
                ARow(
                    title = stringResource(R.string.search_remove),
                    lead = ALead.Icon(AkIcon.Trash),
                    danger = true,
                    onClick = onRemove,
                )
            }
        }
    }
}
