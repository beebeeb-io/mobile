package io.beebeeb.drive.areas.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.setup.GIGABYTE
import io.beebeeb.drive.areas.setup.formatBytes
import io.beebeeb.drive.areas.setup.setupMessage
import io.beebeeb.drive.core.DownloadLimit
import io.beebeeb.drive.core.PreviewUsage
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AMeter
import io.beebeeb.kit.ANote
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.ASlider
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import java.text.NumberFormat
import kotlin.math.round
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal enum class PhoneStore { Downloads, Previews }

internal enum class PartTarget { Photos, Files, Previews, Trash, None }

internal data class Part(
    val title: String,
    val bytes: Long,
    val color: Color,
    val target: PartTarget,
    val order: Int,
)

@Composable
internal fun PartsMeter(parts: List<Part>, total: Long, label: String) {
    val denom = total.coerceAtLeast(1L).toFloat()
    val raw = parts.map { part ->
        val share = (part.bytes.toFloat() / denom).coerceIn(0f, 1f)
        if (part.bytes > 0) share.coerceAtLeast(0.006f) else 0f
    }
    val sum = raw.sum()
    val weights = if (sum > 1f) raw.map { it / sum } else raw
    val used = weights.sum().coerceAtMost(1f)
    Row(
        modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))
            .background(Ak.colors.track)
            .semantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        weights.forEachIndexed { index, weight ->
            if (weight > 0f) {
                Box(Modifier.weight(weight).fillMaxHeight().background(parts[index].color))
            }
        }
        if (used < 1f) Box(Modifier.weight(1f - used).fillMaxHeight())
    }
}

@Composable
internal fun CacheBlock(
    title: String,
    bytes: Long,
    limit: Long,
    busy: Boolean,
    onClear: () -> Unit,
    onChangeLimit: () -> Unit,
) {
    val clearLabel = stringResource(R.string.storage_clear_kind, title.lowercase())
    val limitLabel = stringResource(R.string.storage_change_limit_kind, title.lowercase())
    Column(Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), style = Ak.type.body, color = Ak.colors.ink)
            Text(
                stringResource(
                    R.string.storage_cache_used,
                    formatBytes(bytes),
                    formatBytes(limit),
                ),
                style = Ak.type.sub,
                color = Ak.colors.sub,
            )
        }
        Spacer(Modifier.height(8.dp))
        AMeter(
            value = if (limit > 0) bytes.toFloat() / limit else 0f,
            label = title,
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ABtn(
                label = stringResource(R.string.storage_clear),
                onClick = onClear,
                kind = ABtnKind.Outline,
                size = ABtnSize.Small,
                enabled = !busy && bytes > 0,
                modifier = Modifier.semantics { contentDescription = clearLabel },
            )
            ABtn(
                label = stringResource(R.string.storage_change_limit),
                onClick = onChangeLimit,
                kind = ABtnKind.Outline,
                size = ABtnSize.Small,
                enabled = !busy,
                modifier = Modifier.semantics { contentDescription = limitLabel },
            )
        }
    }
}

