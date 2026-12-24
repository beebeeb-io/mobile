package io.beebeeb.drive.areas.speed

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.setup.setupMessage
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.SpeedResult
import io.beebeeb.drive.core.SpeedSummary
import io.beebeeb.kit.ABanner
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import io.beebeeb.kit.ANumbered
import io.beebeeb.kit.ANumberedItem
import io.beebeeb.kit.AProgress
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** DA-0790 to DA-0790i: the speed test, one page with a phase for each state. */
@Composable
fun SpeedTestScreen(services: Services, router: Router) {
    val scope = rememberCoroutineScope()
    val onMobile by services.system.onMobileData.collectAsState()
    val stoppedMsg = stringResource(R.string.speed_error_stopped)
    val runTalk = stringResource(R.string.speed_run_test_talk)

    var running by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var phase by remember { mutableStateOf<SpeedResult.Phase?>(null) }
    var progress by remember { mutableStateOf(0.0) }
    var detail by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var latency by remember { mutableStateOf<Double?>(null) }
    var download by remember { mutableStateOf<Double?>(null) }
    var upload by remember { mutableStateOf<Double?>(null) }
    var encryption by remember { mutableStateOf<Double?>(null) }
    var pings by remember { mutableStateOf<List<Double>>(emptyList()) }
    var skippedUpload by remember { mutableStateOf(false) }
    var summary by remember { mutableStateOf<SpeedSummary?>(null) }
    var ranOnWifi by remember { mutableStateOf(true) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun fail(message: String) {
        job = null
        running = false
        done = false
        failed = true
        phase = null
        progress = 0.0
        detail = null
        error = message
        latency = null
        download = null
        upload = null
        encryption = null
        pings = emptyList()
        summary = null
        skippedUpload = false
    }

    fun stop() {
        job?.cancel()
        job = null
        running = false
    }

    fun start(full: Boolean) {
        job?.cancel()
        running = true
        done = false
        failed = false
        error = null
        phase = SpeedResult.Phase.Connecting
        progress = 0.0
        detail = null
        latency = null
        download = null
        upload = null
        encryption = null
        pings = emptyList()
        summary = null
        skippedUpload = false
        val startedOnMobile = onMobile
        ranOnWifi = !startedOnMobile
        job = scope.launch {
            try {
                val flow = if (full) {
                    services.settings.speedTest(includeUpload = true)
                } else {
                    services.settings.speedTest()
                }
                flow.collect { result ->
                    if (result.error != null) {
                        fail(result.error)
                        return@collect
                    }
                    when (result.phase) {
                        SpeedResult.Phase.Connecting -> {
                            phase = SpeedResult.Phase.Connecting
                            progress = result.progress
                            detail = result.detail
                        }
                        SpeedResult.Phase.Latency -> {
                            phase = SpeedResult.Phase.Latency
                            progress = result.progress
                            detail = result.detail
                            result.value?.let { value ->
                                latency = value
                                pings = pings + value
                            }
                        }
                        SpeedResult.Phase.Download -> {
                            phase = SpeedResult.Phase.Download
                            progress = result.progress
                            detail = result.detail
                            result.value?.let { download = it }
                        }
                        SpeedResult.Phase.Upload -> {
                            phase = SpeedResult.Phase.Upload
                            progress = result.progress
                            detail = result.detail
                            result.value?.let { upload = it }
                        }
                        SpeedResult.Phase.Encryption -> {
                            phase = SpeedResult.Phase.Encryption
                            progress = result.progress
                            detail = result.detail
                            result.value?.let { encryption = it }
                        }
                        SpeedResult.Phase.Done -> {
                            phase = SpeedResult.Phase.Done
                            progress = 1.0
                            detail = null
                            val last = runCatching { services.settings.lastSpeedTest() }.getOrNull()
                            summary = last
                            if (last != null) {
                                latency = last.latency
                                download = last.download
                                upload = last.upload
                                encryption = last.encryption
                            }
                            skippedUpload = startedOnMobile && !full && upload == null
                            done = true
                            running = false
                        }
                    }
                }
                if (running) fail(stoppedMsg)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e.setupMessage(stoppedMsg))
            }
        }
    }

    DisposableEffect(Unit) { onDispose { job?.cancel() } }
    BackHandler(enabled = running) {
        stop()
        router.dismiss()
    }

    val rest = !running && !done
    val active = phase
    val step = when {
        rest -> -1
        done -> 5
        else -> when (active) {
            SpeedResult.Phase.Connecting -> 0
            SpeedResult.Phase.Latency -> 1
            SpeedResult.Phase.Download -> 2
            SpeedResult.Phase.Upload -> 3
            SpeedResult.Phase.Encryption -> 4
            else -> 0
        }
    }
    val mobileResult = done && skippedUpload
    val latencyText = latency?.let(::msText) ?: "--"
    val downloadText = download?.let(::mbpsText) ?: "--"
    val uploadText = when {
        mobileResult -> stringResource(R.string.speed_upload_skipped)
        upload != null -> mbpsText(upload ?: 0.0)
        else -> "--"
    }
    val encryptionText = encryption?.let(::mbsText) ?: "--"

    val view = phaseView(
        rest = rest,
        failed = failed,
        active = active,
        detail = detail,
        progress = progress.toFloat(),
        latencyText = latencyText,
        downloadText = downloadText,
        uploadText = uploadText,
        encryptionText = encryptionText,
        mobileResult = mobileResult,
    )

    AScreen(
        modifier = Modifier.fillMaxSize(),
        bar = {
            ABar(
                title = stringResource(R.string.speed_title),
                onBack = {
                    stop()
                    router.dismiss()
                },
            )
        },
    ) {
        Spacer(Modifier.height(12.dp))
        PhaseCard(
            label = view.label,
            value = view.value,
            caption = view.caption,
            progress = view.bar.coerceIn(0f, 1f),
            word = view.word,
            announce = done,
        )
        if (failed) {
            val raw = (error ?: stoppedMsg).trim()
            val title = raw.substringBefore(". ").trimEnd('.').ifEmpty { raw }
            ABanner(
                title = title,
                text = stringResource(R.string.speed_error_nothing),
                tone = AkTone.Red,
                icon = AkIcon.Error,
            )
        }
        if (running && active == SpeedResult.Phase.Latency) PingsSection(pings)
        if (running && active == SpeedResult.Phase.Encryption) {
            AGroup(title = stringResource(R.string.speed_encryption_label)) {
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(stringResource(R.string.speed_encryption_body), style = Ak.type.body, color = Ak.colors.ink)
                        AProgress(value = progress.toFloat().coerceIn(0f, 1f), tone = AkTone.Amber)
                    }
                }
            }
        }
        AGroup(
            title = stringResource(R.string.speed_results),
            footer = stringResource(R.string.speed_results_footer),
        ) {
            item { ARow(title = stringResource(R.string.speed_row_latency), sub = latencyText) }
            item { ARow(title = stringResource(R.string.speed_row_download), sub = downloadText) }
            item { ARow(title = stringResource(R.string.speed_row_upload), sub = uploadText) }
            item { ARow(title = stringResource(R.string.speed_row_encryption), sub = encryptionText) }
        }
        if (running || done) {
            AGroup(title = stringResource(R.string.speed_steps)) {
                item {
                    val skipped = stringResource(R.string.speed_upload_skipped)
                    ANumbered(
                        items = listOf(
                            ANumberedItem(stringResource(R.string.speed_connecting_label), done = step > 0),
                            ANumberedItem(stringResource(R.string.speed_latency), done = step > 1),
                            ANumberedItem(stringResource(R.string.speed_download), done = step > 2),
                            if (mobileResult) {
                                ANumberedItem(stringResource(R.string.speed_upload), text = skipped)
                            } else {
                                ANumberedItem(stringResource(R.string.speed_upload), done = step > 3)
                            },
                            ANumberedItem(stringResource(R.string.speed_encryption_label), done = step > 4),
                        ),
                    )
                }
            }
        }
        if (done) {
            ConnectionGroup(summary = summary, ranOnWifi = ranOnWifi, fallbackLatency = latencyText)
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter).padding(top = 24.dp)) {
            when {
                rest -> ABtn(
                    label = stringResource(R.string.speed_run_test),
                    onClick = { start(full = false) },
                    modifier = Modifier.semantics { contentDescription = runTalk },
                    full = true,
                )
                running -> ABtn(
                    label = stringResource(R.string.speed_testing),
                    onClick = {},
                    full = true,
                    enabled = false,
                )
                else -> ABtn(
                    label = stringResource(R.string.speed_test_again),
                    onClick = { start(full = false) },
                    full = true,
                )
            }
        }
        if (onMobile && !running) {
            Box(Modifier.fillMaxWidth().padding(start = AkSize.gutter, end = AkSize.gutter, top = 8.dp)) {
                ABtn(
                    label = stringResource(R.string.speed_run_full),
                    onClick = { start(full = true) },
                    kind = ABtnKind.Tonal,
                    full = true,
                )
            }
        }
        if (rest) {
            AGroup(title = stringResource(R.string.speed_what_tests)) {
                item {
                    ARow(
                        title = stringResource(R.string.speed_what_route),
                        sub = stringResource(R.string.speed_what_route_sub),
                        wrap = true,
                    )
                }
                item {
                    ARow(
                        title = stringResource(R.string.speed_what_transfer),
                        sub = stringResource(R.string.speed_what_transfer_sub),
                        wrap = true,
                    )
                }
                item {
                    ARow(
                        title = stringResource(R.string.speed_what_crypto),
                        sub = stringResource(R.string.speed_what_crypto_sub),
                        wrap = true,
                    )
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}
