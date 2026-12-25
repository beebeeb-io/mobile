package io.beebeeb.drive.kit

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.ConflictChoice
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ACheckRow
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.AList
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ANote
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone

/**
 * DA-0429: a file changed in two places at once. Shows both versions with device, time and size, and three
 * choices: Keep both, Keep this phone's, and Keep the other device's. With more than one file, a box sets the
 * same choice for all of them. Whatever is chosen, the other version stays in Version history.
 */
@Composable
fun TwoVersionsSheet(
    name: String,
    mineValue: String,
    theirsValue: String,
    onDismiss: () -> Unit,
    choose: (ConflictChoice) -> Unit,
    note: String = stringResource(R.string.actions_two_versions_note),
    mineLabel: String = stringResource(R.string.actions_this_phone),
    device: String? = null,
    busy: ConflictChoice? = null,
    error: String? = null,
    all: Int = 0,
    allOn: Boolean = false,
    onAllChange: (Boolean) -> Unit = {},
    cancel: (() -> Unit)? = null,
) {
    val otherLabel = when {
        device == null -> stringResource(R.string.actions_keep_one_here)
        device == "Another device" -> stringResource(R.string.actions_keep_other)
        else -> stringResource(R.string.actions_keep_device, device)
    }
    val theirsTitle = device ?: stringResource(R.string.actions_already_here)
    val working = busy != null

    ASheet(
        onDismiss = onDismiss,
        title = stringResource(R.string.actions_two_versions),
    ) {
        AList {
            item {
                ARow(
                    title = name,
                    lead = ALead.Tile(AkIcon.Doc),
                    sub = note,
                    wrap = true,
                )
            }
        }
        AGroup {
            item { ARow(title = mineLabel, sub = mineValue) }
            item { ARow(title = theirsTitle, sub = theirsValue) }
        }
        if (all > 1) {
            ACheckRow(
                title = stringResource(R.string.actions_do_for_all, all),
                checked = allOn,
                onCheckedChange = onAllChange,
                enabled = !working,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        if (error != null) {
            ANote(error, Modifier.fillMaxWidth(), icon = AkIcon.Warn, tone = AkTone.Red)
        }
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = AkSize.gutter, vertical = 12.dp),
        ) {
            ABtn(
                label = stringResource(R.string.actions_keep_both),
                onClick = { choose(ConflictChoice.KeepBoth) },
                enabled = !working,
                busy = busy == ConflictChoice.KeepBoth,
                full = true,
            )
            ABtn(
                label = stringResource(R.string.actions_keep_this_phone),
                onClick = { choose(ConflictChoice.Overwrite) },
                kind = ABtnKind.Text,
                enabled = !working,
                busy = busy == ConflictChoice.Overwrite,
                full = true,
            )
            ABtn(
                label = otherLabel,
                onClick = { choose(ConflictChoice.Skip) },
                kind = ABtnKind.Text,
                enabled = !working,
                busy = busy == ConflictChoice.Skip,
                full = true,
            )
            if (cancel != null) {
                ABtn(
                    label = stringResource(R.string.actions_cancel),
                    onClick = cancel,
                    kind = ABtnKind.Text,
                    enabled = !working,
                    full = true,
                )
            }
        }
    }
}
