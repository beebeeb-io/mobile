package io.beebeeb.drive.areas.settings

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.setup.DarkHint
import io.beebeeb.drive.areas.setup.formatBytes
import io.beebeeb.drive.areas.setup.previewFormatName
import io.beebeeb.drive.areas.setup.previewSizeName
import io.beebeeb.drive.core.PreviewSettings
import io.beebeeb.drive.core.PreviewUsage
import io.beebeeb.drive.core.RebuildState
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.ANote
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASeg
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.AThumb
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import java.text.NumberFormat

@Composable
internal fun SamplePhoto(
    image: ByteArray?,
    empty: Boolean,
    error: String?,
    hint: String?,
    compareEnabled: Boolean,
    onCompare: () -> Unit,
) {
    val bitmap = remember(image) {
        image?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }.getOrNull() }
    }
    Box(
        Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 12.dp).height(220.dp),
    ) {
        if (bitmap != null) {
            AThumb(
                modifier = Modifier.fillMaxSize(),
                size = null,
                radius = 16.dp,
                spoken = stringResource(R.string.setup_previews_sample),
            ) {
                Image(
                    bitmap,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }
        } else {
            Box(
                Modifier.fillMaxSize().clip(RoundedCornerShape(16.dp)).background(Ak.colors.tile),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = when {
                        error != null -> error
                        empty -> stringResource(R.string.previews_sample_empty)
                        else -> stringResource(R.string.previews_sample_failed)
                    },
                    modifier = Modifier.padding(horizontal = 24.dp),
                    style = Ak.type.sub,
                    color = Ak.colors.sub,
                )
            }
        }
        if (bitmap != null) {
            ABtn(
                label = stringResource(R.string.previews_compare),
                onClick = onCompare,
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                kind = ABtnKind.Outline,
                size = ABtnSize.Small,
                enabled = compareEnabled,
            )
            if (hint != null) {
                Box(
                    Modifier.align(Alignment.BottomStart).padding(8.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.55f)),
                ) { DarkHint(hint) }
            }
        }
    }
}

@Composable
internal fun ChoiceSegs(
    current: PreviewSettings,
    enabled: Boolean,
    canHeic: Boolean,
    onPick: (PreviewSettings) -> Unit,
) {
    val sizes = PreviewSettings.sizes
    val sizeIndex = sizes.indexOf(current.pixels).coerceAtLeast(0)
    val formats = if (canHeic) {
        listOf(PreviewSettings.Format.Heic, PreviewSettings.Format.Jpeg)
    } else {
        listOf(PreviewSettings.Format.Jpeg)
    }
    val formatIndex = formats.indexOf(current.format).coerceAtLeast(0)
    Column(Modifier.padding(horizontal = AkSize.gutter, vertical = 8.dp)) {
        Text(
            text = stringResource(R.string.previews_size),
            style = Ak.type.label,
            color = Ak.colors.sub,
        )
        Spacer(Modifier.height(6.dp))
        ASeg(
            items = sizes.map { previewSizeName(it) },
            selected = sizeIndex,
            onSelect = { index ->
                val next = sizes[index]
                if (next != current.pixels) onPick(current.copy(pixels = next))
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.previews_format),
            style = Ak.type.label,
            color = Ak.colors.sub,
        )
        Spacer(Modifier.height(6.dp))
        ASeg(
            items = formats.map { previewFormatName(it) },
            selected = formatIndex,
            onSelect = { index ->
                val next = formats[index]
                if (next != current.format) onPick(current.copy(format = next))
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled && canHeic,
        )
    }
}

@Composable
internal fun UsesGroup(
    usage: PreviewUsage?,
    usageError: String?,
    loading: Boolean,
    current: PreviewSettings,
    numbers: NumberFormat,
    onRetry: () -> Unit,
) {
    AGroup(
        title = stringResource(R.string.previews_uses_group),
        footer = stringResource(R.string.previews_uses_footer),
    ) {
        item {
            Column(Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 12.dp)) {
                when {
                    loading && usage == null -> ASkeleton(rows = 3)
                    usageError != null -> {
                        ANote(usageError, icon = AkIcon.Warn, tone = AkTone.Amber)
                        Spacer(Modifier.height(8.dp))
                        ABtn(
                            label = stringResource(R.string.storage_try_again),
                            onClick = onRetry,
                            kind = ABtnKind.Tonal,
                            size = ABtnSize.Small,
                        )
                    }
                    usage == null || usage.photos <= 0 -> Text(
                        stringResource(R.string.previews_uses_none),
                        style = Ak.type.sub,
                        color = Ak.colors.sub,
                    )
                    else -> {
                        val estimate = usage.estimatedBytes
                        Text(
                            text = stringResource(
                                R.string.previews_uses_estimate,
                                if (estimate != null) formatBytes(estimate) else "—",
                            ),
                            style = Ak.type.title,
                            color = Ak.colors.ink,
                        )
                        if (estimate != null) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                stringResource(
                                    R.string.previews_uses_line,
                                    numbers.format(usage.photos),
                                    "${previewSizeName(current.pixels)} ${previewFormatName(current.format)}",
                                    formatBytes(estimate / usage.photos),
                                ),
                                style = Ak.type.sub,
                                color = Ak.colors.sub,
                            )
                        }
                    }
                }
            }
        }
        if (usage != null && usage.photos > 0 && usage.estimatedBytes != null) {
            item {
                ARow(
                    title = stringResource(R.string.previews_uses_previews),
                    value = formatBytes(usage.estimatedBytes),
                )
            }
        }
    }
}

