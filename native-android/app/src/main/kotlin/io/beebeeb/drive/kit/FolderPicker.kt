package io.beebeeb.drive.kit

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileSort
import io.beebeeb.drive.core.FilesService
import io.beebeeb.drive.core.FolderPick
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.AList
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import kotlinx.coroutines.CancellationException

private data class Level(val id: FileID?, val name: String)

private sealed interface Folders {
    data object Loading : Folders
    data class Ready(val items: List<FileItem>) : Folders
    data object Failed : Folders
}

/**
 * DA-0409 and DA-0409b: the folder picker behind Move to. Starts in the folder of [from] (or Files), offers the
 * folders that can take items and New folder as the last row. "Already in <name>" and the off button show when
 * every item in [moving] is there already. Back goes up a folder first, then closes.
 */
@Composable
fun FolderPickerSheet(
    title: String,
    verb: String,
    moving: List<FileItem>,
    from: FileItem?,
    services: Services,
    onDismiss: () -> Unit,
    onPick: (FolderPick, String) -> Unit,
) {
    val files = services.files
    val rootName = stringResource(R.string.actions_files)
    val root = remember { Level(null, "") }
    var levels by remember { mutableStateOf(listOf(root.copy(name = rootName))) }
    var folders by remember { mutableStateOf<Folders>(Folders.Loading) }
    var reload by remember { mutableStateOf(0) }
    var making by remember { mutableStateOf(false) }
    var made by remember { mutableStateOf<FileItem?>(null) }
    val hidden = remember(moving) { moving.filter { it.isFolder }.map { it.id }.toSet() }

    LaunchedEffect(from?.parent) {
        val parent = from?.parent
        if (parent != null) {
            val parentName = try {
                files.unlocking(parent) { files.item(parent).name }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                rootName
            }
            levels = listOf(root.copy(name = rootName), Level(parent, parentName))
        }
    }

    val here = levels.last()
    val atRoot = here.id == null
    val hereName = if (atRoot) rootName else here.name

    LaunchedEffect(here.id, reload) {
        folders = Folders.Loading
        folders = try {
            Folders.Ready(files.unlocking(here.id) { loadFolders(files, here.id, hidden) })
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            Folders.Failed
        }
    }

    val allHere = moving.isNotEmpty() && moving.all { it.parent == here.id }

    ASheet(
        onDismiss = onDismiss,
        title = title,
        sub = hereName,
    ) {
        BackHandler(enabled = levels.size > 1) {
            levels = levels.dropLast(1)
        }
        when (val state = folders) {
            Folders.Loading -> ASkeleton(rows = 5)
            Folders.Failed -> {
                StatePage(
                    icon = AkIcon.Warn,
                    title = stringResource(R.string.actions_could_not_load_folder),
                    text = "",
                ) {
                    ABtn(
                        label = stringResource(R.string.actions_try_again),
                        onClick = { reload += 1 },
                        full = true,
                    )
                }
            }
            is Folders.Ready -> {
                AList {
                    if (!atRoot) {
                        item {
                            val parent = levels.dropLast(1).lastOrNull()
                            ARow(
                                title = parent?.let { if (it.id == null) rootName else it.name } ?: rootName,
                                lead = ALead.Icon(AkIcon.ArrowUp),
                                onClick = { levels = levels.dropLast(1) },
                            )
                        }
                    }
                    state.items.forEach { folder ->
                        item {
                            val count = folder.itemCount
                            ARow(
                                title = folder.name,
                                lead = ALead.Tile(AkIcon.Folder),
                                sub = if (count != null) pluralStringResource(R.plurals.actions_items, count, count) else null,
                                onClick = { levels = levels + Level(folder.id, folder.name) },
                            )
                        }
                    }
                    item {
                        ARow(
                            title = stringResource(R.string.actions_new_folder),
                            lead = ALead.Icon(AkIcon.FolderPlus),
                            onClick = { making = true },
                        )
                    }
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 12.dp)) {
            if (allHere) {
                Text(
                    text = stringResource(R.string.actions_already_in, hereName),
                    modifier = Modifier.padding(bottom = 8.dp),
                    style = Ak.type.sub,
                    color = Ak.colors.sub,
                )
            }
            ABtn(
                label = "$verb $hereName",
                onClick = { onPick(FolderPick(here.id, hereName), hereName) },
                enabled = !allHere,
                full = true,
            )
        }
    }

    if (making) {
        NameDialog(
            title = stringResource(R.string.actions_new_folder),
            action = stringResource(R.string.actions_create),
            initial = stringResource(R.string.actions_untitled_folder),
            folder = here.id,
            isFolder = true,
            transfers = services.transfers,
            onDismiss = { making = false },
            onDone = {
                making = false
                made?.let { levels = levels + Level(it.id, it.name) }
            },
            note = stringResource(R.string.actions_goes_into, hereName),
            onSave = { name ->
                made = files.newFolder(name, here.id)
            },
        )
    }
}

/** The folders a person may pick: folders only, not protected ones and not the folders being moved. */
private suspend fun loadFolders(files: FilesService, folder: FileID?, hidden: Set<FileID>): List<FileItem> {
    val found = mutableListOf<FileItem>()
    var cursor: String? = null
    var pages = 0
    do {
        val page = files.children(folder, FileSort.Name, after = cursor)
        val folders = page.items.filter { it.isFolder }
        found += folders.filter { one ->
            !one.readOnly && one.managedBy == null && !one.isBackupsRoot && one.id !in hidden
        }
        cursor = if (page.items.isEmpty()) null else page.next
        pages += 1
        // A page that mixes files and folders means this listing is the search-like sort: stop after folders.
        if (folders.size < page.items.size) cursor = null
    } while (cursor != null && pages < 30)
    return found
}
