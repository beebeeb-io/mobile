package io.beebeeb.drive.areas.shared

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileRequest
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.ALead
import io.beebeeb.kit.APullToRefresh
import io.beebeeb.kit.ARing
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.ATag
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.LocalAScreenEnd
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** The Requests segment: the loaded list, its next page, the open sheet and the question dialogs. */
@Stable
class RequestsState {
    var items by mutableStateOf<List<FileRequest>?>(null)
    var next by mutableStateOf<String?>(null)
    var error by mutableStateOf<Throwable?>(null)
    var moreFailed by mutableStateOf(false)
    var tick by mutableStateOf(0)
    var refreshing by mutableStateOf(false)
    var busy by mutableStateOf<Set<String>>(emptySet())
    var sheet by mutableStateOf<FileRequest?>(null)
    var closing by mutableStateOf<FileRequest?>(null)
    var now by mutableStateOf(Instant.now())
    var folderNames by mutableStateOf<Map<FileID, String?>>(emptyMap())

    fun reload() {
        tick += 1
    }
}

/**
 * DA-0503 and DA-0507: the file requests of this account. The page shows its own loading, empty, failure and
 * end-of-list states; the controller only reads [RequestsState.items] to know whether the add button shows.
 */
@Composable
internal fun RequestsPage(
    services: Services,
    router: Router,
    state: RequestsState,
    sort: SharedSort,
    order: SortOrder,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val res = LocalContext.current.resources
    val zone = ZoneId.systemDefault()
    val presented by router.presented.collectAsState()
    val hasNew = presented.any { it.route is Route.NewRequest }
    var wasNew by remember { mutableStateOf(false) }
    var wasCount by remember { mutableStateOf(presented.size) }

    LaunchedEffect(presented) {
        val n = presented.size
        if ((wasNew && !hasNew) || n < wasCount) state.reload()
        wasNew = hasNew
        wasCount = n
    }

    LaunchedEffect(state.tick) {
        state.refreshing = true
        state.now = Instant.now()
        try {
            val page = services.requests.list(null)
            state.items = page.items
            state.next = page.next
            state.error = null
            state.moreFailed = false
            loadFolderNames(services, state, page.items)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            state.items = null
            state.next = null
            state.error = e
        }
        state.refreshing = false
    }

    fun more() {
        val cursor = state.next ?: return
        scope.launch {
            try {
                val page = services.requests.list(cursor)
                state.items = state.items.orEmpty() + page.items
                state.next = page.next
                state.moreFailed = false
                loadFolderNames(services, state, page.items)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                state.moreFailed = true
            }
        }
    }

    fun act(id: String, fallback: Int, work: suspend () -> Unit) {
        if (id in state.busy) return
        state.busy = state.busy + id
        scope.launch {
            try {
                work()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                router.toast(errorLine(e, res.getString(fallback)))
            } finally {
                state.busy = state.busy - id
            }
        }
    }

    fun copyLink(request: FileRequest) {
        state.sheet = null
        scope.launch {
            val url = try {
                services.requests.link(request)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
            if (url == null) {
                router.toast(res.getString(R.string.shared_link_cant_copy))
                return@launch
            }
            try {
                services.system.copySecret(url.toString())
                router.toast(res.getString(R.string.shared_link_copied))
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                router.toast(res.getString(R.string.shared_link_couldnt_copy))
            }
        }
    }

    fun closeRequest(request: FileRequest) {
        state.sheet = null
        state.closing = null
        act("close:" + request.id, R.string.shared_couldnt_close) {
            services.requests.close(request)
            state.reload()
        }
    }

    fun removeRequest(request: FileRequest) {
        state.sheet = null
        act("rm:" + request.id, R.string.shared_couldnt_remove) {
            services.requests.remove(request)
            state.reload()
        }
    }

    val loaded = state.items
    val sorted = remember(loaded, sort, order) {
        if (loaded == null) emptyList() else sortRequests(loaded, sort, order)
    }
    val fail = state.error

    Column(modifier.fillMaxSize()) {
        when {
            fail != null -> RequestsFailure(failure = fail, onRetry = { state.reload() }, modifier = Modifier.fillMaxSize())
            loaded == null -> Box(Modifier.fillMaxSize().padding(top = 16.dp)) {
                ASkeleton(rows = 6, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            }
            sorted.isEmpty() -> Box(
                modifier = Modifier.fillMaxSize().padding(bottom = 104.dp),
                contentAlignment = Alignment.Center,
            ) {
                AEmpty(
                    icon = AkIcon.Inbox,
                    title = stringResource(R.string.shared_empty_requests_title),
                    text = stringResource(R.string.shared_empty_requests_text),
                    action = {
                        ABtn(
                            label = stringResource(R.string.shared_new_request),
                            onClick = { router.present(Route.NewRequest) },
                            kind = ABtnKind.Main,
                            size = ABtnSize.Medium,
                        )
                    },
                )
            }
            else -> APullToRefresh(refreshing = state.refreshing, onRefresh = { state.reload() }) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
                ) {
                    items(sorted, key = { it.id }) { request ->
                        val line = requestLine(request, state.folderNames[request.folder], res, state.now, zone)
                        val note = request.note?.lines()?.joinToString(" ")?.trim()?.takeIf { it.isNotEmpty() }
                        val busy = request.id in state.busy
                        ARow(
                            title = request.title,
                            lead = ALead.Tile(icon = AkIcon.Inbox),
                            sub = line,
                            sub2 = note,
                            tag = { ATag(text = stringResource(requestTagRes(request, state.now))) },
                            trailing = if (busy) {
                                { ARing(size = 20.dp) }
                            } else {
                                null
                            },
                            onMore = { state.sheet = request },
                            onClick = { state.sheet = request },
                        )
                    }
                    if (state.next != null) {
                        item(key = "more") {
                            MoreRow(
                                label = stringResource(
                                    if (state.moreFailed) R.string.shared_could_not_load else R.string.shared_more,
                                ),
                                onClick = { more() },
                            )
                        }
                    }
                }
            }
        }
    }

    val open = state.sheet
    if (open != null) {
        RequestSheet(
            request = open,
            state = state,
            now = state.now,
            zone = zone,
            folderName = state.folderNames[open.folder],
            onCopy = { copyLink(open) },
            onView = {
                state.sheet = null
                router.push(Route.Folder(open.folder))
            },
            onClose = { state.closing = open },
            onRemove = { removeRequest(open) },
        )
    }

    val toClose = state.closing
    if (toClose != null) {
        ADialog(
            title = stringResource(R.string.shared_close_request_title),
            text = stringResource(R.string.shared_close_request_text),
            onDismiss = { state.closing = null },
            actions = listOf(
                ADialogAction(label = stringResource(R.string.shared_cancel)) { state.closing = null },
                ADialogAction(
                    label = stringResource(R.string.shared_close_request),
                    danger = true,
                    busy = toClose.id in state.busy,
                    onClick = { closeRequest(toClose) },
                ),
            ),
        )
    }
}

