package io.beebeeb.drive.areas.status

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.activity.compose.BackHandler
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.kit.ABar
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.AkIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * DA-0121: a file that is not on this phone yet. The file name stands in the bar, in place of the viewer. It listens
 * for the connection and opens the file by itself when it returns; Try again asks for it now.
 */
@Composable
fun NeedsConnection(
    item: FileItem,
    services: Services,
    onBack: () -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val files = services.files
    val online by services.system.online.collectAsState()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var live by remember(item.id) { mutableStateOf(item) }
    val name = live.name
    BackHandler(onBack = onBack)

    LaunchedEffect(files, item.id) {
        launch {
            files.changes.collect {
                try {
                    live = files.item(item.id)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                }
            }
        }
    }

    LaunchedEffect(online, live.offline) {
        if (online && live.offline !is OfflineState.Ready) {
            try {
                files.setOffline(item.id, true)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
            }
        }
    }

    LaunchedEffect(live.offline) {
        if (live.offline is OfflineState.Ready) onOpen()
    }

    AScreen(
        modifier = modifier,
        bar = { ABar(title = name, onBack = onBack) },
    ) {
        StatePage(
            icon = AkIcon.CloudOff,
            title = stringResource(R.string.status_offline_needs_title),
            text = stringResource(R.string.status_offline_needs_text, name),
            actions = {
                StateButton(
                    title = stringResource(R.string.status_offline_try_again),
                    style = StateButtonStyle.Plain,
                    busy = busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            try {
                                files.setOffline(item.id, true)
                            } catch (c: CancellationException) {
                                busy = false
                                throw c
                            } catch (_: Throwable) {
                            }
                            busy = false
                        }
                    },
                )
            },
        )
    }
}