@Composable
internal fun LimitSheet(
    kind: PhoneStore,
    services: Services,
    download: DownloadLimit?,
    previewUsage: PreviewUsage?,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val free by services.system.freeSpace.collectAsState()
    val isDownloads = kind == PhoneStore.Downloads
    val title = stringResource(
        if (isDownloads) R.string.storage_downloaded else R.string.storage_previews_cache,
    )
    val currentLimit = (if (isDownloads) download?.limit else previewUsage?.cacheLimit) ?: 0L
    val range = (if (isDownloads) download?.range else previewUsage?.cacheLimitRange)
        ?: (GIGABYTE..2 * GIGABYTE)
    val maxGb = maxOf(1L, range.last / GIGABYTE)
    val startGb = ((currentLimit + GIGABYTE / 2) / GIGABYTE).coerceIn(1L, maxGb)
    var gb by remember { mutableLongStateOf(startGb) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val saveFailed = stringResource(R.string.storage_limit_save_failed)
    val saveLabel = stringResource(R.string.storage_save)
    val span = (maxGb - 1).coerceAtLeast(1).toFloat()
    val fraction = if (maxGb <= 1L) 0f else ((gb - 1).toFloat() / span).coerceIn(0f, 1f)

    fun gbFor(f: Float): Long =
        if (maxGb <= 1L) 1L else (1L + round(f * (maxGb - 1)).toLong()).coerceIn(1L, maxGb)

    val limitBytes = gb * GIGABYTE
    val numbers = remember { NumberFormat.getIntegerInstance() }
    val lead = if (isDownloads) {
        val used = download?.used ?: 0L
        val freeBytes = free
        if (freeBytes != null) {
            context.getString(
                R.string.storage_limit_downloads_lead,
                formatBytes(used),
                formatBytes(freeBytes),
            )
        } else {
            context.getString(R.string.storage_limit_downloads_lead_no_free, formatBytes(used))
        }
    } else {
        val usage = previewUsage
        val estimate = usage?.estimatedBytes
        when {
            usage == null || usage.photos <= 0 -> context.getString(
                R.string.storage_limit_previews_lead_none,
            )
            estimate == null -> context.getString(
                R.string.storage_limit_previews_lead_unknown,
            )
            estimate <= limitBytes -> context.getString(
                R.string.storage_limit_previews_lead_fit,
                numbers.format(usage.photos),
                formatBytes(estimate),
            )
            else -> {
                val fit = (limitBytes.toDouble() / estimate * usage.photos).toLong()
                    .coerceIn(0L, usage.photos.toLong())
                if (fit <= 0L) {
                    context.getString(R.string.storage_limit_previews_lead_unknown)
                } else {
                    context.getString(
                        R.string.storage_limit_previews_lead_partial,
                        numbers.format(fit),
                        numbers.format(usage.photos),
                    )
                }
            }
        }
    }
    val rule = stringResource(
        if (isDownloads) R.string.storage_limit_downloads_rule else R.string.storage_limit_previews_rule,
    )

    ASheet(
        onDismiss = { if (!saving) onDismiss() },
        title = title,
        actions = {
            ABtn(
                label = saveLabel,
                onClick = {
                    scope.launch {
                        saving = true
                        error = null
                        try {
                            if (isDownloads) {
                                services.settings.setDownloadLimit(limitBytes)
                            } else {
                                services.photos.setCacheLimit(limitBytes)
                            }
                            onSaved()
                        } catch (e: Throwable) {
                            if (e is CancellationException) throw e
                            error = e.setupMessage(saveFailed)
                        } finally {
                            saving = false
                        }
                    }
                },
                full = true,
                busy = saving,
                enabled = !saving,
            )
        },
    ) {
        Text(
            text = stringResource(R.string.storage_limit_gb, gb),
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            style = Ak.type.large,
            color = Ak.colors.ink,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        ASlider(
            value = fraction,
            onValueChange = { f -> gb = gbFor(f) },
            modifier = Modifier.padding(horizontal = AkSize.gutter),
            label = stringResource(R.string.storage_limit_slider, title),
            valueText = { f -> context.getString(R.string.storage_limit_gb, gbFor(f)) },
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                stringResource(R.string.storage_limit_gb, 1L),
                style = Ak.type.cap,
                color = Ak.colors.sub,
            )
            Text(
                stringResource(R.string.storage_limit_gb, maxGb),
                style = Ak.type.cap,
                color = Ak.colors.sub,
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = lead,
            modifier = Modifier.padding(horizontal = AkSize.gutter),
            style = Ak.type.body.copy(fontWeight = FontWeight.Medium),
            color = Ak.colors.ink,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = rule,
            modifier = Modifier.padding(horizontal = AkSize.gutter),
            style = Ak.type.sub,
            color = Ak.colors.sub,
        )
        val message = error
        if (message != null) {
            Spacer(Modifier.height(12.dp))
            ANote(
                message,
                modifier = Modifier.padding(horizontal = AkSize.gutter),
                icon = AkIcon.Warn,
                tone = AkTone.Red,
            )
        }
        Spacer(Modifier.height(16.dp))
    }
}
