package io.beebeeb.drive.areas.backup

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.BackupInsights
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.AActions
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkTone
import io.beebeeb.kit.LocalAScreenEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** DA-0741: the items that stopped backing up, each with Try again, and Try all again at the bottom. */
@Composable
fun BackupFailuresScreen(services: Services, router: Router) {
    val scope = rememberCoroutineScope()
    var insights by remember { mutableStateOf<BackupInsights?>(null) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var busyAll by remember { mutableStateOf(false) }
    val status by services.backup.status.collectAsState()
    val failedCount = status.failed
    val intro = stringResource(R.string.backup_failures_intro)
    val errTry = stringResource(R.string.backup_error_try_again)
    val nothingTitle = stringResource(R.string.backup_nothing_to_retry)
    val nothingText = stringResource(R.string.backup_nothing_to_retry_text)
    val tryAll = stringResource(R.string.backup_try_all)
    val tryAgain = stringResource(R.string.backup_try_again)
    val couldNotLoad = stringResource(R.string.kit_could_not_load)
    val kitTry = stringResource(R.string.kit_try_again)

    LaunchedEffect(attempt) {
        loading = true
        failed = false
        try {
            insights = services.backup.insights()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            failed = true
        } finally {
            loading = false
        }
    }
    LaunchedEffect(failedCount) {
        delay(400)
        attempt++
    }

    val list = insights?.failures.orEmpty()

    AScreen(
        bar = { ABar(title = stringResource(R.string.backup_couldnt_back_up), onBack = { router.dismiss() }) },
        bottom = {
            if (list.isNotEmpty()) {
                AActions {
                    ABtn(
                        label = tryAll,
                        onClick = {
                            if (busyAll || busyId != null) return@ABtn
                            busyAll = true
                            scope.launch {
                                try {
                                    services.backup.retryFailed()
                                    attempt++
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (e: Throwable) {
                                    busyAll = false
                                    router.toast(e.words ?: errTry)
                                } finally {
                                    busyAll = false
                                }
                            }
                        },
                        kind = ABtnKind.Main,
                        enabled = busyId == null,
                        busy = busyAll,
                        full = true,
                    )
                }
            }
        },
        scroll = null,
    ) {
        when {
            loading && insights == null -> {
                ASkeleton(rows = 6, modifier = Modifier.padding(top = 16.dp))
            }
            failed && insights == null -> {
                StatePage(
                    icon = AkIcon.Warn,
                    title = couldNotLoad,
                    modifier = Modifier.fillMaxSize(),
                    actions = {
                        StateButton(
                            title = kitTry,
                            style = StateButtonStyle.Amber,
                            onClick = { attempt++ },
                        )
                    },
                )
            }
            list.isEmpty() -> {
                StatePage(
                    icon = AkIcon.CheckCircle,
                    title = nothingTitle,
                    modifier = Modifier.fillMaxSize(),
                    text = nothingText,
                    green = true,
                )
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
                ) {
                    item(key = "intro") {
                        Text(
                            text = intro,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            style = Ak.type.sub,
                            color = Ak.colors.sub,
                        )
                    }
                    items(list, key = { it.id }) { failure ->
                        val aria = stringResource(R.string.backup_try_again_for, failure.name)
                        Column {
                            ARow(
                                title = failure.name,
                                lead = ALead.Tile(
                                    icon = if (isVideoName(failure.name)) AkIcon.Video else AkIcon.Photo,
                                    tone = AkTone.Neutral,
                                ),
                                sub = failure.reason,
                                trailing = {
                                    ABtn(
                                        label = tryAgain,
                                        onClick = {
                                            if (busyId != null || busyAll) return@ABtn
                                            busyId = failure.id
                                            scope.launch {
                                                try {
                                                    services.backup.retry(failure.id)
                                                    attempt++
                                                } catch (c: CancellationException) {
                                                    throw c
                                                } catch (e: Throwable) {
                                                    busyId = null
                                                    router.toast(e.words ?: errTry)
                                                } finally {
                                                    busyId = null
                                                }
                                            }
                                        },
                                        modifier = Modifier.semantics { contentDescription = aria },
                                        kind = ABtnKind.Outline,
                                        size = ABtnSize.Small,
                                        enabled = !busyAll && (busyId == null || busyId == failure.id),
                                        busy = busyId == failure.id,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
