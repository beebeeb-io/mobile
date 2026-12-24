package io.beebeeb.drive.areas.trash

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.beebeeb.account.AccountClient
import io.beebeeb.account.BeebeebConfirm
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.TrashProgress
import io.beebeeb.drive.kit.countText
import io.beebeeb.drive.kit.dayText
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.symbol
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.ALead
import io.beebeeb.kit.AList
import io.beebeeb.kit.AProgress
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon

@Composable
internal fun TrashSummaryLine(count: Int, bytes: Long) {
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                pluralStringResource(R.plurals.trash_items, count, countText(count)),
                Modifier.alignByBaseline(),
                style = Ak.type.body.copy(fontWeight = FontWeight.SemiBold),
                color = Ak.colors.ink,
            )
            Text(
                stringResource(R.string.trash_bytes, formatSize(bytes)),
                Modifier.alignByBaseline(),
                style = Ak.type.sub,
                color = Ak.colors.sub,
            )
        }
        Text(
            stringResource(R.string.trash_note),
            Modifier.padding(top = 4.dp, bottom = 8.dp),
            style = Ak.type.sub,
            color = Ak.colors.sub,
        )
    }
}

@Composable
internal fun EmptyingNote(progress: TrashProgress) {
    val rest = if (progress.total > TrashProgress.part) {
        stringResource(R.string.trash_emptying_parts, progress.done, progress.total)
    } else {
        stringResource(R.string.trash_emptying, progress.done, progress.total)
    }
    val ink = Ak.colors.ink
    val ink2 = Ak.colors.sub
    val title = stringResource(R.string.trash_emptying_title)
    val text = remember(title, rest, ink, ink2) {
        buildAnnotatedString {
            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = ink)) { append(title) }
            append(" ")
            withStyle(SpanStyle(color = ink2)) { append(rest) }
        }
    }
    val value = if (progress.total > 0) progress.done.toFloat() / progress.total.toFloat() else null
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp)) {
        Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = Ak.type.sub, color = Ak.colors.sub)
        AProgress(Modifier.padding(top = 12.dp), value = value)
    }
}

@Composable
internal fun trashSub(item: FileItem, origins: Map<FileID, String>): String {
    val main = if (item.isFolder) {
        val count = item.itemCount ?: 0
        pluralStringResource(R.plurals.kit_items, count, countText(count))
    } else {
        formatSize(item.size)
    }
    val from = item.parent?.let { origins[it] } ?: stringResource(R.string.trash_from_files)
    val date = item.trashed?.dayText()
    return if (date != null) {
        stringResource(R.string.trash_sub, main, from, date)
    } else {
        stringResource(R.string.trash_sub_no_date, main, from)
    }
}

internal data class TrashConfirm(
    val ids: List<FileID>,
    val count: Int,
    val bytes: Long,
    val empty: Boolean,
)

/**
 * DA-0749: the proof step before anything is deleted for good: first how much goes and that it can't come back, then BeebeebConfirm when
 * the shell supplies the account, otherwise the drawn code dialog.
 */
@Composable
internal fun TrashConfirmDialog(
    dialog: TrashConfirm,
    account: AccountClient?,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val itemsText = pluralStringResource(R.plurals.trash_items, dialog.count, countText(dialog.count))
    val bold = stringResource(R.string.trash_dialog_bold, itemsText, formatSize(dialog.bytes))
    val rest = stringResource(R.string.trash_dialog_rest)
    if (account != null) {
        // A next part is a new question.
        var warned by remember(dialog) { mutableStateOf(false) }
        if (!warned) {
            ADialog(
                title = stringResource(if (dialog.empty) R.string.trash_empty_dialog_title else R.string.trash_delete_dialog_title),
                onDismiss = onDismiss,
                actions = listOf(
                    ADialogAction(label = stringResource(R.string.trash_cancel), onClick = onDismiss),
                    ADialogAction(
                        label = stringResource(if (dialog.empty) R.string.trash_empty_action else R.string.trash_delete_forever),
                        danger = true,
                        onClick = { warned = true },
                    ),
                ),
            ) {
                Text(bold, style = Ak.type.body.copy(fontWeight = FontWeight.SemiBold), color = Ak.colors.ink)
                Text(rest, Modifier.padding(top = 8.dp), style = Ak.type.sub, color = Ak.colors.sub)
            }
            return
        }
        val title = if (dialog.empty) {
            stringResource(R.string.trash_confirm_empty_title)
        } else if (dialog.count == 1) {
            stringResource(R.string.trash_confirm_delete_one)
        } else {
            stringResource(R.string.trash_confirm_delete_many)
        }
        BeebeebConfirm(
            account = account,
            title = title,
            onConfirmed = onConfirm,
            onCancel = onDismiss,
        )
        return
    }
    TrashProof(
        title = stringResource(if (dialog.empty) R.string.trash_empty_dialog_title else R.string.trash_delete_dialog_title),
        actionLabel = stringResource(if (dialog.empty) R.string.trash_empty_action else R.string.trash_delete_forever),
        bold = bold,
        rest = rest,
        codeLabel = stringResource(R.string.trash_code_label),
        cancelLabel = stringResource(R.string.trash_cancel),
        onDismiss = onDismiss,
        onConfirm = { onConfirm("") },
    )
}

/** DA-0748: what can be done with one item: restore, look at its details, or delete it for good. */
@Composable
internal fun TrashSheet(
    item: FileItem,
    origins: Map<FileID, String>,
    onDismiss: () -> Unit,
    onRestore: () -> Unit,
    onDetails: () -> Unit,
    onDelete: () -> Unit,
) {
    ASheet(
        onDismiss = onDismiss,
        title = item.name,
        sub = trashSub(item, origins),
        lead = ALead.Tile(item.symbol),
    ) {
        AList {
            item {
                ARow(
                    title = stringResource(R.string.trash_restore),
                    lead = ALead.Icon(AkIcon.Restore),
                    onClick = onRestore,
                )
            }
            item {
                ARow(
                    title = stringResource(R.string.trash_details),
                    lead = ALead.Icon(AkIcon.Info),
                    onClick = onDetails,
                )
            }
            item {
                ARow(
                    title = stringResource(R.string.trash_delete_forever),
                    lead = ALead.Icon(AkIcon.Trash),
                    danger = true,
                    onClick = onDelete,
                )
            }
        }
    }
}
