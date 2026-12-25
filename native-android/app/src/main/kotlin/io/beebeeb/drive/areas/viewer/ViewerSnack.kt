package io.beebeeb.drive.areas.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.unit.dp
import io.beebeeb.kit.AProgress
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import kotlinx.coroutines.delay

class ViewerMessage(
    val id: Int,
    val text: String,
    val action: String?,
    val long: Boolean,
    val onAction: (() -> Unit)?,
)

class ViewerSnackState {
    var current by mutableStateOf<ViewerMessage?>(null)
        private set

    private var nextId by mutableIntStateOf(0)

    fun show(text: String, action: String? = null, long: Boolean = false, onAction: (() -> Unit)? = null) {
        nextId += 1
        current = ViewerMessage(nextId, text, action, long, onAction)
    }

    fun dismiss(id: Int) {
        if (current?.id == id) current = null
    }
}

@Composable
fun ViewerSnackHost(state: ViewerSnackState, modifier: Modifier = Modifier) {
    val message = state.current ?: return
    val manager = LocalAccessibilityManager.current
    LaunchedEffect(message.id) {
        val base: Long = if (message.action != null || message.long) 10_000L else 4_000L
        val timeout = manager?.calculateRecommendedTimeoutMillis(base, false, true, message.action != null) ?: base
        delay(timeout)
        state.dismiss(message.id)
    }
    val shape = RoundedCornerShape(AkSize.corner)
    Row(
        modifier = modifier
            .padding(horizontal = AkSize.gutter)
            .widthIn(max = 608.dp)
            .fillMaxWidth()
            .shadow(8.dp, shape)
            .background(Color(0xFFF3F0EA), shape)
            .heightIn(min = AkSize.touch)
            .padding(start = AkSize.gutter, end = if (message.action == null) AkSize.gutter else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = message.text,
            modifier = Modifier.weight(1f),
            color = Color(0xFF15140F),
            style = Ak.type.body,
        )
        val action = message.action
        if (action != null) {
            Text(
                text = action,
                modifier = Modifier
                    .clickable {
                        message.onAction?.invoke()
                        state.dismiss(message.id)
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                color = Color(0xFFB8730A),
                style = Ak.type.button,
            )
        }
    }
}

@Composable
fun ViewerProgressLine(fraction: Double?) {
    if (fraction == null) return
    Box(modifier = Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 6.dp)) {
        AProgress(
            modifier = Modifier.fillMaxWidth(),
            value = fraction.toFloat().coerceIn(0f, 1f),
            tone = AkTone.Amber,
        )
    }
}
