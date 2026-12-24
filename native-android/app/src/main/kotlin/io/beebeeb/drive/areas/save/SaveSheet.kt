package io.beebeeb.drive.areas.save

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.DriveApp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ACut
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AHeading
import io.beebeeb.kit.AList
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import kotlinx.coroutines.CancellationException

/** One level of the folder path shown under the title. [id] null is Files itself. */
private data class SaveLevel(val id: FileID?, val name: String)

private sealed interface FolderLoad {
    data object Loading : FolderLoad
    data class Ready(val folders: List<SaveFolder>) : FolderLoad
    data object Failed : FolderLoad
}

/**
 * DA-0902: the choose-a-folder sheet. Full height, the list scrolls, the save button stays at the bottom.
 * Opens in the folder used last (or Files). No folder is marked.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SavePickerSheet(vm: SaveViewModel, onClose: () -> Unit) {
    val ui by vm.ui.collectAsState()
    val context = LocalContext.current
    val app = context.applicationContext as DriveApp
    val services = app.services
    val view = LocalView.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val root = remember { SaveLevel(null, context.getString(R.string.actions_files)) }
    val levels = remember { mutableStateListOf(root) }
    var hereLoad by remember { mutableStateOf<FolderLoad>(FolderLoad.Loading) }
    var reload by remember { mutableIntStateOf(0) }
    var recents by remember { mutableStateOf<List<FileItem>>(emptyList()) }
    var openedOnce by remember { mutableStateOf(false) }

    // Start in the folder used last, if it still exists and can be chosen.
    LaunchedEffect(Unit) {
        val last = SaveRecents.last(context)
        if (last != null) {
            val chain = runCatching { services.files.unlocking(null) { lastFolderChain(services.files, last) } }.getOrNull().orEmpty()
            if (chain.isNotEmpty() && chain.last().id == last) {
                levels.clear()
                levels.add(root)
                chain.forEach { levels.add(SaveLevel(it.id, it.name)) }
            }
        }
        openedOnce = true
    }

    val here = levels.last()
    // Folders of the folder we are in.
    LaunchedEffect(here.id, reload, openedOnce) {
        if (!openedOnce) return@LaunchedEffect
        hereLoad = FolderLoad.Loading
        hereLoad = try {
            FolderLoad.Ready(services.files.unlocking(here.id) { loadSaveFolders(services.files, here.id) })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            FolderLoad.Failed
        }
    }
    // Recent folders, by id, read once.
    LaunchedEffect(openedOnce) {
        if (!openedOnce) return@LaunchedEffect
        val ids = SaveRecents.recentIds(context)
        recents = ids.mapNotNull { id ->
            runCatching { services.files.unlocking(id) { services.files.item(id) } }.getOrNull()
        }.filter { choosable(it) }
    }

    fun openFolder(folder: SaveFolder) {
        levels.add(SaveLevel(folder.id, folder.name))
        view.announceForAccessibility(folder.name)
    }

    fun goUp() {
        if (levels.size > 1) levels.removeAt(levels.lastIndex) else onClose()
    }

    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = sheetState,
        containerColor = Ak.colors.sheet,
        contentColor = Ak.colors.ink,
        shape = RoundedCornerShape(topStart = AkSize.cornerSheet, topEnd = AkSize.cornerSheet),
        scrimColor = Ak.colors.scrim,
        tonalElevation = 0.dp,
        dragHandle = { SheetHandle() },
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
    ) {
        // Back goes up a folder first; at the top it closes. Swipe down and a tap outside close at once.
        BackHandler {
            if (levels.size > 1) goUp() else onClose()
        }
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight()
                .statusBarsPadding()
                .windowInsetsPadding(WindowInsets.navigationBars),
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 8.dp)) {
                Text(
                    stringResource(R.string.save_title),
                    style = Ak.type.sheet,
                    color = Ak.colors.ink,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    here.name,
                    style = Ak.type.sub,
                    color = Ak.colors.sub,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(bottom = 12.dp),
            ) {
                item(key = "items") { SharedRow(ui.items) }
                val shownRecents = recents.filter { it.id != here.id }
                if (shownRecents.isNotEmpty()) {
                    item(key = "h-recent") { AHeading(stringResource(R.string.save_recent)) }
                    items(shownRecents.size, key = { "r-" + shownRecents[it].id }) { i ->
                        val f = shownRecents[i]
                        FolderRow(f.name, f.itemCount, onClick = { openFolder(SaveFolder(f.id, f.name, f.itemCount)) })
                    }
                }
                item(key = "h-folders") {
                    AHeading(stringResource(R.string.save_folders), first = shownRecents.isEmpty())
                }
                if (levels.size > 1) {
                    item(key = "up") {
                        val label = stringResource(R.string.save_back)
                        AList {
                            item {
                                ARow(
                                    title = stringResource(R.string.actions_files),
                                    lead = ALead.Icon(AkIcon.ArrowUp),
                                    modifier = Modifier.clearAndSetSemantics {
                                        contentDescription = label
                                        role = Role.Button
                                        onClick { goUp(); true }
                                    },
                                    onClick = { goUp() },
                                )
                            }
                        }
                    }
                }
                when (val load = hereLoad) {
                    is FolderLoad.Loading -> item(key = "loading") { ASkeleton(rows = 5) }
                    is FolderLoad.Failed -> item(key = "failed") {
                        val title = stringResource(R.string.actions_could_not_load_folder)
                        StatePage(icon = AkIcon.Warn, title = title) {
                            ABtn(
                                label = stringResource(R.string.actions_try_again),
                                onClick = { reload++ },
                                full = true,
                            )
                        }
                    }
                    is FolderLoad.Ready -> {
                        if (load.folders.isEmpty()) {
                            item(key = "empty") {
                                Text(
                                    stringResource(R.string.save_no_folders),
                                    style = Ak.type.sub,
                                    color = Ak.colors.sub,
                                    modifier = Modifier.padding(horizontal = AkSize.gutter, vertical = 16.dp),
                                )
                            }
                        } else {
                            items(load.folders.size, key = { "f-" + load.folders[it].id }) { i ->
                                val f = load.folders[i]
                                FolderRow(f.name, f.count, onClick = { openFolder(f) })
                            }
                        }
                    }
                }
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AkSize.gutter, vertical = 12.dp),
            ) {
                ABtn(
                    label = stringResource(R.string.save_button, here.name),
                    onClick = { vm.save(here.id, here.name) },
                    enabled = !ui.busy,
                    full = true,
                )
            }
        }
    }

    ui.clash?.let { name ->
        ClashDialog(
            name = name,
            onCancel = { vm.cancelClash() },
            onKeepBoth = { vm.keepBoth() },
        )
    }
}

@Composable
private fun SheetHandle() {
    Box(Modifier.fillMaxWidth().height(28.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(width = 36.dp, height = 4.dp).background(Ak.colors.ink.copy(alpha = 0.2f), CircleShape))
    }
}

/** The shared items as one row (DA-0902): one item with its name and size, several as "3 items" and "12 MB". */
@Composable
private fun SharedRow(items: List<SharedItem>) {
    if (items.isEmpty()) return
    if (items.size == 1) {
        val one = items.first()
        AList {
            item {
                ARow(
                    title = one.name,
                    sub = one.size?.let { s -> formatSize(s) },
                    lead = ALead.Tile(one.symbol),
                    cut = ACut.Middle,
                )
            }
        }
    } else {
        val total = if (items.all { it.size != null }) formatSize(items.sumOf { it.size ?: 0L }) else null
        val same = items.map { it.symbol }.toSet()
        val tile = if (same.size == 1) items.first().symbol else AkIcon.File
        AList {
            item {
                ARow(
                    title = pluralStringResource(R.plurals.actions_items, items.size, items.size),
                    sub = total,
                    lead = ALead.Tile(tile),
                )
            }
        }
    }
}

@Composable
private fun FolderRow(name: String, count: Int?, onClick: () -> Unit) {
    val sub = count?.let { pluralStringResource(R.plurals.actions_items, it, it) }
    val desc = when {
        count == null -> stringResource(R.string.save_folder_a11y_plain, name)
        count == 1 -> stringResource(R.string.save_folder_a11y_one, name, count)
        else -> stringResource(R.string.save_folder_a11y_other, name, count)
    }
    AList {
        item {
            ARow(
                title = name,
                sub = sub,
                lead = ALead.Tile(AkIcon.Folder),
                modifier = Modifier.clearAndSetSemantics {
                    contentDescription = desc
                    role = Role.Button
                    onClick { onClick(); true }
                },
                onClick = onClick,
            )
        }
    }
}

@Composable
private fun ClashDialog(name: String, onCancel: () -> Unit, onKeepBoth: () -> Unit) {
    ADialog(
        title = stringResource(R.string.save_clash_title, name),
        onDismiss = onCancel,
        actions = listOf(
            ADialogAction(label = stringResource(R.string.actions_cancel), onClick = onCancel),
            ADialogAction(label = stringResource(R.string.actions_keep_both), onClick = onKeepBoth),
        ),
    )
}
