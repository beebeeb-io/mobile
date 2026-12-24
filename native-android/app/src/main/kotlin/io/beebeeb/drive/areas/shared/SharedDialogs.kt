package io.beebeeb.drive.areas.shared

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.beebeeb.drive.R
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.ADialogRows
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.ARadioRow
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import java.time.Instant
import kotlin.math.abs

/**
 * DA-0515: the key of the person who sent the invite changed since we last spoke. Compare first, or share anyway.
 * The buttons are stacked, as drawn; the dialog closes on back or outside only when no action runs.
 */
@Composable
internal fun KeyWarningDialog(
    contact: String,
    busy: Boolean,
    onCompare: () -> Unit,
    onShareAnyway: () -> Unit,
    onCancel: () -> Unit,
) {
    Dialog(
        onDismissRequest = { if (!busy) onCancel() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 328.dp)
                    .background(Ak.colors.sheet, RoundedCornerShape(AkSize.cornerSheet))
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                AIcon(AkIcon.Warn, size = 32.dp, tint = Ak.colors.amberDeep)
                Text(
                    text = stringResource(R.string.shared_key_changed_title),
                    modifier = Modifier.padding(top = 12.dp),
                    color = Ak.colors.ink,
                    style = Ak.type.title,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = stringResource(R.string.shared_key_changed_text, contact),
                    modifier = Modifier.padding(top = 8.dp),
                    color = Ak.colors.sub,
                    style = Ak.type.sub,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(20.dp))
                ABtn(
                    label = stringResource(R.string.shared_compare),
                    onClick = onCompare,
                    enabled = !busy,
                    full = true,
                )
                Spacer(Modifier.height(8.dp))
                ABtn(
                    label = stringResource(R.string.shared_share_anyway),
                    onClick = onShareAnyway,
                    kind = ABtnKind.Text,
                    enabled = !busy,
                    full = true,
                )
                Spacer(Modifier.height(4.dp))
                ABtn(
                    label = stringResource(R.string.shared_cancel),
                    onClick = onCancel,
                    kind = ABtnKind.Text,
                    enabled = !busy,
                    full = true,
                )
            }
        }
    }
}

/** DA-0506: how long a folder link stays open: in 1 day, in 7 days, in 30 days or never. */
@Composable
internal fun LinkExpiryDialog(
    now: Instant,
    expires: Instant?,
    onDismiss: () -> Unit,
    onPick: (Int?) -> Unit,
) {
    val current = expiryBucket(expires, now)
    val options = listOf<Int?>(24, 168, 720, null)
    ADialog(
        title = stringResource(R.string.shared_change_expiry),
        onDismiss = onDismiss,
        actions = listOf(ADialogAction(label = stringResource(R.string.shared_cancel), onClick = onDismiss)),
    ) {
        ADialogRows {
            for (hours in options) {
                ARadioRow(
                    title = stringResource(expiryHoursLabel(hours)),
                    selected = current == hours,
                    onClick = { onPick(hours) },
                )
            }
        }
    }
}

private fun expiryHoursLabel(hours: Int?): Int = when (hours) {
    24 -> R.string.shared_in_1_day
    168 -> R.string.shared_in_7_days
    720 -> R.string.shared_in_30_days
    else -> R.string.shared_never
}

/** The bucket a link's expiry is nearest to, so the dialog shows the choice that was made. */
internal fun expiryBucket(expires: Instant?, now: Instant): Int? {
    if (expires == null) return null
    val hours = (expires.toEpochMilliseconds() - now.toEpochMilliseconds()) / 3_600_000.0
    return listOf(24, 168, 720).minByOrNull { abs(it - hours) }
}
