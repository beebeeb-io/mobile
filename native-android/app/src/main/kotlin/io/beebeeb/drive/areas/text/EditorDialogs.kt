package io.beebeeb.drive.areas.text

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import io.beebeeb.drive.R
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkSize

/**
 * DA-1525: the editor has changes that were not saved. Three buttons under each other: Save in amber, Discard
 * changes in red, Keep editing. A tap outside or back keeps editing, with the caret where it was.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EditorUnsavedDialog(
    onSave: () -> Unit,
    onDiscard: () -> Unit,
    onKeepEditing: () -> Unit,
) {
    val c = Ak.colors
    val title = stringResource(R.string.text_editor_unsaved_title)
    BasicAlertDialog(
        onDismissRequest = onKeepEditing,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(c.scrim)
                .pointerInput(Unit) { detectTapGestures { onKeepEditing() } }
                .safeDrawingPadding()
                .padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .widthIn(max = 328.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AkSize.cornerSheet))
                    .background(c.sheet)
                    .semantics { paneTitle = title }
                    .pointerInput(Unit) { detectTapGestures {} }
                    .padding(vertical = 24.dp),
            ) {
                val side = Modifier.padding(horizontal = 24.dp)
                Text(title, side.semantics { heading() }, style = Ak.type.title)
                Text(
                    stringResource(R.string.text_editor_unsaved_text),
                    side.padding(top = 8.dp),
                    color = c.ink2,
                    style = Ak.type.sub.copy(fontSize = 15.sp, lineHeight = 22.sp),
                )
                Column(
                    side.padding(top = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ABtn(label = stringResource(R.string.text_editor_save), onClick = onSave, full = true)
                    ABtn(
                        label = stringResource(R.string.text_editor_discard_changes),
                        onClick = onDiscard,
                        kind = ABtnKind.Danger,
                        full = true,
                    )
                    ABtn(
                        label = stringResource(R.string.text_editor_keep_editing),
                        onClick = onKeepEditing,
                        kind = ABtnKind.Tonal,
                        full = true,
                    )
                }
            }
        }
    }
}

/** A save that did not work, in the error's own words. When it can be kept as a new file, the dialog says so. */
@Composable
internal fun EditorFailureDialog(
    title: String,
    text: String,
    asNew: Boolean,
    onDismiss: () -> Unit,
    onAsNew: () -> Unit,
) {
    val actions = if (asNew) {
        listOf(
            ADialogAction(label = stringResource(R.string.text_cancel), onClick = onDismiss),
            ADialogAction(label = stringResource(R.string.text_editor_save_as_new), onClick = onAsNew),
        )
    } else {
        listOf(ADialogAction(label = stringResource(R.string.text_ok), onClick = onDismiss))
    }
    ADialog(
        title = title,
        text = text,
        onDismiss = onDismiss,
        actions = actions,
    )
}
