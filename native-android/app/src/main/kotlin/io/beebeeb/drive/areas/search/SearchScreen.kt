package io.beebeeb.drive.areas.search

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.beebeeb.drive.DriveApp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.SearchFilter
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.FileActionsSheet
import io.beebeeb.drive.kit.NameDialog
import io.beebeeb.drive.kit.opening
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.AHeading
import io.beebeeb.kit.AList
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ANote
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ARowLine
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASearchBar
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.LocalAScreenEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** DA-0801 to DA-0803: file and folder names searched on this phone, from the first letter. */
@Composable
fun SearchScreen(services: Services, router: Router) {
    val scope = rememberCoroutineScope()
    // The app's own scope: the action goes on when its sheet closes or the search page is left.
    val appScope = (LocalContext.current.applicationContext as DriveApp).scope
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val listState = rememberLazyListState()
    val recents by services.settings.recentSearches.collectAsState()
    val firstLoad by services.files.firstLoad.collectAsState()
    val online by services.system.online.collectAsState()

    var query by rememberSaveable { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(SearchFilter.All) }
    var shown by remember { mutableStateOf<SearchAsk?>(null) }
    var items by remember { mutableStateOf<List<FileItem>>(emptyList()) }
    var next by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf<Throwable?>(null) }
    var moreFailed by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var version by remember { mutableIntStateOf(0) }
    var selecting by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf<Set<FileID>>(emptySet()) }
    var openSheet by remember { mutableStateOf<FileItem?>(null) }
    var removeSheet by remember { mutableStateOf<String?>(null) }
    var renameItem by remember { mutableStateOf<FileItem?>(null) }
    var wasLoading by remember { mutableStateOf(false) }

    val keptText = stringResource(R.string.search_kept_on_phone)
    val errorText = stringResource(R.string.search_error)
    val movedText = stringResource(R.string.search_moved_trash)
    val duplicatedText = stringResource(R.string.search_duplicated)
    val moveTitle = stringResource(R.string.search_move_title)

    LaunchedEffect(services) {
        services.files.changes.collect { version++ }
    }
    LaunchedEffect(firstLoad) {
        val now = firstLoad != null
        if (wasLoading && !now) version++
        wasLoading = now
    }
    LaunchedEffect(online) {
        if (online && (failed as? DriveError)?.kind == DriveError.Kind.Offline) {
            failed = null
            version++
        }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { moving ->
            if (moving) keyboard?.hide()
        }
    }

    // The field settles after a pause; an empty field brings the recents back.
    LaunchedEffect(query) {
        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) delay(200)
        text = trimmed
        if (trimmed.isEmpty()) {
            filter = SearchFilter.All
            shown = null
            items = emptyList()
            next = null
            failed = null
            moreFailed = false
            selecting = false
            selection = emptySet()
        }
    }

    val askNow = SearchAsk(text, filter)

    // First page: kept on screen while the next ask loads, replaced when it arrives.
    LaunchedEffect(text, filter, version) {
        if (text.isEmpty()) return@LaunchedEffect
        val ask = SearchAsk(text, filter)
        val fresh = shown != ask
        if (fresh) {
            selecting = false
            selection = emptySet()
            moreFailed = false
            loadingMore = false
        }
        failed = null
        try {
            val page = services.files.search(ask.text, ask.filter, null)
            shown = ask
            items = page.items
            next = page.next
            moreFailed = false
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (fresh) {
                shown = ask
                items = emptyList()
                next = null
            }
            failed = t
        }
    }

    fun loadMore() {
        val cursor = next ?: return
        val ask = shown ?: return
        if (loadingMore) return
        loadingMore = true
        moreFailed = false
        scope.launch {
            try {
                val page = services.files.search(ask.text, ask.filter, cursor)
                if (shown == ask) {
                    items = items + page.items
                    next = page.next
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                if (shown == ask) moreFailed = true
            } finally {
                loadingMore = false
            }
        }
    }

    fun rememberSearch() {
        val term = query.trim()
        if (term.isEmpty()) return
        val others = services.settings.recentSearches.value.filterNot { it.equals(term, ignoreCase = true) }
        scope.launch { services.settings.setRecentSearches((listOf(term) + others).take(10)) }
    }

    fun forgetSearch(term: String) {
        val left = services.settings.recentSearches.value.filterNot { it == term }
        scope.launch { services.settings.setRecentSearches(left) }
    }

    fun endSelecting() {
        selecting = false
        selection = emptySet()
    }

    fun toggle(item: FileItem) {
        val id = item.id
        val left = if (id in selection) selection - id else selection + id
        selection = left
        if (left.isEmpty()) selecting = false
    }

    fun openResult(item: FileItem) {
        rememberSearch()
        if (item.isFolder) router.push(Route.Folder(item.id)) else router.present(opening(item, among = items))
    }

    val only: FileItem? = if (selection.size == 1) items.firstOrNull { it.id in selection } else null

    val bar: @Composable () -> Unit = {
        if (selecting) {
            SearchSelectBar(
                count = selection.size,
                canShare = selection.size == 1,
                single = only,
                onClose = { endSelecting() },
                onShare = { selection.singleOrNull()?.let { router.present(Route.Share(it)) } },
                onOffline = {
                    val ids = selection.toList()
                    appScope.launch(Dispatchers.Main) {
                        try {
                            ids.forEach { services.files.setOffline(it, true) }
                            endSelecting()
                            router.toast(keptText)
                        } catch (c: CancellationException) {
                            throw c
                        } catch (e: Throwable) {
                            router.toast(e.words ?: errorText)
                        }
                    }
                },
                onTrash = {
                    val ids = selection.toList()
                    appScope.launch(Dispatchers.Main) {
                        try {
                            services.files.trash(ids)
                            endSelecting()
                            router.toast(movedText, undo = {
                                appScope.launch(Dispatchers.Main) {
                                    try {
                                        services.files.restore(ids)
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (e: Throwable) {
                                        router.toast(e.words ?: errorText)
                                    }
                                }
                            })
                        } catch (c: CancellationException) {
                            throw c
                        } catch (e: Throwable) {
                            router.toast(e.words ?: errorText)
                        }
                    }
                },
                onDetails = { selection.singleOrNull()?.let { router.present(Route.Details(it)) } },
                onRename = { only?.let { renameItem = it } },
                onDuplicate = {
                    val target = only
                    if (target != null) {
                        appScope.launch(Dispatchers.Main) {
                            try {
                                services.files.duplicate(target.id)
                                endSelecting()
                                router.toast(duplicatedText)
                            } catch (c: CancellationException) {
                                throw c
                            } catch (e: Throwable) {
                                router.toast(e.words ?: errorText)
                            }
                        }
                    }
                },
                onMove = {
                    val ids = selection.toList()
                    scope.launch {
                        try {
                            val pick = router.pickFolder(moveTitle)
                            if (pick != null) {
                                appScope.launch(Dispatchers.Main) {
                                    try {
                                        services.files.move(ids, pick.id)
                                        endSelecting()
                                        router.toast(context.getString(R.string.actions_moved_to, pick.name))
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (e: Throwable) {
                                        router.toast(e.words ?: errorText)
                                    }
                                }
                            }
                        } catch (c: CancellationException) {
                            throw c
                        } catch (e: Throwable) {
                            router.toast(e.words ?: errorText)
                        }
                    }
                },
                onSelectAll = {
                    val ask = shown
                    if (ask != null) {
                        scope.launch {
                            try {
                                val ids = allSearchIDs(services.files, ask)
                                if (ids.isNotEmpty()) selection = ids
                            } catch (c: CancellationException) {
                                throw c
                            } catch (e: Throwable) {
                                router.toast(e.words ?: errorText)
                            }
                        }
                    }
                },
            )
        } else {
            ASearchBar(
                value = query,
                onValueChange = { query = it },
                onBack = { router.dismiss() },
                placeholder = stringResource(R.string.search_placeholder),
                chips = if (query.isNotEmpty()) ({ SearchFilters(filter) { filter = it } }) else null,
                scrolled = listState.firstVisibleItemIndex > 0,
            )
        }
    }

    val loading = text.isNotEmpty() && failed == null && (shown == null || (shown != askNow && items.isEmpty()))
    val showEmpty = failed == null && shown == askNow && items.isEmpty() && next == null && text.isNotEmpty()
    val banner = firstLoad?.takeIf { text.isNotEmpty() && failed == null && !loading }
    val countWords = if (text.isNotEmpty() && failed == null && shown == askNow && items.isNotEmpty() && !selecting) {
        pluralStringResource(R.plurals.search_results_count, items.size, formatCount(items.size))
    } else {
        ""
    }
    val emptyWords = if (showEmpty && !selecting) {
        stringResource(R.string.search_no_results, shown?.text ?: text) + ". " +
            stringResource(R.string.search_no_results_text)
    } else {
        ""
    }

    AScreen(modifier = Modifier.fillMaxSize(), bar = bar, scroll = null) {
        if (text.isEmpty()) {
            RecentsView(recents = recents, onPick = { query = it }, onHold = { removeSheet = it })
        } else {
            Box(Modifier.fillMaxSize()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
                ) {
                    if (banner != null) {
                        item(key = "banner") { IncompleteBanner(banner) }
                    }
                    when {
                        loading -> item(key = "loading") {
                            Box(
                                Modifier.fillParentMaxHeight().fillMaxWidth(),
                                contentAlignment = Alignment.Center,
                            ) { SearchLoading() }
                        }
                        failed != null -> item(key = "failed") {
                            val failure = failed
                            if (failure != null) {
                                Box(
                                    Modifier.fillParentMaxHeight().fillMaxWidth(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    SearchFailure(failure, onRetry = { failed = null; version++ })
                                }
                            }
                        }
                        showEmpty -> item(key = "empty") {
                            Box(
                                Modifier.fillParentMaxHeight().fillMaxWidth(),
                                contentAlignment = Alignment.Center,
                            ) {
                                AEmpty(
                                    icon = AkIcon.Search,
                                    title = stringResource(R.string.search_no_results, shown?.text ?: text),
                                    text = stringResource(R.string.search_no_results_text),
                                )
                            }
                        }
                        else -> {
                            itemsIndexed(items, key = { _, item -> item.id }) { index, item ->
                                ARowLine(line = index > 0) {
                                    SearchResultRow(
                                        item = item,
                                        mark = shown?.text ?: text,
                                        files = services.files,
                                        selecting = selecting,
                                        selected = item.id in selection,
                                        onClick = {
                                            if (selecting) {
                                                if (!item.isBackupsRoot) toggle(item)
                                            } else {
                                                openResult(item)
                                            }
                                        },
                                        onLongClick = {
                                            if (!item.isBackupsRoot) {
                                                keyboard?.hide()
                                                selecting = true
                                                selection = setOf(item.id)
                                            }
                                        },
                                        onMore = { openSheet = item },
                                    )
                                }
                            }
                            if (next != null) {
                                item(key = "more-$next") {
                                    LaunchedEffect(next, moreFailed) {
                                        if (!moreFailed) loadMore()
                                    }
                                    SearchMoreRow(failed = moreFailed, onRetry = {
                                        moreFailed = false
                                        loadMore()
                                    })
                                }
                            }
                        }
                    }
                }
                if (countWords.isNotEmpty()) {
                    Box(Modifier.align(Alignment.TopStart)) { Announcement(countWords) }
                }
                if (emptyWords.isNotEmpty()) {
                    Box(Modifier.align(Alignment.TopStart)) { Announcement(emptyWords) }
                }
            }
        }
    }

    openSheet?.let { item ->
        FileActionsSheet(
            item = item,
            services = services,
            router = router,
            onDismiss = { openSheet = null },
            onOpen = {
                openSheet = null
                openResult(item)
            },
        )
    }
    removeSheet?.let { term ->
        SearchRecentSheet(
            term = term,
            onRemove = {
                removeSheet = null
                forgetSearch(term)
            },
            onDismiss = { removeSheet = null },
        )
    }
    renameItem?.let { item ->
        NameDialog(
            title = stringResource(R.string.search_rename),
            action = stringResource(R.string.search_save),
            initial = item.name,
            folder = item.parent,
            isFolder = item.isFolder,
            original = item.name,
            transfers = services.transfers,
            onDismiss = { renameItem = null },
            onDone = {
                renameItem = null
                endSelecting()
            },
            contextItem = item,
            onSave = { name -> services.files.rename(item.id, name) },
        )
    }
}

/** DA-0801: recent searches on this phone, to hold for Remove, and the sentence about what search looks at. */
@Composable
private fun RecentsView(recents: List<String>, onPick: (String) -> Unit, onHold: (String) -> Unit) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
    ) {
        if (recents.isNotEmpty()) {
            item(key = "head") { AHeading(title = stringResource(R.string.search_recent), first = true) }
            item(key = "recents") {
                AList {
                    recents.forEach { term ->
                        item {
                            ARow(
                                title = term,
                                lead = ALead.Icon(AkIcon.Search),
                                onClick = { onPick(term) },
                                onLongClick = { onHold(term) },
                            )
                        }
                    }
                }
            }
        }
        item(key = "note") { ANote(text = stringResource(R.string.search_note)) }
    }
}
