package io.beebeeb.drive.areas.add

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.beebeeb.drive.R
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.SyncProblem
import io.beebeeb.drive.kit.symbol
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.AActions
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * The routes of Add and uploads (DA-0414, DA-1520, DA-0415 to DA-0418, DA-0480, DA-0426 to DA-0429).
 * The shell adds this once to its navigation graph.
 */
fun NavGraphBuilder.addPages(services: Services, router: Router) {
    composable<Route.AddMenu> { entry ->
        val route = entry.toRoute<Route.AddMenu>()
        AddMenuScreen(folder = route.folder, services = services, router = router)
    }
    composable<Route.Add> { entry ->
        val route = entry.toRoute<Route.Add>()
        AddDirectScreen(folder = route.folder, choice = route.choice, services = services, router = router)
    }
    composable<Route.Uploads> {
        UploadsSheet(services = services, router = router)
    }
    composable<Route.Conflicts> {
        SyncProblemsScreen(services = services, router = router)
    }
    composable<Route.Conflict> { entry ->
        val route = entry.toRoute<Route.Conflict>()
        TwoVersionsSheet(id = route.id, services = services, router = router)
    }
}

/** DA-0428 Can't sync: the files that didn't sync, from the file database; each leaves the list as it syncs. */
@Composable
fun SyncProblemsScreen(services: Services, router: Router) {
    val presented = rememberPresentedId(router)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var problems by remember { mutableStateOf<List<SyncProblem>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<Set<String>>(emptySet()) }
    var busyAll by remember { mutableStateOf(false) }
    var live by remember { mutableStateOf("") }
    val seen = remember { mutableStateOf<Set<String>?>(null) }
    val loadFail = stringResource(R.string.add_could_not_load)
    val retryFail = stringResource(R.string.add_could_not_retry)
    val tryAll = stringResource(R.string.add_try_all)
    val tryAgain = stringResource(R.string.add_try_again)
    val presentedNow by router.presented.collectAsState()

    suspend fun reload() {
        try {
            val now = services.files.syncProblems()
            val old = seen.value
            if (old != null) {
                val added = now.filter { it.id !in old }
                if (added.isNotEmpty()) live = added.joinToString(", ") { it.name }
            }
            seen.value = now.map { it.id }.toSet()
            problems = now
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            error = e.words ?: loadFail
        }
    }
    LaunchedEffect(presentedNow.size) { reload() }

    val retry: (String?) -> Unit = { id ->
        if (!busyAll && (id == null || id !in busy)) {
            if (id != null) busy = busy + id else busyAll = true
            scope.launch {
                try {
                    services.files.retrySync(id)
                    reload()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    error = e.words ?: retryFail
                } finally {
                    if (id != null) busy = busy - id else busyAll = false
                }
            }
        }
    }

    AScreen(
        bar = { ABar(title = stringResource(R.string.add_sync_title), onBack = { closePresented(router, presented) }) },
        bottom = {
            AActions {
                ABtn(
                    label = tryAll,
                    onClick = { retry(null) },
                    full = true,
                    busy = busyAll,
                    enabled = !busyAll && problems?.isNotEmpty() == true,
                )
            }
        },
        scroll = null,
    ) {
        if (live.isNotEmpty()) {
            Text(
                live,
                style = Ak.type.cap,
                color = Ak.colors.sheet,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        Text(
            stringResource(R.string.add_sync_text),
            style = Ak.type.sub,
            color = Ak.colors.sub,
            modifier = Modifier.padding(horizontal = AkSize.gutter, vertical = 8.dp),
        )
        val now = problems
        when {
            now == null && error == null -> Box(
                Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(color = Ak.colors.sub, modifier = Modifier.size(AkSize.icon))
            }
            now == null -> AEmpty(
                icon = AkIcon.Warn,
                title = loadFail,
                text = error,
                modifier = Modifier.fillMaxWidth().weight(1f),
                tone = AkTone.Red,
                action = {
                    ABtn(
                        label = tryAgain,
                        onClick = { scope.launch { reload() } },
                        kind = ABtnKind.Tonal,
                    )
                },
            )
            now.isEmpty() -> AEmpty(
                icon = AkIcon.Check,
                title = stringResource(R.string.add_nothing_to_sync),
                modifier = Modifier.fillMaxWidth().weight(1f),
                tone = AkTone.Green,
            )
            else -> {
                error?.let {
                    Text(
                        it,
                        style = Ak.type.sub,
                        color = Ak.colors.red,
                        modifier = Modifier.padding(horizontal = AkSize.gutter, vertical = 4.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(bottom = 12.dp)) {
                    items(now, key = { it.id }) { p ->
                        SyncRow(
                            problem = p,
                            busy = busyAll || p.id in busy,
                            onTry = { retry(p.id) },
                            onOpen = { router.present(Route.Conflict(p.id)) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SyncRow(problem: SyncProblem, busy: Boolean, onTry: () -> Unit, onOpen: () -> Unit) {
    val button = stringResource(R.string.add_try_again)
    val label = stringResource(R.string.add_try_again_file, problem.name)
    ARow(
        title = problem.name,
        lead = ALead.Tile(icon = problem.kind.symbol),
        sub = problem.reason,
        sub2 = if (problem.conflict != null) stringResource(R.string.kit_two_versions) else null,
        onClick = if (problem.conflict != null) onOpen else null,
        trailing = {
            ABtn(
                label = button,
                onClick = onTry,
                kind = ABtnKind.Outline,
                size = ABtnSize.Small,
                enabled = !busy,
                busy = busy,
                modifier = Modifier.semantics { contentDescription = label },
            )
        },
    )
}
