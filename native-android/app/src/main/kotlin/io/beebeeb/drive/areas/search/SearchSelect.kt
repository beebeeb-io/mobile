package io.beebeeb.drive.areas.search

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FilesService
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.AMenuItem
import io.beebeeb.kit.ASelBar
import io.beebeeb.kit.AkIcon

/**
 * The bar that takes the place of the search field while results are chosen (DA-0403): Share, Offline and Trash; under
 * the three dots Move and Select all, and with one chosen also Details, Rename and Duplicate.
 */
@Composable
internal fun SearchSelectBar(
    count: Int,
    canShare: Boolean,
    single: FileItem?,
    onClose: () -> Unit,
    onShare: () -> Unit,
    onOffline: () -> Unit,
    onTrash: () -> Unit,
    onDetails: () -> Unit,
    onRename: () -> Unit,
    onDuplicate: () -> Unit,
    onMove: () -> Unit,
    onSelectAll: () -> Unit,
) {
    val share = stringResource(R.string.search_share)
    val offline = stringResource(R.string.search_offline)
    val trash = stringResource(R.string.search_trash)
    val details = stringResource(R.string.search_details)
    val rename = stringResource(R.string.search_rename)
    val duplicate = stringResource(R.string.search_duplicate)
    val move = stringResource(R.string.search_move_title)
    val selectAll = stringResource(R.string.search_select_all)
    val menu = buildList {
        if (single != null) {
            add(AMenuItem(label = details, icon = AkIcon.Info, onClick = onDetails))
            add(AMenuItem(label = rename, icon = AkIcon.Edit, onClick = onRename))
            add(AMenuItem(label = duplicate, icon = AkIcon.Copy, onClick = onDuplicate))
        }
        add(AMenuItem(label = move, icon = AkIcon.Move, onClick = onMove))
        add(AMenuItem(label = selectAll, icon = AkIcon.Select, onClick = onSelectAll))
    }
    ASelBar(
        count = count,
        onClose = onClose,
        actions = listOf(
            ABarAction(AkIcon.Share, share, enabled = canShare, onClick = onShare),
            ABarAction(AkIcon.DownloadCircle, offline, onClick = onOffline),
            ABarAction(AkIcon.Trash, trash, onClick = onTrash),
        ),
        menu = menu,
    )
}

/** Every result of the search across all its pages, except Backups, which cannot be chosen. */
internal suspend fun allSearchIDs(files: FilesService, ask: SearchAsk): Set<FileID> {
    val ids = linkedSetOf<FileID>()
    var after: String? = null
    var guard = 0
    while (guard++ < 10_000) {
        val page = files.search(ask.text, ask.filter, after)
        page.items.forEach { if (!it.isBackupsRoot) ids.add(it.id) }
        val next = page.next
        if (next == null || next == after) break
        after = next
    }
    return ids
}
