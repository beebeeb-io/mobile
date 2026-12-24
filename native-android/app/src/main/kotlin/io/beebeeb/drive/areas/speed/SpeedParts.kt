package io.beebeeb.drive.areas.speed

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.SpeedResult
import io.beebeeb.drive.core.SpeedSummary
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AProgress
import io.beebeeb.kit.ARow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The words and the bar of the top card for the phase the test is in. */
internal data class PhaseView(
    val label: String,
    val value: String,
    val caption: String,
    val bar: Float,
    val word: String,
)

@Composable
internal fun phaseView(
    rest: Boolean,
    failed: Boolean,
    active: SpeedResult.Phase?,
    detail: String?,
    progress: Float,
    latencyText: String,
    downloadText: String,
    uploadText: String,
    encryptionText: String,
    mobileResult: Boolean,
): PhaseView {
    if (rest) {
        return PhaseView(
            label = stringResource(R.string.speed_ready_label),
            value = stringResource(R.string.speed_ready_value),
            caption = if (failed) stringResource(R.string.speed_failed_caption) else stringResource(R.string.speed_ready_caption),
            bar = 0f,
            word = stringResource(R.string.speed_word_start),
        )
    }
    val runningWord = stringResource(R.string.speed_word_running)
    return when (active) {
        SpeedResult.Phase.Connecting -> PhaseView(
            label = stringResource(R.string.speed_connecting_label),
            value = stringResource(R.string.speed_connecting_value),
            caption = stringResource(R.string.speed_connecting_caption),
            bar = progress,
            word = runningWord,
        )
        SpeedResult.Phase.Latency -> PhaseView(
            label = stringResource(R.string.speed_latency),
            value = latencyText,
            caption = detail ?: stringResource(R.string.speed_latency),
            bar = progress,
            word = runningWord,
        )
        SpeedResult.Phase.Download -> PhaseView(
            label = stringResource(R.string.speed_download),
            value = downloadText,
            caption = detail ?: stringResource(R.string.speed_download),
            bar = progress,
            word = runningWord,
        )
        SpeedResult.Phase.Upload -> PhaseView(
            label = stringResource(R.string.speed_upload),
            value = uploadText,
            caption = detail ?: stringResource(R.string.speed_upload),
            bar = progress,
            word = runningWord,
        )
        SpeedResult.Phase.Encryption -> PhaseView(
            label = stringResource(R.string.speed_encryption_label),
            value = encryptionText,
            caption = detail ?: stringResource(R.string.speed_encryption_body),
            bar = progress,
            word = runningWord,
        )
        else -> PhaseView(
            label = stringResource(R.string.speed_result_label),
            value = encryptionText,
            caption = if (mobileResult) {
                stringResource(R.string.speed_mobile_caption)
            } else {
                stringResource(R.string.speed_result_caption)
            },
            bar = 1f,
            word = stringResource(R.string.speed_word_complete),
        )
    }
}

/** The top card of the speed test: label, the big value, the caption, and the bar with its word. */
@Composable
internal fun PhaseCard(
    label: String,
    value: String,
    caption: String,
    progress: Float,
    word: String,
    announce: Boolean,
) {
    val shape = RoundedCornerShape(AkSize.cornerBlock)
    val live = if (announce) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AkSize.gutter)
            .background(Ak.colors.raise, shape)
            .border(AkSize.line, Ak.colors.line, shape)
            .then(live)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(label, style = Ak.type.sub, color = Ak.colors.sub)
        Text(
            text = value,
            style = Ak.type.root.copy(fontWeight = FontWeight.Bold),
            color = Ak.colors.ink,
        )
        Text(caption, style = Ak.type.sub, color = Ak.colors.sub)
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AProgress(value = progress, modifier = Modifier.weight(1f))
            Text(word, style = Ak.type.sub, color = Ak.colors.sub)
        }
    }
}

/** The five pings of the latency step, in one row. */
@Composable
internal fun PingsSection(pings: List<Double>) {
    Column(Modifier.fillMaxWidth().padding(top = 24.dp)) {
        Text(
            text = stringResource(R.string.speed_pings),
            modifier = Modifier.padding(horizontal = AkSize.gutter, vertical = 4.dp).semantics { heading() },
            style = Ak.type.label,
            color = Ak.colors.sub,
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            (0 until 5).forEach { index ->
                val measured = pings.getOrNull(index)
                val spoken = if (measured != null) {
                    stringResource(R.string.speed_ping_done, index + 1, msText(measured))
                } else {
                    stringResource(R.string.speed_ping_wait, index + 1)
                }
                Column(
                    modifier = Modifier.width(56.dp).clearAndSetSemantics { contentDescription = spoken },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        Modifier.size(10.dp).background(
                            if (measured != null) Ak.colors.ink else Ak.colors.line,
                            CircleShape,
                        ),
                    )
                    Text(
                        text = measured?.let(::msText) ?: "",
                        style = Ak.type.sub,
                        color = Ak.colors.sub,
                    )
                }
            }
        }
    }
}

/** The Connection group after a finished run: server, latency range, jitter and when it ran. */
@Composable
internal fun ConnectionGroup(summary: SpeedSummary?, ranOnWifi: Boolean, fallbackLatency: String) {
    val now = Instant.now()
    val moment = (summary?.date ?: now).atZone(ZoneId.systemDefault())
    val today = LocalDate.now()
    val time = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault()).format(moment)
    val onWifi = summary?.onWifi ?: ranOnWifi
    val footer = if (moment.toLocalDate() == today) {
        if (onWifi) {
            stringResource(R.string.speed_tested_today_wifi, time)
        } else {
            stringResource(R.string.speed_tested_today_mobile, time)
        }
    } else {
        val day = DateTimeFormatter.ofPattern("d MMM", Locale.getDefault()).format(moment)
        if (onWifi) {
            stringResource(R.string.speed_tested_day_wifi, day, time)
        } else {
            stringResource(R.string.speed_tested_day_mobile, day, time)
        }
    }
    val latencySub = if (summary != null) {
        stringResource(
            R.string.speed_latency_range,
            msText(summary.latency),
            whole(summary.latencyMin),
            whole(summary.latencyMax),
        )
    } else {
        fallbackLatency
    }
    val jitterSub = if (summary != null) {
        stringResource(R.string.speed_jitter_value, whole(summary.jitter))
    } else {
        "--"
    }
    AGroup(title = stringResource(R.string.speed_connection), footer = footer) {
        item { ARow(title = stringResource(R.string.speed_server), sub = stringResource(R.string.speed_region)) }
        item { ARow(title = stringResource(R.string.speed_latency), sub = latencySub) }
        item { ARow(title = stringResource(R.string.speed_jitter), sub = jitterSub) }
    }
}

internal fun msText(value: Double): String = String.format(Locale.ROOT, "%.0f ms", value)

internal fun whole(value: Double): String = String.format(Locale.ROOT, "%.0f", value)

internal fun mbpsText(bytesPerSecond: Double): String {
    val speed = bytesPerSecond * 8.0 / 1_000_000.0
    val pattern = if (speed >= 100.0) "%.0f Mbps" else "%.1f Mbps"
    return String.format(Locale.ROOT, pattern, speed)
}

internal fun mbsText(bytesPerSecond: Double): String {
    val speed = bytesPerSecond / 1_000_000.0
    val pattern = if (speed >= 100.0) "%.0f MB/s" else "%.1f MB/s"
    return String.format(Locale.ROOT, pattern, speed)
}
