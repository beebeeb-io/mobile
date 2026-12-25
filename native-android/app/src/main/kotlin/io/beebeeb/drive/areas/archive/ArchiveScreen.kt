package io.beebeeb.drive.areas.archive

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.text.OpenElsewhereDialog
import io.beebeeb.drive.areas.viewer.mimeOf
import io.beebeeb.drive.areas.viewer.openWith
import io.beebeeb.drive.core.ArchiveEntry
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.FileActionsSheet
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.kit.AActions
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ARowLine
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.LocalAScreenEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale

/**
 * An archive to look into (DA-1515): the folders and files it holds, read from the archive on this phone,
 * with nothing unpacked or uploaded. Folders open and back goes up; files do nothing on a tap and have no
 * menu. Open in another app asks first, then decrypts a copy and hands it to Android's list of apps.
 */
@Composable
fun ArchiveScreen(
    item: FileItem,
    entries: List<ArchiveEntry>,
    services: Services,
    router: Router,
    onBack: () -> Unit = { router.dismiss() },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tree = remember(item.id, entries) { ArchiveTree(entries) }
    var at by remember(item.id) { mutableStateOf("") }
    val children = remember(tree, at) { tree.children(at) }
    val password = remember(entries) { entries.any { it.encrypted } }
    val fileCount = remember(entries) { entries.count { !it.isFolder && it.path.isNotBlank() } }
    val unpacked = remember(entries) { entries.filter { !it.isFolder }.sumOf { it.size } }
    var askOpen by remember(item.id) { mutableStateOf(false) }
    var busy by remember(item.id) { mutableStateOf(false) }
    var actions by remember(item.id) { mutableStateOf(false) }

    val goBack: () -> Unit = {
        if (at.isNotEmpty()) at = tree.parent(at) else onBack()
    }
    BackHandler(enabled = at.isNotEmpty()) { at = tree.parent(at) }

    AScreen(
        bar = {
            ABar(
                title = item.name,
                onBack = goBack,
                actions = listOf(
                    ABarAction(
                        icon = AkIcon.Share,
                        label = stringResource(R.string.archive_share),
                        onClick = { router.present(Route.Share(item.id)) },
                    ),
                    ABarAction(
                        icon = AkIcon.More,
                        label = stringResource(R.string.archive_more),
                        onClick = { actions = true },
                    ),
                ),
            )
        },
        bottom = {
            AActions {
                ABtn(
                    label = stringResource(R.string.archive_open_other),
                    onClick = { askOpen = true },
                    enabled = !busy,
                    busy = busy,
                    full = true,
                )
            }
        },
        scroll = null,
    ) {
        if (entries.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                AEmpty(
                    icon = AkIcon.Archive,
                    title = stringResource(R.string.archive_empty_title),
                    text = stringResource(R.string.archive_empty_text),
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
            ) {
                item(key = "header") {
                    ArchiveHeader(files = fileCount, bytes = unpacked, password = password)
                }
                itemsIndexed(children, key = { _, node -> node.path }) { index, node ->
                    ARowLine(line = true, edge = AkSize.textEdge) {
                        ArchiveRow(node = node, onOpen = { at = node.path })
                    }
                }
            }
        }
    }

    if (askOpen) {
        OpenElsewhereDialog(
            onDismiss = { askOpen = false },
            onOpen = {
                askOpen = false
                if (!busy) {
                    busy = true
                    scope.launch {
                        try {
                            openElsewhere(context, services, router, item)
                        } finally {
                            busy = false
                        }
                    }
                }
            },
        )
    }

    if (actions) {
        FileActionsSheet(
            item = item,
            services = services,
            router = router,
            onDismiss = { actions = false },
            scope = scope,
            onOpen = {},
        )
    }
}

@Composable
private fun ArchiveHeader(files: Int, bytes: Long, password: Boolean) {
    val c = Ak.colors
    val count = NumberFormat.getIntegerInstance(Locale.UK).format(files)
    val summary = pluralStringResource(R.plurals.archive_files, files, count, formatSize(bytes))
    val note = stringResource(
        if (password) R.string.archive_password_protected else R.string.archive_header_note,
    )
    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = c.ink)) { append(summary) }
            append(" ")
            append(note)
        },
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = AkSize.gutter, top = 8.dp, end = AkSize.gutter, bottom = 12.dp),
        style = Ak.type.sub,
        color = c.sub,
    )
}

@Composable
private fun ArchiveRow(node: ArchiveNode, onOpen: () -> Unit) {
    val sub = if (node.isFolder) {
        val count = node.itemCount
        pluralStringResource(R.plurals.kit_items, count, NumberFormat.getIntegerInstance(Locale.UK).format(count))
    } else {
        node.refused ?: formatSize(node.size)
    }
    ARow(
        title = node.name,
        lead = ALead.Tile(if (node.isFolder) AkIcon.Folder else archiveIcon(node.name)),
        sub = sub,
        onClick = if (node.isFolder) onOpen else null,
    )
}

/** Decrypts a copy of the archive and lets Android's chooser open it, read-only, through our FileProvider. */
private suspend fun openElsewhere(context: Context, services: Services, router: Router, item: FileItem) {
    val noApp = context.getString(R.string.document_no_app)
    val file = try {
        services.files.unlocking(item.id) { services.files.exportCopy(listOf(item.id), zip = false) }.firstOrNull()
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        null
    }
    if (file == null || !openWith(context, file, mimeOf(item.name))) {
        router.toast(noApp)
    }
}
