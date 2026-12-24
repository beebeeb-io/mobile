package io.beebeeb.drive.areas.status

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.CacheKind
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.FileRow
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.opening
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.AActions
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.ALead
import io.beebeeb.kit.AList
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ARowLine
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASelBar
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.LocalAScreenEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * DA-0715 and DA-0120: what is kept on this phone. Holding a row selects; the button at the bottom removes the
 * selected copies or, when nothing is selected, asks to remove them all. Rows have no swipe actions.
 */
@Composable
fun AvailableOfflineScreen(services: Services, router: Router, modifier: Modifier = Modifier) {
    val files = services.files
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<FileItem>?>(null) }
    var measured by remember { mutableStateOf<Long?>(null) }
    var failure by remember { mutableStateOf<Throwable?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var selection by remember { mutableStateOf<Set<FileID>>(emptySet()) }
    var busy by remember { mutableStateOf(false) }
    var menuItem by remember { mutableStateOf<FileItem?>(null) }
    var confirmAll by remember { mutableStateOf(false) }
    var needs by remember { mutableStateOf<FileItem?>(null) }

    val titleText = stringResource(R.string.status_offline_screen_title)
    val couldNotLoad = stringResource(R.string.status_offline_could_not_load)
    val tryAgain = stringResource(R.string.status_offline_try_again)
    val removeText = stringResource(R.string.status_offline_remove)
    val removeAllText = stringResource(R.string.status_offline_remove_all)
    val removedText = stringResource(R.string.status_offline_removed)
    val couldNotRemove = stringResource(R.string.status_offline_could_not_remove)
    val couldNotRemoveAll = stringResource(R.string.status_offline_could_not_remove_all)
    val introText = stringResource(R.string.status_offline_intro)

    suspend fun fetch(): Throwable? {
        return try {
            val list = files.offlineItems()
            val use = services.settings.cacheUse().firstOrNull { it.kind == CacheKind.Offline }?.bytes
            items = list
            measured = use
            selection = selection.intersect(list.map { it.id }.toSet())
            failure = null
            null
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            t
        }
    }

    LaunchedEffect(files, attempt) {
        launch { files.changes.collect { fetch() } }
        val error = fetch()
        if (error != null && items == null) failure = error
    }

    fun toggle(id: FileID) {
        selection = if (id in selection) selection - id else selection + id
    }

    fun openItem(item: FileItem) {
        if (item.isFolder) {
            scope.launch {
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
                if (ok) router.push(Route.Folder(item.id))
            }
        } else if (item.offline is OfflineState.Ready) {
            router.cover(opening(item, items.orEmpty()))
        } else {
            needs = item
        }
    }

    fun retryOne(item: FileItem) {
        scope.launch {
            try {
                files.setOffline(item.id, true)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
            }
            fetch()
        }
    }

    fun removeIds(ids: List<FileID>, all: Boolean) {
        if (ids.isEmpty() || busy) return
        busy = true
        scope.launch {
            var bad = 0
            for (id in ids) {
                try {
                    files.setOffline(id, false)
                } catch (c: CancellationException) {
                    busy = false
                    throw c
                } catch (_: Throwable) {
                    bad++
                }
            }
            busy = false
            if (bad == 0) {
                selection = emptySet()
                router.toast(removedText)
            } else {
                router.toast(if (all || ids.size > 1) couldNotRemoveAll else couldNotRemove)
            }
            fetch()
        }
    }

    val needsNow = needs
    if (needsNow != null) {
        val live = items?.firstOrNull { it.id == needsNow.id } ?: needsNow
        NeedsConnection(
            item = live,
            services = services,
            onBack = { needs = null },
            onOpen = {
                needs = null
                router.cover(opening(live, items.orEmpty()))
            },
            modifier = modifier,
        )
        return
    }

    val list = items
    val err = failure
    if (list == null) {
        if (err != null) {
            AScreen(modifier = modifier, bar = { ABar(title = titleText, onBack = { router.dismiss() }) }) {
                StatePage(
                    icon = AkIcon.Warn,
                    title = couldNotLoad,
                    text = err.words ?: "",
                    actions = {
                        StateButton(
                            title = tryAgain,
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

    if (list.isEmpty()) {
        AScreen(modifier = modifier, bar = { ABar(title = titleText, onBack = { router.dismiss() }) }) {
            OfflineEmptyBody()
        }
        return
    }

    val selecting = selection.isNotEmpty()
    val ready = list.count { it.isFolder || it.offline is OfflineState.Ready }
    val loading = list.count { it.offline is OfflineState.Loading || it.offline is OfflineState.Queued }
    val failed = list.count { it.offline is OfflineState.Failed }
    val total = measured?.takeIf { it > 0L } ?: list.sumOf { it.size }
    val status = offlineStatus(ready, loading, failed)

    AScreen(
        modifier = modifier,
        scroll = null,
        bar = {
            if (selecting) {
                ASelBar(count = selection.size, onClose = { selection = emptySet() }, actions = emptyList())
            } else {
                ABar(title = titleText, onBack = { router.dismiss() })
            }
        },
        bottom = {
            AActions {
                ABtn(
                    label = if (selecting) removeText else removeAllText,
                    onClick = {
                        if (selecting) removeIds(selection.toList(), all = false) else confirmAll = true
                    },
                    kind = ABtnKind.Text,
                    size = ABtnSize.Medium,
                    enabled = !busy,
                )
            }
        },
    ) {
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
        ) {
            item(key = "head") {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp)) {
                    Text(introText, style = Ak.type.sub, color = Ak.colors.sub)
                    Row(
                        Modifier.fillMaxWidth().padding(top = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            formatSize(total),
                            Modifier.alignByBaseline(),
                            style = Ak.type.body.copy(fontWeight = FontWeight.SemiBold),
                            color = Ak.colors.ink,
                        )
                        Text(status, Modifier.alignByBaseline(), style = Ak.type.sub, color = Ak.colors.sub)
                    }
                }
            }
            itemsIndexed(list, key = { _, item -> item.id }) { index, item ->
                ARowLine(line = index > 0) {
                    val click = fun() { if (selecting) toggle(item.id) else openItem(item) }
                    val longClick = fun() { if (selecting) toggle(item.id) else selection = setOf(item.id) }
                    val more: (() -> Unit)? = if (selecting) null else fun() { menuItem = item }
                    FileRow(
                        item = item,
                        files = files,
                        subtitle = offlineSubtitle(item),
                        selected = item.id in selection,
                        selecting = selecting,
                        onClick = click,
                        onLongClick = longClick,
                        onMore = more,
                    )
                }
            }
        }
    }

    val sheet = menuItem
    if (sheet != null) {
        val askFail = sheet.offline is OfflineState.Failed
        ASheet(
            onDismiss = { menuItem = null },
            title = sheet.name,
            sub = offlineSubtitle(sheet),
        ) {
            AList {
                if (askFail) {
                    item {
                        ARow(
                            title = tryAgain,
                            lead = ALead.Icon(AkIcon.Refresh),
                            onClick = {
                                menuItem = null
                                retryOne(sheet)
                            },
                        )
                    }
                }
                item {
                    ARow(
                        title = removeText,
                        lead = ALead.Icon(AkIcon.CloudOff),
                        onClick = {
                            menuItem = null
                            removeIds(listOf(sheet.id), all = false)
                        },
                    )
                }
            }
        }
    }

    if (confirmAll) {
        OfflineRemoveAllDialog(
            busy = busy,
            onDismiss = { confirmAll = false },
            onConfirm = {
                confirmAll = false
                removeIds(list.map { it.id }, all = true)
            },
        )
    }
}