private suspend fun loadFolderNames(services: Services, state: RequestsState, list: List<FileRequest>) {
    val missing = list.mapNotNull { it.folder }.filter { it !in state.folderNames }.distinct()
    if (missing.isEmpty()) return
    val found = mutableMapOf<FileID, String?>()
    for (id in missing) {
        found[id] = try {
            services.files.item(id).name
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
    }
    state.folderNames = state.folderNames + found
}

@Composable
private fun RequestsFailure(failure: Throwable, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val locked = (failure as? DriveError)?.kind == DriveError.Kind.Locked
    val fallback = stringResource(R.string.shared_could_not_load)
    val message = errorLine(failure, fallback)
    StatePage(
        icon = if (locked) AkIcon.Lock else AkIcon.Warn,
        title = stringResource(R.string.shared_requests_title),
        modifier = modifier,
        text = message,
        actions = {
            StateButton(
                title = stringResource(R.string.shared_try_again),
                style = StateButtonStyle.Amber,
                onClick = onRetry,
            )
        },
    )
}

/** DA-0507: the sheet of one request: Copy link and View files while it is open; Remove when it is closed or expired. */
@Composable
private fun RequestSheet(
    request: FileRequest,
    state: RequestsState,
    now: Instant,
    zone: ZoneId,
    folderName: String?,
    onCopy: () -> Unit,
    onView: () -> Unit,
    onClose: () -> Unit,
    onRemove: () -> Unit,
) {
    val res = LocalContext.current.resources
    val busy = request.id in state.busy
    val isOpen = requestIsOpen(request, now)
    ASheet(
        onDismiss = { state.sheet = null },
        title = request.title,
        sub = requestLine(request, folderName, res, now, zone),
        lead = ALead.Tile(icon = AkIcon.Inbox),
    ) {
        Column(Modifier.padding(bottom = 8.dp)) {
            if (isOpen) {
                SheetAction(icon = AkIcon.Link, label = stringResource(R.string.shared_copy_link), enabled = !busy) {
                    onCopy()
                }
                SheetAction(icon = AkIcon.Folder, label = stringResource(R.string.shared_view_files), enabled = !busy) {
                    onView()
                }
                SheetAction(
                    icon = AkIcon.Trash,
                    label = stringResource(R.string.shared_close_request),
                    danger = true,
                    enabled = !busy,
                ) { onClose() }
            } else {
                SheetAction(icon = AkIcon.Folder, label = stringResource(R.string.shared_view_files), enabled = !busy) {
                    onView()
                }
                SheetAction(
                    icon = AkIcon.Trash,
                    label = stringResource(R.string.shared_remove),
                    danger = true,
                    enabled = !busy,
                ) { onRemove() }
            }
        }
    }
}
