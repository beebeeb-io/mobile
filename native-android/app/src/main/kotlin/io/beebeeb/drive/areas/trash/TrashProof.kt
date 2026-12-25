package io.beebeeb.drive.areas.trash

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Text
import io.beebeeb.kit.ACode
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.Ak
import androidx.compose.foundation.layout.padding

/**
 * DA-0749: the dialog that asks for the authenticator code before items are deleted for good. The action is off
 * until six digits are in; Cancel, back or a tap outside closes it and nothing changes.
 */
@Composable
fun TrashProof(
    title: String,
    actionLabel: String,
    bold: String,
    rest: String,
    codeLabel: String,
    cancelLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var code by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    val ink = Ak.colors.ink
    val ink2 = Ak.colors.ink2
    val message = remember(bold, rest, ink, ink2) {
        buildAnnotatedString {
            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = ink)) { append(bold) }
            append(" ")
            withStyle(SpanStyle(color = ink2)) { append(rest) }
        }
    }

    ADialog(
        title = title,
        onDismiss = onDismiss,
        modifier = modifier,
        actions = listOf(
            ADialogAction(label = cancelLabel, onClick = onDismiss),
            ADialogAction(
                label = actionLabel,
                danger = true,
                enabled = code.length == 6,
                onClick = { onConfirm(code) },
            ),
        ),
        content = {
            Text(message, style = Ak.type.sub)
            Text(
                codeLabel,
                Modifier.padding(top = 16.dp, bottom = 8.dp),
                style = Ak.type.sub.copy(fontWeight = FontWeight.SemiBold),
                color = Ak.colors.ink,
            )
            ACode(
                value = code,
                onValueChange = { next -> code = next.take(6) },
                focusRequester = focus,
            )
        },
    )
}
