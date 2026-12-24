package io.beebeeb.drive.areas.status

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FirstLoad
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.countText
import io.beebeeb.kit.AActions
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AList
import io.beebeeb.kit.AProgress
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.Ak
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** DA-1107: the first load as a full screen, with the round X and no navigation bar. */
@Composable
fun GettingReadyScreen(services: Services, router: Router, modifier: Modifier = Modifier) {
    val first by services.files.firstLoad.collectAsState()
    val scope = rememberCoroutineScope()
    var asked by remember { mutableStateOf(false) }
    var had by remember { mutableStateOf(first != null) }
    val load = first

    // It closes itself when the list is ready, as on the iPhone; the X or back only leaves it.
    LaunchedEffect(load) {
        if (load != null) {
            had = true
        } else if (had) {
            had = false
            router.dismiss()
        }
    }

    AScreen(
        modifier = modifier,
        scroll = null,
        bar = { ABar(onClose = { router.dismiss() }) },
        bottom = {
            AActions {
                ABtn(
                    label = stringResource(R.string.status_ready_use_mobile_data),
                    onClick = {
                        asked = true
                        scope.launch {
                            try {
                                services.settings.startThumbnailJob()
                            } catch (c: CancellationException) {
                                throw c
                            } catch (_: Throwable) {
                                asked = false
                            }
                        }
                    },
                    kind = ABtnKind.Text,
                    size = ABtnSize.Medium,
                    enabled = !asked,
                )
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(stringResource(R.string.status_ready_title), style = Ak.type.large, color = Ak.colors.ink)
            Text(
                stringResource(R.string.status_ready_text),
                Modifier.padding(top = 8.dp),
                style = Ak.type.body,
                color = Ak.colors.ink2,
            )
            ReadyProgress(load, top = 24.dp)
            ReadyParts(load)
        }
    }
}

/** DA-0118: the slim strip at the top of the Files list; a tap anywhere opens the full screen. */
@Composable
fun GettingReadyStrip(services: Services, router: Router, modifier: Modifier = Modifier) {
    val first by services.files.firstLoad.collectAsState()
    val load = first ?: return
    Column(
        modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = { router.push(Route.GettingReady) })
            .padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 12.dp),
    ) {
        Text(stringResource(R.string.status_ready_title), style = Ak.type.title, color = Ak.colors.ink)
        ReadyProgress(load, top = 12.dp)
        SlimParts(load)
    }
}

@Composable
private fun ReadyProgress(load: FirstLoad?, top: Dp) {
    val value = if (load == null || load.total <= 0) {
        null
    } else {
        (load.done.toFloat() / load.total.toFloat()).coerceIn(0f, 1f)
    }
    AProgress(Modifier.padding(top = top), value = value)
    if (load == null) return
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            stringResource(R.string.status_ready_of, countText(load.done), countText(load.total)),
            style = Ak.type.mono,
            color = Ak.colors.sub,
        )
        val left = load.secondsLeft
        if (left != null) {
            val words = if (left < 60) {
                stringResource(R.string.status_ready_less_minute)
            } else {
                stringResource(R.string.status_ready_minutes, (left + 30) / 60)
            }
            Text(words, style = Ak.type.sub, color = Ak.colors.sub)
        }
    }
}

@Composable
private fun ReadyParts(load: FirstLoad?) {
    val fileList = stringResource(R.string.status_ready_file_list)
    val inProgress = stringResource(R.string.status_ready_in_progress)
    val thumbnails = stringResource(R.string.status_ready_thumbnails)
    val waiting = stringResource(R.string.status_ready_waiting_wifi)
    AList(Modifier.padding(top = 12.dp)) {
        item {
            ARow(
                title = fileList,
                trailing = { Text(inProgress, style = Ak.type.sub, color = Ak.colors.sub) },
            )
        }
        if (load?.thumbnailsWaitingForWifi == true) {
            item {
                ARow(
                    title = thumbnails,
                    trailing = { Text(waiting, style = Ak.type.sub, color = Ak.colors.sub) },
                )
            }
        }
    }
}

@Composable
private fun SlimParts(load: FirstLoad) {
    val fileList = stringResource(R.string.status_ready_file_list)
    val inProgress = stringResource(R.string.status_ready_in_progress)
    val thumbnails = stringResource(R.string.status_ready_thumbnails)
    val waiting = stringResource(R.string.status_ready_waiting_wifi)
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        PartRow(fileList, inProgress, line = false)
        if (load.thumbnailsWaitingForWifi) PartRow(thumbnails, waiting, line = true)
    }
}

@Composable
private fun PartRow(part: String, state: String, line: Boolean) {
    Column(Modifier.fillMaxWidth()) {
        if (line) Box(Modifier.fillMaxWidth().height(1.dp).background(Ak.colors.line))
        Row(
            Modifier.fillMaxWidth().height(40.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(part, style = Ak.type.body, color = Ak.colors.ink)
            Text(state, style = Ak.type.sub, color = Ak.colors.sub)
        }
    }
}
