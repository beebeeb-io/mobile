package io.beebeeb.drive.areas.add

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.UploadItem
import io.beebeeb.drive.core.UploadState
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.symbol
import io.beebeeb.drive.kit.uploadParts
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.AHeading
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ARow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One stop of an upload, with its ten seconds of Undo (DA-0427). It lives outside the sheet, so the same
 * stop moves to the screen under the sheet when the sheet closes and still is applied when time is up.
 */
internal object UploadStops {
    class Pending internal constructor(
        val id: String,
        val remove: Boolean,
        val wasPaused: Boolean,
        val deadline: Long,
        internal val services: Services,
    ) {
        internal var job: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _pending = mutableStateOf<Pending?>(null)
    val pending: State<Pending?> get() = _pending

    /** The previous stop is applied at once, so a second stop replaces the first message. */
    fun stop(item: UploadItem, services: Services) {
        _pending.value?.let { applyNow(it) }
        val remove = item.state is UploadState.Failed || item.state is UploadState.Done
        val wasPaused = item.state is UploadState.Paused
        val p = Pending(item.id, remove, wasPaused, SystemClock.elapsedRealtime() + 10_000, services)
        _pending.value = p
        if (!remove) {
            scope.launch { runCatching { services.transfers.pause(item.id) } }
        }
        p.job = scope.launch {
            val left = p.deadline - SystemClock.elapsedRealtime()
            if (left > 0) delay(left)
            applyNow(p)
        }
    }

    fun undo() {
        _pending.value?.let { p ->
            p.job?.cancel()
            _pending.value = null
            if (!p.remove && !p.wasPaused) {
                scope.launch { runCatching { p.services.transfers.resume(p.id) } }
            }
        }
    }

    private fun applyNow(p: Pending) {
        if (_pending.value === p) _pending.value = null
        scope.launch {
            runCatching {
                if (p.remove) p.services.transfers.drop(p.id) else p.services.transfers.cancel(p.id)
            }
        }
    }
}

/** DA-0427: the full-height Uploads sheet with its groups, stop and undo, and Pause all. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UploadsSheet(services: Services, router: Router) {
    val presented = rememberPresentedId(router)
    val items by services.transfers.items.collectAsState()
    val conflicts by services.transfers.conflicts.collectAsState()
    val pending by UploadStops.pending
    val scope = rememberCoroutineScope()
    var busyAll by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var wasPaused by remember { mutableStateOf(emptySet<String>()) }
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val stopped = stringResource(R.string.add_upload_stopped)
    val fail = stringResource(R.string.add_could_not_add)
    val tryAgain = stringResource(R.string.add_try_again)

    LaunchedEffect(items) {
        val active = items.filter { it.state !is UploadState.Done && it.state !is UploadState.Failed }.map { it.id }.toSet()
        val next = wasPaused.intersect(active) + items.filter { it.state is UploadState.Paused }.map { it.id }
        if (next != wasPaused) wasPaused = next
    }

    val dismiss = {
        if (UploadStops.pending.value != null) router.toast(stopped, undo = { UploadStops.undo() })
        closePresented(router, presented)
    }

    val canPause = items.any {
        it.state !is UploadState.Paused && it.state !is UploadState.Done && it.state !is UploadState.Failed
    }
    val canResume = items.any { it.state is UploadState.Paused }
    val toggleAll: () -> Unit = {
        if (!busyAll) {
            busyAll = true
            scope.launch {
                try {
                    if (canPause) {
                        items.forEach { item ->
                            when (item.state) {
                                is UploadState.Waiting, is UploadState.WaitingForWifi,
                                is UploadState.Preparing, is UploadState.Sending -> services.transfers.pause(item.id)
                                else -> Unit
                            }
                        }
                    } else {
                        items.forEach { item -> if (item.state is UploadState.Paused) services.transfers.resume(item.id) }
                    }
                    error = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    error = e.words ?: fail
                } finally {
                    busyAll = false
                }
            }
        }
    }
    val retryItem: (UploadItem) -> Unit = { item ->
        scope.launch {
            try {
                services.transfers.retry(item.id)
                error = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                error = e.words ?: fail
            }
        }
    }
    val shown = items.filter { it.id != pending?.id }
    val groups = listOf(
        R.string.add_group_attention to shown.filter { it.state is UploadState.Failed },
        R.string.add_group_uploading to shown.filter {
            it.state is UploadState.Preparing || it.state is UploadState.Sending
        },
        R.string.add_group_waiting to shown.filter {
            it.state is UploadState.Waiting || it.state is UploadState.WaitingForWifi || it.state is UploadState.Paused
        },
        R.string.add_group_done to shown.filter { it.state is UploadState.Done },
    ).filter { it.second.isNotEmpty() }

    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = state,
        containerColor = Ak.colors.sheet,
        contentColor = Ak.colors.ink,
        shape = RoundedCornerShape(topStart = AkSize.cornerSheet, topEnd = AkSize.cornerSheet),
    ) {
        Column(
            Modifier.fillMaxWidth().fillMaxHeight(0.9f).padding(horizontal = AkSize.gutter),
        ) {
            Text(stringResource(R.string.add_uploads_title), style = Ak.type.sheet, color = Ak.colors.ink)
            summaryLine(items)?.let {
                Text(it, style = Ak.type.sub, color = Ak.colors.sub, modifier = Modifier.padding(top = 4.dp))
            }
            Spacer(Modifier.height(12.dp))
            if (items.isEmpty() && conflicts.isEmpty()) {
                AEmpty(
                    icon = AkIcon.Upload,
                    title = stringResource(R.string.add_no_uploads),
                    text = stringResource(R.string.add_no_uploads_text),
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            } else {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 12.dp)) {
                    if (conflicts.isNotEmpty()) {
                        item(key = "conflicts") {
                            ARow(
                                title = stringResource(R.string.add_conflicts_link),
                                lead = ALead.Icon(AkIcon.Warn),
                                onClick = { router.present(Route.Conflict(conflicts.first().id)) },
                            )
                        }
                    }
                    groups.forEach { (titleRes, list) ->
                        item(key = "h$titleRes") {
                            AHeading(title = stringResource(titleRes), first = true)
                        }
                        items(list, key = { it.id }) { item ->
                            UploadRow(
                                item = item,
                                services = services,
                                tryAgain = tryAgain,
                                wasPaused = item.id in wasPaused,
                                onRetry = { retryItem(item) },
                                onStop = { UploadStops.stop(item, services) },
                            )
                        }
                    }
                }
            }
            error?.let {
                Text(
                    it,
                    style = Ak.type.sub,
                    color = Ak.colors.red,
                    modifier = Modifier.padding(bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            pending?.let {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 12.dp)
                        .background(Ak.colors.inverse, RoundedCornerShape(AkSize.cornerSmall))
                        .padding(start = 16.dp, top = 4.dp, bottom = 4.dp, end = 4.dp)
                        .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stopped, style = Ak.type.body, color = Ak.colors.onInverse, modifier = Modifier.weight(1f))
                    Text(
                        stringResource(R.string.add_undo),
                        style = Ak.type.button,
                        color = Ak.colors.onInverse,
                        textDecoration = TextDecoration.Underline,
                        modifier = Modifier
                            .clickable(role = Role.Button) { UploadStops.undo() }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
            }
            ABtn(
                label = stringResource(if (canPause) R.string.add_pause_all else R.string.add_resume_all),
                onClick = toggleAll,
                kind = ABtnKind.Tonal,
                full = true,
                busy = busyAll,
                enabled = !busyAll && (canPause || canResume),
                modifier = Modifier.padding(bottom = 16.dp),
            )
        }
    }
}

@Composable
private fun summaryLine(items: List<UploadItem>): String? {
    if (items.isEmpty()) return null
    val total = items.size
    val done = items.count { it.state is UploadState.Done }
    if (done == total) return stringResource(R.string.add_all_uploaded)
    val left = items.sumOf { item ->
        val size = item.size ?: return@sumOf 0L
        if (item.state is UploadState.Done) 0L else (size * (1.0 - item.progress.coerceIn(0.0, 1.0))).toLong()
    }
    val step = minOf(done + 1, total)
    return if (left > 0) {
        stringResource(R.string.add_uploads_summary, step, total, formatSize(left))
    } else {
        stringResource(R.string.add_uploads_summary_no_left, step, total)
    }
}

@Composable
private fun UploadRow(
    item: UploadItem,
    services: Services,
    tryAgain: String,
    wasPaused: Boolean,
    onRetry: () -> Unit,
    onStop: () -> Unit,
) {
    val place = rememberPlace(services, item.folder)
    val line = stateLine(item, place, wasPaused)
    val failed = item.state is UploadState.Failed
    val removable = failed || item.state is UploadState.Done
    val percent = stringResource(R.string.kit_percent, (item.progress.coerceIn(0.0, 1.0) * 100.0).toInt())
    val read = if (item.state is UploadState.Sending) "${item.name}, $line, $percent" else "${item.name}, $line"
    val stopLabel = stringResource(if (removable) R.string.add_remove_label else R.string.add_stop_label, item.name)
    ARow(
        title = item.name,
        modifier = Modifier.semantics { contentDescription = read },
        lead = ALead.Tile(icon = kindOf(item.name).symbol),
        sub = line,
        progress = if (item.state is UploadState.Sending) item.progress.toFloat().coerceIn(0f, 1f) else null,
        onClick = if (failed) onRetry else null,
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (failed) {
                    ABtn(
                        label = tryAgain,
                        onClick = onRetry,
                        kind = ABtnKind.Outline,
                        size = ABtnSize.Small,
                    )
                }
                IconButton(onClick = onStop, modifier = Modifier.size(AkSize.touch)) {
                    AIcon(icon = AkIcon.Close, tint = Ak.colors.sub, label = stopLabel)
                }
            }
        },
    )
}

@Composable
private fun stateLine(item: UploadItem, place: String, wasPaused: Boolean): String {
    val to = stringResource(R.string.add_to, place)
    return when (val s = item.state) {
        is UploadState.Failed -> stringResource(R.string.add_stopped_after, s.error.text)
        is UploadState.Preparing -> stringResource(R.string.add_preparing)
        is UploadState.Sending -> {
            val size = item.size
            if (size == null) {
                stringResource(R.string.add_preparing)
            } else {
                val (sent, whole) = uploadParts(item.progress, size)
                if (wasPaused) {
                    stringResource(R.string.add_continuing, sent, whole)
                } else {
                    stringResource(R.string.add_of, sent, whole)
                }
            }
        }
        is UploadState.Waiting -> {
            val size = item.size
            if (size == null) to else "${formatSize(size)} · $to"
        }
        is UploadState.WaitingForWifi -> stringResource(R.string.add_waiting_wifi, to)
        is UploadState.Paused -> stringResource(R.string.add_paused, to)
        is UploadState.Done -> stringResource(R.string.add_done_line)
    }
}
