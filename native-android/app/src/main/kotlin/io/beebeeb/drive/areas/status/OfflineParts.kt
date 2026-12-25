package io.beebeeb.drive.areas.status

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.kit.countText
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize

/** DA-0120: nothing is kept on this phone. The dots of the menu stand inside the sentence. */
@Composable
fun OfflineEmptyBody() {
    val before = stringResource(R.string.status_offline_empty_before)
    val dots = stringResource(R.string.status_offline_empty_dots)
    val after = stringResource(R.string.status_offline_empty_after)
    val spoken = stringResource(R.string.status_offline_empty_spoken)
    val annotated = remember(before, dots, after) {
        buildAnnotatedString {
            append(before)
            appendInlineContent("dots", dots)
            append(after)
        }
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(52.dp).clip(RoundedCornerShape(AkSize.cornerBlock)).background(Ak.colors.tile),
            contentAlignment = Alignment.Center,
        ) {
            AIcon(AkIcon.DownloadCircle, size = 24.dp, tint = Ak.colors.glyph)
        }
        Text(
            stringResource(R.string.status_offline_empty_title),
            Modifier.padding(top = 16.dp).semantics { heading() },
            style = Ak.type.head.copy(fontWeight = FontWeight.Bold),
            color = Ak.colors.ink,
            textAlign = TextAlign.Center,
        )
        Text(
            annotated,
            Modifier.padding(top = 8.dp).clearAndSetSemantics { contentDescription = spoken },
            style = Ak.type.sub,
            color = Ak.colors.sub,
            textAlign = TextAlign.Center,
            inlineContent = mapOf(
                "dots" to InlineTextContent(
                    Placeholder(
                        width = 18.sp,
                        height = 20.sp,
                        placeholderVerticalAlign = PlaceholderVerticalAlign.Center,
                    ),
                ) {
                    AIcon(AkIcon.MoreH, Modifier.fillMaxSize(), size = 18.dp, tint = Ak.colors.sub)
                },
            ),
        )
    }
}

/** DA-0715: "Remove all from this phone?" */
@Composable
fun OfflineRemoveAllDialog(busy: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    ADialog(
        title = stringResource(R.string.status_offline_remove_all_title),
        onDismiss = onDismiss,
        text = stringResource(R.string.status_offline_remove_all_text),
        actions = listOf(
            ADialogAction(label = stringResource(R.string.status_offline_cancel), onClick = onDismiss),
            ADialogAction(
                label = stringResource(R.string.status_offline_remove_all_confirm),
                danger = true,
                enabled = !busy,
                onClick = onConfirm,
            ),
        ),
    )
}

@Composable
internal fun offlineStatus(ready: Int, loading: Int, failed: Int): String {
    val parts = ArrayList<String>()
    if (ready > 0) parts.add(pluralStringResource(R.plurals.status_offline_up_to_date, ready, countText(ready)))
    if (loading > 0) parts.add(stringResource(R.string.status_offline_downloading, countText(loading)))
    if (failed > 0) parts.add(stringResource(R.string.status_offline_could_not_download, countText(failed)))
    return parts.joinToString(", ")
}

/** The row's own line: "Original · 30.9 MB", "212 items · 280 MB", or null for the kit's own line while loading. */
@Composable
internal fun offlineSubtitle(item: FileItem): String? {
    if (!item.isFolder && item.offline !is OfflineState.Ready) return null
    val size = formatSize(item.size)
    return when {
        item.isFolder -> {
            val count = item.itemCount ?: 0
            pluralStringResource(R.plurals.status_offline_folder_items, count, countText(count), size)
        }
        item.kind == FileKind.Image || item.kind == FileKind.Video || item.kind == FileKind.Raw ->
            stringResource(R.string.status_offline_sub_original, size)
        else -> size
    }
}
