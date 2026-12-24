package io.beebeeb.drive.areas.save

import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AList
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ARow
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import kotlinx.coroutines.delay

/** DA-0903: saving. As high as its content; Cancel stops what was started; putting it away lets the upload go on. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SaveSavingSheet(vm: SaveViewModel, ui: SaveUi, onDismiss: () -> Unit) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = {
            vm.dismissSaving()
            onDismiss()
        },
        sheetState = state,
        containerColor = Ak.colors.sheet,
        contentColor = Ak.colors.ink,
        shape = RoundedCornerShape(topStart = AkSize.cornerSheet, topEnd = AkSize.cornerSheet),
        scrimColor = Ak.colors.scrim,
        tonalElevation = 0.dp,
        dragHandle = { SaveHandle() },
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars),
        ) {
            Text(
                stringResource(R.string.save_saving_to, ui.folderName),
                style = Ak.type.sheet,
                color = Ak.colors.ink,
                modifier = Modifier
                    .padding(start = AkSize.gutter, top = 4.dp, end = AkSize.gutter, bottom = 12.dp)
                    .semantics { heading() },
            )
            AList {
                ui.rows.forEach { row ->
                    item {
                        ARow(
                            title = row.name,
                            sub = row.sub,
                            lead = ALead.Tile(row.symbol),
                            progress = row.progress,
                        )
                    }
                }
            }
            ABtn(
                label = stringResource(R.string.save_cancel),
                onClick = { vm.cancelSaving() },
                kind = ABtnKind.Tonal,
                modifier = Modifier.padding(horizontal = AkSize.gutter, vertical = 12.dp),
                full = true,
            )
        }
    }
}

/** DA-0904: saved. Closes itself after a moment (longer with TalkBack); a swipe, back or tap closes it sooner. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SaveSavedSheet(ui: SaveUi, onClose: () -> Unit) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val waitMillis = recommendedWait(context)
    LaunchedEffect(Unit) {
        delay(waitMillis)
        onClose()
    }
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = state,
        containerColor = Ak.colors.sheet,
        contentColor = Ak.colors.ink,
        shape = RoundedCornerShape(topStart = AkSize.cornerSheet, topEnd = AkSize.cornerSheet),
        scrimColor = Ak.colors.scrim,
        tonalElevation = 0.dp,
        dragHandle = { SaveHandle() },
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars),
        ) {
            Text(
                stringResource(R.string.save_saved),
                style = Ak.type.sheet,
                color = Ak.colors.ink,
                modifier = Modifier
                    .padding(start = AkSize.gutter, top = 4.dp, end = AkSize.gutter, bottom = 12.dp)
                    .semantics { heading() },
            )
            AList {
                item {
                    ARow(
                        title = ui.savedLine,
                        lead = ALead.Tile(AkIcon.Check, tone = AkTone.Green),
                        wrap = true,
                        cut = io.beebeeb.kit.ACut.End,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SaveHandle() {
    Box(Modifier.fillMaxWidth().height(28.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(width = 36.dp, height = 4.dp).background(Ak.colors.ink.copy(alpha = 0.2f), CircleShape))
    }
}

/** 1.2 s normally; with TalkBack the time Android asks for the read-out, plus the same moment. */
private fun recommendedWait(context: Context): Long {
    val base = 1200L
    val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return base
    if (!manager.isEnabled || !manager.isTouchExplorationEnabled) return base
    if (android.os.Build.VERSION.SDK_INT < 29) return base
    return base + manager.getRecommendedTimeoutMillis(
        base.toInt(),
        AccessibilityManager.FLAG_CONTENT_CONTROLS or AccessibilityManager.FLAG_CONTENT_TEXT,
    )
}

/** DA-0905: app lock is on and the prompt was cancelled or failed, or the phone has no screen lock any more. */
@Composable
fun UnlockDialog(busy: Boolean, onCancel: () -> Unit, onUnlock: () -> Unit) {
    ADialog(
        title = stringResource(R.string.save_unlock_title),
        onDismiss = onCancel,
        icon = AkIcon.Lock,
        text = stringResource(R.string.save_unlock_text),
        actions = listOf(
            ADialogAction(label = stringResource(R.string.save_cancel), onClick = onCancel),
            ADialogAction(label = stringResource(R.string.save_unlock), enabled = !busy, busy = busy, onClick = onUnlock),
        ),
    )
}

/** DA-0905 second half: the phone has no screen lock (the words of DA-0009), with Cancel and a way to Android's settings. */
@Composable
fun NoLockDialog(onCancel: () -> Unit, onSettings: () -> Unit) {
    ADialog(
        title = stringResource(R.string.save_no_lock_title),
        onDismiss = onCancel,
        icon = AkIcon.Lock,
        text = stringResource(R.string.save_no_lock_text),
        actions = listOf(
            ADialogAction(label = stringResource(R.string.save_cancel), onClick = onCancel),
            ADialogAction(label = stringResource(R.string.save_no_lock_settings), onClick = onSettings),
        ),
    )
}

/** DA-0906: signed out, or no keys on this phone yet. Sign in opens our sign-in in this task. */
@Composable
fun SignInDialog(onCancel: () -> Unit, onSignIn: () -> Unit) {
    ADialog(
        title = stringResource(R.string.save_signin_title),
        onDismiss = onCancel,
        icon = AkIcon.People,
        text = stringResource(R.string.save_signin_text),
        actions = listOf(
            ADialogAction(label = stringResource(R.string.save_cancel), onClick = onCancel),
            ADialogAction(label = stringResource(R.string.save_signin), onClick = onSignIn),
        ),
    )
}

/** DA-0907: the other app gave no file we can open. */
@Composable
fun UnreadableDialog(onOk: () -> Unit) {
    ADialog(
        title = stringResource(R.string.save_unreadable_title),
        onDismiss = onOk,
        icon = AkIcon.Doc,
        text = stringResource(R.string.save_unreadable_text),
        actions = listOf(ADialogAction(label = stringResource(R.string.save_ok), onClick = onOk)),
    )
}

/** DA-0908: saving failed. Try again uses the encrypted copy still on the phone; Cancel deletes it. */
@Composable
fun FailedDialog(onCancel: () -> Unit, onRetry: () -> Unit) {
    ADialog(
        title = stringResource(R.string.save_failed_title),
        onDismiss = onCancel,
        icon = AkIcon.Warn,
        text = stringResource(R.string.save_failed_text),
        actions = listOf(
            ADialogAction(label = stringResource(R.string.save_cancel), onClick = onCancel),
            ADialogAction(label = stringResource(R.string.save_try_again), onClick = onRetry),
        ),
    )
}

/** DA-0908b: storage is full. Checked before anything is encrypted. */
@Composable
fun StorageFullDialog(onOk: () -> Unit) {
    ADialog(
        title = stringResource(R.string.save_storage_title),
        onDismiss = onOk,
        icon = AkIcon.Warn,
        text = stringResource(R.string.save_storage_text),
        actions = listOf(ADialogAction(label = stringResource(R.string.save_ok), onClick = onOk)),
    )
}
