package io.beebeeb.drive.areas.sharing

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import io.beebeeb.drive.R
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AField
import io.beebeeb.kit.AFieldKind
import io.beebeeb.kit.ARadioRow

internal enum class ShareDialog { Who, Expiry, Password, Upload, Label }

internal data class Choice(
    val label: String,
    val sub: String? = null,
    val selected: Boolean,
    val pick: () -> Unit,
)

internal const val SHARE_GB = 1_000_000_000L

@Composable
internal fun RadioDialog(title: String, onDismiss: () -> Unit, options: List<Choice>) {
    ADialog(
        title = title,
        onDismiss = onDismiss,
        actions = listOf(
            ADialogAction(
                label = stringResource(R.string.share_cancel),
                onClick = onDismiss,
            ),
        ),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            for (option in options) {
                ARadioRow(
                    title = option.label,
                    sub = option.sub,
                    selected = option.selected,
                    onClick = {
                        option.pick()
                        onDismiss()
                    },
                )
            }
        }
    }
}

@Composable
internal fun SharePasswordDialog(
    canRemove: Boolean,
    initial: String,
    trim: Boolean,
    onSet: (String) -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(initial) { mutableStateOf(initial) }
    val value = if (trim) draft.trim() else draft
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val valid = value.length >= 4 && value.isNotBlank()
    fun set() {
        if (valid) onSet(value)
    }
    val actions = buildList {
        add(ADialogAction(label = stringResource(R.string.share_cancel), onClick = onDismiss))
        if (canRemove) {
            add(ADialogAction(label = stringResource(R.string.share_remove_password), onClick = onRemove))
        }
        add(ADialogAction(
            label = stringResource(R.string.share_set_password),
            enabled = valid,
            onClick = { set() },
        ))
    }
    ADialog(
        title = stringResource(R.string.share_password_title),
        text = stringResource(R.string.share_password_text),
        onDismiss = onDismiss,
        actions = actions,
    ) {
        AField(
            value = draft,
            onValueChange = { draft = it },
            label = stringResource(R.string.share_password),
            kind = AFieldKind.Password,
            hint = stringResource(R.string.share_password_hint),
            imeAction = ImeAction.Done,
            onImeAction = { set() },
            focusRequester = focus,
            autofill = false,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun ShareLabelDialog(
    initial: String,
    onSet: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(initial) { mutableStateOf(initial) }
    fun save() {
        onSet(draft.trim().take(60))
    }
    val actions = listOf(
        ADialogAction(label = stringResource(R.string.share_cancel), onClick = onDismiss),
        ADialogAction(label = stringResource(R.string.share_save), onClick = { save() }),
    )
    ADialog(
        title = stringResource(R.string.share_label),
        onDismiss = onDismiss,
        actions = actions,
    ) {
        AField(
            value = draft,
            onValueChange = { draft = it.take(60) },
            label = stringResource(R.string.share_label),
            maxLength = 60,
            imeAction = ImeAction.Done,
            onImeAction = { save() },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun expiryTitle(hours: Int?): String = stringResource(expiryRes(hours))

internal fun expiryRes(hours: Int?): Int = when (hours) {
    24 -> R.string.share_in_1_day
    168 -> R.string.share_in_7_days
    null -> R.string.share_never
    else -> R.string.share_in_30_days
}

@Composable
internal fun uploadLimitTitle(bytes: Long?): String = stringResource(uploadRes(bytes))

internal fun uploadRes(bytes: Long?): Int = when (bytes) {
    SHARE_GB -> R.string.share_limit_1gb
    5 * SHARE_GB -> R.string.share_limit_5gb
    10 * SHARE_GB -> R.string.share_limit_10gb
    else -> R.string.share_no_limit
}
