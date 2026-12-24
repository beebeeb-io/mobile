package io.beebeeb.drive.areas.files

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.DriveApp
import io.beebeeb.drive.R
import io.beebeeb.drive.account.FullStorageSheetHost
import io.beebeeb.drive.account.openPlanStopped
import io.beebeeb.drive.account.rememberPlanState
import io.beebeeb.drive.account.uploadsOff
import io.beebeeb.drive.core.AppTab
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FolderView
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.TrashSummary
import io.beebeeb.drive.core.UploadState
import io.beebeeb.drive.core.ViewMode
import io.beebeeb.drive.kit.BannerPage
import io.beebeeb.drive.kit.BannerStack
import io.beebeeb.drive.kit.FileActionsSheet
import io.beebeeb.drive.kit.NameDialog
import io.beebeeb.drive.kit.UploadBar
import io.beebeeb.drive.kit.opening
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.AFab
import io.beebeeb.kit.ANav
import io.beebeeb.kit.ANavItem
import io.beebeeb.kit.APullToRefresh
import io.beebeeb.kit.ARowLine
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.LocalAScreenEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.drive.areas.status.GettingReadyStrip
import io.beebeeb.drive.areas.status.NeedsConnection

private fun scrollFraction(state: LazyListState): Float {
    val info = state.layoutInfo
    val total = info.totalItemsCount
    val first = info.visibleItemsInfo.firstOrNull()?.index ?: return 0f
    return if (total <= 1) 0f else (first.toFloat() / (total - 1)).coerceIn(0f, 1f)
}

private fun scrollFraction(state: LazyGridState): Float {
    val info = state.layoutInfo
    val total = info.totalItemsCount
    val first = info.visibleItemsInfo.firstOrNull()?.index ?: return 0f
    return if (total <= 1) 0f else (first.toFloat() / (total - 1)).coerceIn(0f, 1f)
}

private fun readOnlyFolder(folder: FileID?, here: FileItem?): Boolean =
    folder != null && (here?.readOnly == true || here?.managedBy != null)

/**
 * DA-0401, DA-0403, DA-0420, DA-0420b, DA-0421, DA-1106, DA-0114: the Files tab (folder null) and every folder under it.
 * View and sort are remembered per folder through SettingsService.folderView.
 */
