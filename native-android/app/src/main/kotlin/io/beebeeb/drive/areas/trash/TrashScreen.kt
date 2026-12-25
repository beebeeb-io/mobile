package io.beebeeb.drive.areas.trash

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.account.AccountClient
import io.beebeeb.drive.DriveApp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.TrashProgress
import io.beebeeb.drive.core.TrashSummary
import io.beebeeb.drive.kit.FileRow
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.words
import io.beebeeb.drive.live.files.ConfirmationTokens
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AProgress
import io.beebeeb.kit.ARowLine
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASelBar
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.ATextAction
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.LocalAScreenEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch

/**
 * DA-0117, DA-0747 to DA-0749b. Back first ends selection. Restoring puts an item back where it came from; deleting
 * for good asks for the authenticator code and carries on when the screen is left.
 */
@Composable
fun TrashScreen(services: Services, router: Router, modifier: Modifier = Modifier, account: AccountClient? = null) {
    val files = services.files
    val app = LocalContext.current.applicationContext as DriveApp
    val scope = app.scope
    val emptying by files.emptying.collectAsState()

    var items by remember { mutableStateOf<List<FileItem>?>(null) }
    var next by remember { mutableStateOf<String?>(null) }
    var loadingMore by remember { mutableStateOf(false) }
    var moreFailed by remember { mutableStateOf(false) }
    var summary by remember { mutableStateOf<TrashSummary?>(null) }
    var failure by remember { mutableStateOf<Throwable?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var origins by remember { mutableStateOf<Map<FileID, String>>(emptyMap()) }
    var selection by remember { mutableStateOf<Set<FileID>>(emptySet()) }
    var sheetItem by remember { mutableStateOf<FileItem?>(null) }
    var confirm by remember { mutableStateOf<TrashConfirm?>(null) }
    var busy by remember { mutableStateOf(false) }
    // The work goes on after leaving; a next question can only be asked while the screen is there.
    val here = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    DisposableEffect(here) { onDispose { here.set(false) } }
    var wasEmptying by remember { mutableStateOf(false) }

    val titleText = stringResource(R.string.trash_title); val emptyAction = stringResource(R.string.trash_empty_action)
    val emptyTitle = stringResource(R.string.trash_empty_title); val emptyBody = stringResource(R.string.trash_empty_text)
    val restoreText = stringResource(R.string.trash_restore); val deleteText = stringResource(R.string.trash_delete_forever)
    val restoredText = stringResource(R.string.trash_restored); val couldNotRestoreText = stringResource(R.string.trash_could_not_restore)
    val emptiedText = stringResource(R.string.trash_emptied); val couldNotEmptyText = stringResource(R.string.trash_could_not_empty)
    val couldNotDeleteText = stringResource(R.string.trash_could_not_delete); val couldNotLoadText = stringResource(R.string.trash_could_not_load)
    val tryAgainText = stringResource(R.string.trash_try_again)

    suspend fun load(): Throwable? {
        return try {
            val page = files.trashed(after = null)
            val fresh = page.items
            val known = origins.toMutableMap()
            for (item in fresh) {
                val parent = item.parent ?: continue
                if (parent !in known) {
                    try {
                        known[parent] = files.item(parent).name
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Throwable) {
                    }
                }
            }
            origins = known
            items = fresh
            next = page.next
            summary = try {
                files.trashSummary()
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                summary
            }
            selection = selection.intersect(fresh.map { it.id }.toSet())
            moreFailed = false
            failure = null
            null
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            t
        }
    }

    LaunchedEffect(files, attempt) {
        launch { files.changes.conflate().collect { load() } }
        val error = load()
        if (error != null && items == null) failure = error
    }

    LaunchedEffect(emptying) {
        val now = emptying
        if (now != null) {
            wasEmptying = true
            selection = emptySet()
            load()
        } else if (wasEmptying) {
            wasEmptying = false
            load()
        }
    }

    fun toggle(id: FileID) {
        selection = if (id in selection) selection - id else selection + id
    }

    fun restoreIds(ids: List<FileID>) {
        if (busy || ids.isEmpty()) return
        busy = true
        scope.launch(Dispatchers.Main) {
            try {
                files.restore(ids)
                selection = emptySet()
                router.toast(restoredText)
                load()
            } catch (c: CancellationException) {
                busy = false
                throw c
            } catch (_: Throwable) {
                router.toast(couldNotRestoreText)
            }
            busy = false
        }
    }

    fun openDetails(item: FileItem) {
        scope.launch(Dispatchers.Main) {
            val ok = if (!item.locked) {
                true
            } else {
                try {
                    files.unlock(item.id)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    false
                }
            }
            if (ok) router.present(Route.Details(item.id))
        }
    }

    fun askDelete(ids: List<FileID>) {
        val chosen = items.orEmpty().filter { it.id in ids }
        if (chosen.isEmpty()) return
        confirm = TrashConfirm(ids = chosen.map { it.id }, count = chosen.size, bytes = chosen.sumOf { it.size }, empty = false)
    }

    fun askEmpty() {
        val list = items.orEmpty()
        confirm = TrashConfirm(emptyList(), summary?.count ?: list.size, summary?.bytes ?: list.sumOf { it.size }, true)
    }

    fun act(chosen: TrashConfirm) {
        confirm = null
        scope.launch(Dispatchers.Main) {
            try {
                if (chosen.empty) {
                    files.emptyTrash()
                    load()
                    router.toast(emptiedText)
                } else {
                    // One proof deletes at most TrashProgress.part items; the rest asks again.
                    val rest = chosen.ids.drop(TrashProgress.part)
                    val restBytes = items.orEmpty().filter { it.id in rest }.sumOf { it.size }
                    files.deleteForever(chosen.ids.take(TrashProgress.part))
                    selection = emptySet()
                    load()
                    if (rest.isNotEmpty()) confirm = chosen.copy(ids = rest, count = rest.size, bytes = restBytes)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                load()
                if (here.get() && chosen.empty && account != null && (t as? DriveError)?.code == "confirmation_required") {
                    // More than one batch: what is left needs its own proof.
                    confirm = TrashConfirm(emptyList(), summary?.count ?: chosen.count, summary?.bytes ?: chosen.bytes, true)
                } else {
                    router.toast(t.words ?: if (chosen.empty) couldNotEmptyText else couldNotDeleteText)
                }
            }
        }
    }

    fun loadMore() {
        val cursor = next ?: return
        if (loadingMore) return
        loadingMore = true
        scope.launch(Dispatchers.Main) {
            try {
                val page = files.trashed(after = cursor)
                val known = origins.toMutableMap()
                for (item in page.items) {
                    val parent = item.parent ?: continue
                    if (parent !in known) {
                        try {
                            known[parent] = files.item(parent).name
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Throwable) {
                        }
                    }
                }
                origins = known
                items = items.orEmpty() + page.items
                next = page.next
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                moreFailed = true
            }
            loadingMore = false
        }
    }

    val list = items
    if (list == null) {
        val err = failure
        if (err != null) {
            AScreen(modifier = modifier, bar = { ABar(title = titleText, onBack = { router.dismiss() }) }) {
                StatePage(
                    icon = AkIcon.Warn,
                    title = couldNotLoadText,
                    text = err.words ?: "",
                    actions = {
                        StateButton(
                            title = tryAgainText,
                            style = StateButtonStyle.Plain,
                            onClick = {
                                failure = null
                                attempt++
                            },
                        )
                    },
                )
            }
        } else {
            AScreen(modifier = modifier, scroll = null, bar = { ABar(title = titleText, onBack = { router.dismiss() }) }) {
                ASkeleton(6)
            }
        }
        return
    }

    val active = emptying
    if (list.isEmpty() && active == null) {
        AScreen(modifier = modifier, bar = { ABar(title = titleText, onBack = { router.dismiss() }) }) {
            StatePage(icon = AkIcon.Trash, title = emptyTitle, text = emptyBody)
        }
        return
    }

    val selecting = selection.isNotEmpty() && active == null
    val sum = summary
    val totalCount = sum?.count ?: list.size
    val totalBytes = sum?.bytes ?: list.sumOf { it.size }

    AScreen(
        modifier = modifier,
        scroll = null,
        bar = {
            if (selecting) {
                ASelBar(
                    count = selection.size,
                    onClose = { selection = emptySet() },
                    actions = listOf(
                        ABarAction(
                            icon = AkIcon.Restore,
                            label = restoreText,
                            enabled = !busy,
                            onClick = { restoreIds(selection.toList()) },
                        ),
                        ABarAction(
                            icon = AkIcon.Trash,
                            label = deleteText,
                            enabled = !busy,
                            onClick = { askDelete(selection.toList()) },
                        ),
                    ),
                )
            } else {
                ABar(
                    title = titleText,
                    onBack = { router.dismiss() },
                    textAction = if (list.isNotEmpty() || active != null) {
                        ATextAction(
                            label = emptyAction,
                            enabled = active == null && !busy,
                            danger = true,
                            onClick = { askEmpty() },
                        )
                    } else {
                        null
                    },
                )
            }
        },
    ) {
        if (active != null) {
            EmptyingNote(active)
        } else if (totalCount > 0) {
            TrashSummaryLine(totalCount, totalBytes)
        }
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
        ) {
            itemsIndexed(list, key = { _, item -> item.id }) { index, item ->
                ARowLine(line = index > 0 && active == null, modifier = Modifier.animateItem()) {
                    val click = fun() { if (selecting) toggle(item.id) else openDetails(item) }
                    val longClick = fun() {
                        if (selecting) toggle(item.id) else selection = setOf(item.id)
                    }
                    val more: (() -> Unit)? = if (active != null || selecting) null else fun() { sheetItem = item }
                    FileRow(
                        item = item,
                        files = files,
                        subtitle = trashSub(item, origins),
                        selected = item.id in selection,
                        selecting = selecting,
                        onClick = if (active != null) null else click,
                        onLongClick = if (active != null) null else longClick,
                        onMore = more,
                    )
                }
            }
            if (next != null) {
                item(key = "more") {
                    LaunchedEffect(next, moreFailed) { if (!moreFailed) loadMore() }
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                        if (moreFailed) {
                            ABtn(
                                label = stringResource(R.string.kit_try_again),
                                onClick = {
                                    moreFailed = false
                                    loadMore()
                                },
                                kind = ABtnKind.Text,
                                size = ABtnSize.Medium,
                            )
                        } else {
                            AProgress(Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }

    val sheet = sheetItem
    if (sheet != null) {
        TrashSheet(
            item = sheet,
            origins = origins,
            onDismiss = { sheetItem = null },
            onRestore = {
                sheetItem = null
                restoreIds(listOf(sheet.id))
            },
            onDetails = {
                sheetItem = null
                openDetails(sheet)
            },
            onDelete = {
                sheetItem = null
                askDelete(listOf(sheet.id))
            },
        )
    }

    val dialog = confirm
    if (dialog != null) {
        TrashConfirmDialog(
            dialog = dialog,
            account = account,
            onDismiss = { confirm = null },
            onConfirm = { token ->
                ConfirmationTokens.offer(token)
                act(dialog)
            },
        )
    }
}
