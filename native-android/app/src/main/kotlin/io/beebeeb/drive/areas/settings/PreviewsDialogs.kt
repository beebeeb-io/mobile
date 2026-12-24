package io.beebeeb.drive.areas.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.setup.formatBytes
import io.beebeeb.drive.areas.setup.previewFormatName
import io.beebeeb.drive.areas.setup.previewSizeName
import io.beebeeb.drive.core.PreviewSettings
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import java.text.NumberFormat

@Composable
internal fun ApplyPreviewsDialog(
    settings: PreviewSettings,
    photoCount: Int,
    newEstimate: Long?,
    oldEstimate: Long?,
    skipped: Int,
    onMobile: Boolean,
    saving: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val numbers = NumberFormat.getIntegerInstance()
    val names = "${previewSizeName(settings.pixels)} ${previewFormatName(settings.format)}"
    val short = photoCount <= 0
    val title = if (short) {
        stringResource(R.string.previews_apply_title_short, names)
    } else {
        stringResource(R.string.previews_apply_title, names, numbers.format(photoCount))
    }
    val body: AnnotatedString = if (newEstimate != null && oldEstimate != null) {
        val full = stringResource(
            R.string.previews_apply_text,
            formatBytes(newEstimate),
            formatBytes(oldEstimate),
        )
        val cut = full.indexOf(". ").let { if (it >= 0) it + 1 else -1 }
        buildAnnotatedString {
            if (cut > 0) {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(full.substring(0, cut)) }
                append(full.substring(cut))
            } else {
                append(full)
            }
        }
    } else {
        AnnotatedString(stringResource(R.string.previews_apply_text_rest))
    }
    ADialog(
        title = title,
        icon = AkIcon.Photo,
        text = null,
        onDismiss = { if (!saving) onCancel() },
        actions = listOf(
            ADialogAction(
                label = stringResource(R.string.previews_cancel),
                enabled = !saving,
                onClick = onCancel,
            ),
            ADialogAction(
                label = if (short) {
                    stringResource(R.string.previews_apply_button_short)
                } else {
                    stringResource(R.string.previews_apply_button, numbers.format(photoCount))
                },
                busy = saving,
                onClick = onConfirm,
            ),
        ),
    ) {
        Text(body, style = Ak.type.body, color = Ak.colors.ink2)
        if (onMobile) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.previews_apply_note),
                style = Ak.type.sub,
                color = Ak.colors.sub,
            )
        }
        if (skipped > 0) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.previews_apply_skipped, skipped),
                style = Ak.type.sub,
                color = Ak.colors.sub,
            )
        }
    }
}

@Composable
internal fun RebuildPreviewsDialog(
    photoCount: Int,
    estimate: Long?,
    saving: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val numbers = NumberFormat.getIntegerInstance()
    val short = photoCount <= 0
    ADialog(
        title = if (short) {
            stringResource(R.string.previews_rebuild_title_short)
        } else {
            stringResource(R.string.previews_rebuild_title, numbers.format(photoCount))
        },
        text = if (estimate != null) {
            stringResource(R.string.previews_rebuild_text, formatBytes(estimate))
        } else {
            stringResource(R.string.previews_rebuild_text_unknown)
        },
        icon = AkIcon.Photo,
        onDismiss = { if (!saving) onCancel() },
        actions = listOf(
            ADialogAction(
                label = stringResource(R.string.previews_cancel),
                enabled = !saving,
                onClick = onCancel,
            ),
            ADialogAction(
                label = stringResource(R.string.previews_rebuild_button),
                busy = saving,
                onClick = onConfirm,
            ),
        ),
    )
}

@Composable
internal fun TurnOffPreviewsDialog(
    saving: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    ADialog(
        title = stringResource(R.string.previews_turn_off_title),
        text = stringResource(R.string.previews_turn_off_text),
        onDismiss = { if (!saving) onCancel() },
        actions = listOf(
            ADialogAction(
                label = stringResource(R.string.previews_cancel),
                enabled = !saving,
                onClick = onCancel,
            ),
            ADialogAction(
                label = stringResource(R.string.previews_turn_off_button),
                danger = true,
                busy = saving,
                onClick = onConfirm,
            ),
        ),
    )
}