@Composable
fun FolderScreen(folder: FileID?, services: Services, router: Router) {
    val files = services.files
    val scope = rememberCoroutineScope()
    // The app's own scope: trash, move, duplicate and keep offline go on when the page closes.
    val appScope = (LocalContext.current.applicationContext as DriveApp).scope
    val context = LocalContext.current
    val viewMode by services.settings.viewMode.collectAsState()
    val online by services.system.online.collectAsState()
    val uploads by services.transfers.items.collectAsState()
    val clashes by services.transfers.conflicts.collectAsState()
    val uploadBar = uploads.any { it.state !is UploadState.Done } || clashes.isNotEmpty()

    var chosen by remember(folder) { mutableStateOf<FolderView?>(null) }
    val current = chosen ?: services.settings.folderView(folder) ?: FolderView(mode = viewMode)
    var items by remember(folder) { mutableStateOf<List<FileItem>?>(null) }
    var here by remember(folder) { mutableStateOf<FileItem?>(null) }
    var trash by remember(folder) { mutableStateOf<TrashSummary?>(null) }
    var failure by remember(folder) { mutableStateOf<Throwable?>(null) }
    var version by remember(folder) { mutableIntStateOf(0) }
    var attempt by remember(folder) { mutableIntStateOf(0) }
    var refreshing by remember(folder) { mutableStateOf(false) }
    var selecting by remember(folder) { mutableStateOf(false) }
    var selection by remember(folder) { mutableStateOf<Set<FileID>>(emptySet()) }
    var actionItem by remember(folder) { mutableStateOf<FileItem?>(null) }
    var needs by remember(folder) { mutableStateOf<FileItem?>(null) }
    var renaming by remember(folder) { mutableStateOf<FileItem?>(null) }
    var menuOpen by remember(folder) { mutableStateOf(false) }
    var handleHold by remember(folder) { mutableStateOf(false) }
    val selectAllJob = remember(folder) { arrayOfNulls<Job>(1) }
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()

    val errorText = stringResource(R.string.files_error)
    val couldNotKeep = stringResource(R.string.files_could_not_keep)
    val keptPhone = stringResource(R.string.files_kept_phone)
    val couldNotTrash = stringResource(R.string.actions_could_not_trash)
    val couldNotRestore = stringResource(R.string.actions_could_not_restore)
    val movedTrash = stringResource(R.string.actions_moved_trash)
    val moveTo = stringResource(R.string.actions_move_to)
    val couldNotMove = stringResource(R.string.actions_could_not_move)
    val couldNotCopy = stringResource(R.string.actions_could_not_copy)
    val duplicatedText = stringResource(R.string.actions_duplicated)
    val addLabel = stringResource(R.string.files_add)
    val backupsSub = stringResource(R.string.files_backups_sub)

    suspend fun act(failText: String, block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (c: CancellationException) {
        throw c
    } catch (e: DriveError) {
        router.toast(e.text)
        false
    } catch (_: Exception) {
        router.toast(failText)
        false
    }

    fun applyView(next: FolderView) {
        chosen = next
        services.settings.setFolderView(folder, next)
    }

    fun stopSelecting() {
        selectAllJob[0]?.cancel()
        selectAllJob[0] = null
        selecting = false
        selection = emptySet()
    }

    fun canSelect(item: FileItem): Boolean =
        !readOnlyFolder(folder, here) && !item.isBackupsRoot && !item.readOnly && item.managedBy == null

    fun startSelect(item: FileItem) {
        if (!canSelect(item)) return
        selectAllJob[0]?.cancel()
        selection = setOf(item.id)
        selecting = true
    }

    fun toggle(id: FileID) {
        val next = if (id in selection) selection - id else selection + id
        if (next.isEmpty()) stopSelecting() else {
            selection = next
            selecting = true
        }
    }

    fun openItem(item: FileItem) {
        if (selecting) {
            if (canSelect(item)) toggle(item.id)
            return
        }
        scope.launch {
            if (item.isBackupsRoot) {
                act(errorText) {
                    if (item.locked && !files.unlock(item.id)) return@act
                    router.push(Route.Backups)
                }
                return@launch
            }
            if (item.isFolder) {
                router.push(Route.Folder(item.id))
                return@launch
            }
            if (!online && item.offline !is OfflineState.Ready) {
                needs = item
                return@launch
            }
            act(errorText) {
                if (item.locked && !files.unlock(item.id)) return@act
                router.present(opening(item, items.orEmpty()))
            }
        }
    }

    fun selectAll() {
        selectAllJob[0]?.cancel()
        val sort = current.sort
        val reversed = current.reversed
        val foldersFirst = current.foldersFirst
        selectAllJob[0] = scope.launch {
            act(errorText) {
                val ids = linkedSetOf<FileID>()
                var after: String? = null
                var guard = 0
                while (guard++ < 10_000) {
                    val page = files.unlocking(folder) {
                        files.children(of = folder, sort = sort, reversed = reversed, foldersFirst = foldersFirst, after = after)
                    }
                    page.items.forEach { item ->
                        if (!item.isBackupsRoot && !item.readOnly && item.managedBy == null) ids.add(item.id)
                    }
                    after = page.next?.takeIf { it != after } ?: break
                }
                if (selecting) {
                    if (ids.isEmpty()) stopSelecting() else selection = ids
                }
            }
        }
    }

    val doRefresh: () -> Unit = {
        scope.launch {
            refreshing = true
            act(errorText) { files.refresh(folder) }
            version += 1
            delay(500)
            refreshing = false
        }
    }

    // DA-0420b: the whole list arrives in one scroll, page after page, sorted the same way.
    LaunchedEffect(folder, current.sort, current.reversed, current.foldersFirst, version, attempt) {
        try {
            if (folder != null) here = files.unlocking(folder) { files.item(folder) }
            val page = files.unlocking(folder) {
                files.children(
                    of = folder, sort = current.sort, reversed = current.reversed,
                    foldersFirst = current.foldersFirst, after = null,
                )
            }
            val all = ArrayList<FileItem>(page.items)
            val seen = HashSet<FileID>(all.map { it.id })
            items = all.toList()
            var after = page.next
            var guard = 0
            while (after != null && guard++ < 10_000) {
                val cursor = after
                val more = files.unlocking(folder) {
                    files.children(
                        of = folder, sort = current.sort, reversed = current.reversed,
                        foldersFirst = current.foldersFirst, after = cursor,
                    )
                }
                more.items.forEach { if (seen.add(it.id)) all.add(it) }
                after = more.next?.takeIf { it != cursor }
                items = all.toList()
            }
            if (folder == null) {
                trash = try {
                    files.trashSummary()
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Exception) {
                    trash
                }
            }
            failure = null
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (items == null || (t as? DriveError)?.kind == DriveError.Kind.Locked) failure = t
            else router.toast(t.words ?: errorText)
        }
    }

    LaunchedEffect(folder) {
        files.changes.collect { version += 1 }
    }

    val allItems = items.orEmpty()
    val backups = allItems.firstOrNull { it.isBackupsRoot }
    val rowItems = allItems.filter { !it.isBackupsRoot }
    val readOnlyFolder = readOnlyFolder(folder, here)
    val bare = items != null && rowItems.isEmpty()
    val showTrash = folder == null && !selecting && (trash?.count ?: 0) > 0
    val showTools = items != null && !bare && failure == null
    val showFab = !selecting && failure == null && items != null && !bare && !readOnlyFolder

    LaunchedEffect(selecting, bare) {
        if (selecting || bare) menuOpen = false
    }
    LaunchedEffect(items, selecting) {
        if (selecting && items != null && selection.none { id -> allItems.any { it.id == id } }) stopSelecting()
    }

    val picked = allItems.filter { it.id in selection }
    val single = if (picked.size == 1) picked.single() else null
    val footerText = if (selecting) {
        stringResource(R.string.files_selected_of, formatCount(picked.size), formatCount(rowItems.size))
    } else {
        countedItems(rowItems.size)
    }

    val scrolling = if (current.mode == ViewMode.Grid) gridState.isScrollInProgress else listState.isScrollInProgress
    val longList = allItems.size > 40
    LaunchedEffect(scrolling, longList) {
        if (longList && scrolling) handleHold = true
        else if (handleHold) {
            delay(1000)
            handleHold = false
        }
    }
    val handleShown = longList && (scrolling || handleHold) && failure == null
    val listFraction by remember { derivedStateOf { scrollFraction(listState) } }
    val gridFraction by remember { derivedStateOf { scrollFraction(gridState) } }
    val scrolled by remember(current.mode) {
        derivedStateOf {
            if (current.mode == ViewMode.Grid) {
                gridState.firstVisibleItemIndex > 0 || gridState.firstVisibleItemScrollOffset > 0
            } else {
                listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0
            }
        }
    }

    val needsNow = needs
    if (needsNow != null) {
        NeedsConnection(
            item = needsNow,
            services = services,
            onBack = { needs = null },
            onOpen = {
                needs = null
                scope.launch {
                    act(errorText) {
                        if (needsNow.locked && !files.unlock(needsNow.id)) return@act
                        router.present(opening(needsNow, items.orEmpty()))
                    }
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        return
    }

    val bar: @Composable () -> Unit = {
        if (selecting) {
            FilesSelectBar(
                count = picked.size,
                single = single,
                canShare = picked.isNotEmpty() && picked.none { it.isFolder },
                scrolled = scrolled,
                onClose = { stopSelecting() },
                onShare = {
                    val ids = picked.map { it.id }
                    if (ids.isNotEmpty()) {
                        stopSelecting()
                        router.present(Route.Share(ids))
                    }
                },
                onOffline = {
                    val ids = picked.map { it.id }
                    if (ids.isNotEmpty()) {
                        stopSelecting()
                        appScope.launch(Dispatchers.Main) {
                            if (act(couldNotKeep) { ids.forEach { files.setOffline(it, true) } }) router.toast(keptPhone)
                        }
                    }
                },
                onTrash = {
                    val ids = picked.map { it.id }
                    if (ids.isNotEmpty()) {
                        stopSelecting()
                        appScope.launch(Dispatchers.Main) {
                            if (act(couldNotTrash) { files.trash(ids) }) {
                                router.toast(
                                    movedTrash,
                                    undo = {
                                        appScope.launch(Dispatchers.Main) {
                                            try {
                                                files.restore(ids)
                                            } catch (c: CancellationException) {
                                                throw c
                                            } catch (e: Exception) {
                                                router.toast(e.words ?: couldNotRestore)
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                },
                onMove = {
                    val ids = picked.map { it.id }
                    if (ids.isNotEmpty()) {
                        scope.launch {
                            val pick = try {
                                router.pickFolder(moveTo)
                            } catch (c: CancellationException) {
                                throw c
                            } catch (_: Exception) {
                                null
                            }
                            if (pick != null) {
                                appScope.launch(Dispatchers.Main) {
                                    if (act(couldNotMove) { files.move(ids, pick.id) }) {
                                        stopSelecting()
                                        router.toast(context.getString(R.string.actions_moved_to, pick.name))
                                    }
                                }
                            }
                        }
                    }
                },
                onSelectAll = { selectAll() },
                onDetails = {
                    single?.let {
                        stopSelecting()
                        router.present(Route.Details(it.id))
                    }
                },
                onRename = {
                    single?.let {
                        stopSelecting()
                        renaming = it
                    }
                },
                onDuplicate = {
                    single?.let { one ->
                        stopSelecting()
                        appScope.launch(Dispatchers.Main) {
                            if (act(couldNotCopy) { files.duplicate(one.id) }) router.toast(duplicatedText)
                        }
                    }
                },
            )
        } else {
            val actions = buildList {
                if (showTools) {
                    add(
                        ABarAction(
                            icon = if (current.mode == ViewMode.Grid) AkIcon.List else AkIcon.Grid,
                            label = stringResource(
                                if (current.mode == ViewMode.Grid) R.string.files_list_view else R.string.files_grid_view,
                            ),
                        ) {
                            applyView(current.copy(mode = if (current.mode == ViewMode.Grid) ViewMode.List else ViewMode.Grid))
                        },
                    )
                    add(ABarAction(AkIcon.Sort, stringResource(R.string.files_sort)) { menuOpen = true })
                }
                add(ABarAction(AkIcon.Search, stringResource(R.string.files_search)) { router.setTab(AppTab.Search) })
            }
            ABar(
                root = folder == null,
                title = if (folder == null) stringResource(R.string.files_title) else here?.name.orEmpty(),
                onBack = if (folder != null) ({ router.dismiss() }) else null,
                actions = actions,
                scrolled = scrolled,
            )
        }
    }

    val plan by services.plan.collectAsState()
    val planState = rememberPlanState()
    val openAdd = {
        if (plan?.mayUpload == false || plan?.readOnly == true || planState?.uploadsOff() == true) {
            router.openPlanStopped(planState)
        } else {
            router.present(Route.AddMenu(folder))
        }
    }
    val navSlot: (@Composable () -> Unit)? = if (folder == null) {
        {
            Column {
                UploadBar(
                    services = services,
                    router = router,
                    modifier = Modifier.padding(start = AkSize.gutter, end = AkSize.gutter, bottom = 8.dp),
                )
                ANav(
                    items = listOf(
                        ANavItem(AkIcon.Folder, stringResource(R.string.files_title), selected = true) { router.setTab(AppTab.Files) },
                        ANavItem(AkIcon.People, stringResource(R.string.files_tab_shared), selected = false) { router.setTab(AppTab.Shared) },
                        ANavItem(AkIcon.Photo, stringResource(R.string.photos_title), selected = false) { router.setTab(AppTab.Photos) },
                        ANavItem(AkIcon.Gear, stringResource(R.string.files_tab_settings), selected = false) { router.setTab(AppTab.Settings) },
                    ),
                    add = if (showFab) ABarAction(AkIcon.Plus, addLabel, onClick = openAdd) else null,
                )
            }
        }
    } else {
        null
    }
    val fabSlot: (@Composable () -> Unit)? = when {
        folder != null && uploadBar -> {
            {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = AkSize.gutter),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    UploadBar(services = services, router = router, modifier = Modifier.weight(1f))
                    if (showFab) AFab(icon = AkIcon.Plus, label = addLabel, onClick = openAdd)
                }
            }
        }
        folder != null && showFab -> {
            { AFab(icon = AkIcon.Plus, label = addLabel, onClick = openAdd) }
        }
        else -> null
    }

    AScreen(modifier = Modifier.fillMaxSize(), bar = bar, nav = navSlot, fab = fabSlot, scroll = null) {
        val listBottom = LocalAScreenEnd.current + if (folder == null && uploadBar) 72.dp else 0.dp
        Box(Modifier.fillMaxSize()) {
            val fail = failure
            val b = backups
            val trashRow: @Composable (Boolean) -> Unit = { line ->
                val t = trash
                if (showTrash && t != null) FilesTrashRow(t, line, onClick = { router.push(Route.Trash) })
            }
            when {
                fail != null -> FilesFailure(
                    locked = (fail as? DriveError)?.kind == DriveError.Kind.Locked,
                    message = fail.words,
                    onUnlock = {
                        scope.launch {
                            act(errorText) {
                                val unlocked = folder != null && files.unlock(folder)
                                if (unlocked) {
                                    failure = null
                                    attempt += 1
                                }
                            }
                        }
                    },
                    onRetry = {
                        failure = null
                        attempt += 1
                    },
                )

                items == null -> ASkeleton(rows = 6, modifier = Modifier.fillMaxWidth())

                bare -> FilesEmpty(
                    readOnly = readOnlyFolder,
                    banner = if (folder == null) {
                        { BannerStack(page = BannerPage.List, services = services, router = router) }
                    } else null,
                    backups = if (b != null) {
                        {
                            ARowLine(line = false, edge = AkSize.textEdge) {
                                FilesListRow(
                                    b, files, online, selecting, b.id in selection, canSelect(b), backupsSub, uploads,
                                    onOpen = { openItem(b) }, onStartSelect = { startSelect(b) }, onMore = { actionItem = b },
                                    onConflict = { router.present(Route.Conflict(it)) },
                                )
                            }
                        }
                    } else null,
                    trash = if (showTrash && trash != null) ({ trashRow(false) }) else null,
                    onAdd = openAdd,
                )

                current.mode == ViewMode.Grid -> BoxWithConstraints(Modifier.fillMaxSize()) {
                    val cols = when {
                        maxWidth >= 840.dp -> 7
                        maxWidth >= 600.dp -> 5
                        maxWidth >= 480.dp -> 4
                        else -> 3
                    }
                    APullToRefresh(refreshing = refreshing, onRefresh = doRefresh, modifier = Modifier.fillMaxSize()) {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(cols),
                            state = gridState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = listBottom),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            if (folder == null) {
                                item(key = "banners", span = { GridItemSpan(maxLineSpan) }) {
                                    BannerStack(page = BannerPage.List, services = services, router = router)
                                }
                                item(key = "ready", span = { GridItemSpan(maxLineSpan) }) {
                                    GettingReadyStrip(services, router)
                                }
                            }
                            if (b != null) {
                                item(key = "backups") {
                                    FileGridTile(
                                        b, files, selecting, b.id in selection, canSelect(b),
                                        onOpen = { openItem(b) }, onStartSelect = { startSelect(b) }, onMore = { actionItem = b },
                                    )
                                }
                            }
                            items(rowItems, key = { it.id }) { item ->
                                FileGridTile(
                                    item, files, selecting, item.id in selection, canSelect(item),
                                    onOpen = { openItem(item) }, onStartSelect = { startSelect(item) }, onMore = { actionItem = item },
                                )
                            }
                            if (folder != null && rowItems.isNotEmpty()) {
                                item(key = "count", span = { GridItemSpan(maxLineSpan) }) { FilesCountFooter(footerText) }
                            }
                            if (showTrash) {
                                item(key = "trash", span = { GridItemSpan(maxLineSpan) }) { trashRow(rowItems.isNotEmpty() || b != null) }
                            }
                        }
                    }
                    FastScrollHandle(
                        visible = handleShown,
                        fraction = gridFraction,
                        onFraction = { f ->
                            handleHold = true
                            val total = allItems.size
                            if (total > 1) {
                                val index = ((total - 1) * f).roundToInt().coerceIn(0, total - 1)
                                scope.launch { gridState.scrollToItem(index) }
                            }
                        },
                        modifier = Modifier.align(Alignment.TopEnd),
                    )
                }

                else -> Box(Modifier.fillMaxSize()) {
                    APullToRefresh(refreshing = refreshing, onRefresh = doRefresh, modifier = Modifier.fillMaxSize()) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = listBottom),
                        ) {
                            if (folder == null) {
                                item(key = "banners") { BannerStack(page = BannerPage.List, services = services, router = router) }
                                item(key = "ready") { GettingReadyStrip(services, router) }
                            }
                            if (b != null) {
                                item(key = "backups") {
                                    ARowLine(line = false, edge = AkSize.textEdge) {
                                        FilesListRow(
                                            b, files, online, selecting, b.id in selection, canSelect(b), backupsSub, uploads,
                                            onOpen = { openItem(b) }, onStartSelect = { startSelect(b) }, onMore = { actionItem = b },
                                            onConflict = { router.present(Route.Conflict(it)) },
                                        )
                                    }
                                }
                            }
                            itemsIndexed(rowItems, key = { _, item -> item.id }) { index, item ->
                                ARowLine(line = index > 0 || b != null, edge = AkSize.textEdge) {
                                    FilesListRow(
                                        item, files, online, selecting, item.id in selection, canSelect(item), null, uploads,
                                        onOpen = { openItem(item) }, onStartSelect = { startSelect(item) }, onMore = { actionItem = item },
                                        onConflict = { router.present(Route.Conflict(it)) },
                                    )
                                }
                            }
                            if (folder != null && rowItems.isNotEmpty()) {
                                item(key = "count") { FilesCountFooter(footerText) }
                            }
                            if (showTrash) {
                                item(key = "trash") { trashRow(rowItems.isNotEmpty() || b != null) }
                            }
                        }
                    }
                    FastScrollHandle(
                        visible = handleShown,
                        fraction = listFraction,
                        onFraction = { f ->
                            handleHold = true
                            val total = allItems.size
                            if (total > 1) {
                                val index = ((total - 1) * f).roundToInt().coerceIn(0, total - 1)
                                scope.launch { listState.scrollToItem(index) }
                            }
                        },
                        modifier = Modifier.align(Alignment.TopEnd),
                    )
                }
            }
            SortMenuAnchor(
                open = menuOpen,
                view = current,
                onPick = { applyView(it) },
                onDismiss = { menuOpen = false },
                modifier = Modifier.align(Alignment.TopEnd).fillMaxWidth().height(0.dp),
            )
        }
    }

    val renameTarget = renaming
    if (renameTarget != null) {
        NameDialog(
            title = stringResource(R.string.files_rename),
            action = stringResource(R.string.actions_save),
            initial = renameTarget.name,
            folder = renameTarget.parent,
            isFolder = renameTarget.isFolder,
            transfers = services.transfers,
            onDismiss = { renaming = null },
            original = renameTarget.name,
            contextItem = renameTarget,
            onSave = { name -> files.rename(renameTarget.id, name) },
        )
    }
    val sheetItem = actionItem
    if (sheetItem != null) {
        FileActionsSheet(item = sheetItem, services = services, router = router, onDismiss = { actionItem = null })
    }
    FullStorageSheetHost(services = services, router = router)
}
