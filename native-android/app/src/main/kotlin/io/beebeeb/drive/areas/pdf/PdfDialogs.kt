package io.beebeeb.drive.areas.pdf

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkType

/** Asking for a locked PDF's password; the typed word lives only for this opening. */
@Composable
internal fun PasswordDialog(
    wrong: Boolean,
    value: String,
    onValue: (String) -> Unit,
    onCancel: () -> Unit,
    onOpen: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    ADialog(
        title = stringResource(if (wrong) R.string.pdf_wrong_password else R.string.pdf_password),
        onDismiss = onCancel,
        actions = listOf(
            ADialogAction(label = stringResource(R.string.pdf_cancel), onClick = onCancel),
            ADialogAction(
                label = stringResource(R.string.pdf_open),
                enabled = value.isNotEmpty(),
                onClick = onOpen,
            ),
        ),
        text = stringResource(R.string.pdf_password_text),
        content = {
            PasswordField(
                value = value,
                onValue = onValue,
                onDone = { if (value.isNotEmpty()) onOpen() },
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
    )
}

@Composable
private fun PasswordField(value: String, onValue: (String) -> Unit, onDone: () -> Unit, modifier: Modifier = Modifier) {
    val c = Ak.colors
    val shape = RoundedCornerShape(AkSize.corner)
    BasicTextField(
        value = value,
        onValueChange = onValue,
        modifier = modifier,
        singleLine = true,
        textStyle = Ak.type.body.copy(color = c.ink),
        cursorBrush = SolidColor(c.ink),
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        decorationBox = { inner ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(c.field, shape)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) {
                    Text(text = stringResource(R.string.pdf_password), style = Ak.type.body, color = c.ink3)
                }
                inner()
            }
        },
    )
}