@Composable
internal fun OnPhoneGroup(
    usage: PreviewUsage?,
    numbers: NumberFormat,
    onStorage: () -> Unit,
) {
    val fit = usage?.let { u ->
        val estimate = u.estimatedBytes
        if (estimate != null && estimate > u.cacheLimit && u.photos > 0) {
            val count = (u.cacheLimit.toDouble() / estimate * u.photos).toLong()
                .coerceIn(0L, u.photos.toLong())
            stringResource(
                R.string.previews_phone_over,
                numbers.format(count),
                numbers.format(u.photos),
            )
        } else {
            stringResource(R.string.previews_phone_fit)
        }
    }
    AGroup(
        title = stringResource(R.string.previews_phone_group),
        footer = fit ?: stringResource(R.string.previews_phone_fit),
    ) {
        if (usage != null) {
            item {
                ARow(
                    title = stringResource(
                        R.string.previews_phone_limit,
                        formatBytes(usage.cacheBytes),
                        formatBytes(usage.cacheLimit),
                    ),
                    sub = stringResource(R.string.previews_phone_storage),
                    onClick = onStorage,
                )
            }
            if (usage.skipped > 0) {
                item {
                    ANote(
                        stringResource(R.string.previews_skipped, usage.skipped),
                        modifier = Modifier.padding(horizontal = AkSize.gutter, vertical = 8.dp),
                        icon = AkIcon.Info,
                    )
                }
            }
        }
    }
}

@Composable
internal fun RebuildStatus(
    state: RebuildState,
    numbers: NumberFormat,
    onStop: () -> Unit,
    onRest: () -> Unit,
) {
    val title = when (state.phase) {
        RebuildState.Phase.Running -> stringResource(R.string.previews_run_making)
        RebuildState.Phase.Stopped -> stringResource(R.string.previews_run_stopped)
        RebuildState.Phase.Partial -> stringResource(R.string.previews_run_partial)
        RebuildState.Phase.Done -> stringResource(R.string.previews_run_done)
        RebuildState.Phase.Idle -> return
    }
    val count = if (state.failed > 0) {
        stringResource(
            R.string.previews_run_state_failed,
            numbers.format(state.done),
            numbers.format(state.total),
            state.failed,
        )
    } else {
        stringResource(
            R.string.previews_run_state,
            numbers.format(state.done),
            numbers.format(state.total),
        )
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 12.dp)) {
        Text(title, style = Ak.type.body, color = Ak.colors.ink)
        Spacer(Modifier.height(2.dp))
        Text(count, style = Ak.type.sub, color = Ak.colors.sub)
        Spacer(Modifier.height(12.dp))
        when (state.phase) {
            RebuildState.Phase.Running -> ABtn(
                label = stringResource(R.string.previews_run_stop),
                onClick = onStop,
                kind = ABtnKind.Outline,
                size = ABtnSize.Small,
            )
            RebuildState.Phase.Stopped -> ABtn(
                label = stringResource(R.string.previews_run_again),
                onClick = onRest,
                kind = ABtnKind.Outline,
                size = ABtnSize.Small,
            )
            RebuildState.Phase.Partial -> ABtn(
                label = stringResource(R.string.previews_run_rest),
                onClick = onRest,
                kind = ABtnKind.Outline,
                size = ABtnSize.Small,
            )
            else -> Unit
        }
    }
}

@Composable
internal fun sampleHint(
    current: PreviewSettings,
    usage: PreviewUsage?,
    original: Long?,
    size: Long?,
): String? {
    val originalBytes = original ?: return null
    val estimate = usage?.estimatedBytes
    val previewSize = size ?: if (usage != null && usage.photos > 0 && estimate != null) {
        estimate / usage.photos
    } else {
        return null
    }
    return stringResource(
        R.string.previews_hint,
        previewSizeName(current.pixels),
        previewFormatName(current.format),
        formatBytes(previewSize),
        formatBytes(originalBytes),
    )
}
