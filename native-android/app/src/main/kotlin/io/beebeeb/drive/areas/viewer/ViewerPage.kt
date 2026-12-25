package io.beebeeb.drive.areas.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.MediaInfo
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.PreviewContent
import io.beebeeb.kit.AProgress
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun ViewerPill(label: String, primary: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(AkSize.touch)
    val bg = if (primary) Color(0xFFF2B33D) else Color.White.copy(alpha = 0.12f)
    val fg = if (primary) Color(0xFF1A1507) else Color.White
    Box(
        modifier = Modifier
            .clip(shape)
            .background(if (enabled) bg else bg.copy(alpha = 0.35f))
            .clickable(enabled = enabled, onClick = onClick)
            .heightIn(min = AkSize.touch)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (enabled) fg else fg.copy(alpha = 0.5f),
            style = Ak.type.button,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
fun ViewerState(
    text: String? = null,
    detail: String? = null,
    busy: Boolean = false,
    retryLabel: String? = null,
    onRetry: (() -> Unit)? = null,
    backLabel: String? = null,
    onBack: (() -> Unit)? = null,
) {
    Box(
        modifier = Modifier.fillMaxSize().background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(32.dp),
        ) {
            if (busy) {
                AProgress(modifier = Modifier.width(120.dp), tone = AkTone.Amber)
                Spacer(Modifier.height(16.dp))
            }
            if (text != null) {
                Text(text = text, color = Color.White, style = Ak.type.title, textAlign = TextAlign.Center)
            }
            if (detail != null) {
                Spacer(Modifier.height(8.dp))
                Text(text = detail, color = Color.White.copy(alpha = 0.7f), style = Ak.type.sub, textAlign = TextAlign.Center)
            }
            if (retryLabel != null && onRetry != null) {
                Spacer(Modifier.height(20.dp))
                ViewerPill(label = retryLabel, primary = true, onClick = onRetry)
            }
            if (backLabel != null && onBack != null) {
                Spacer(Modifier.height(10.dp))
                ViewerPill(label = backLabel, primary = false, onClick = onBack)
            }
        }
    }
}

suspend fun contentBytes(content: PreviewContent): ByteArray? = withContext(Dispatchers.IO) {
    when (content) {
        is PreviewContent.Image -> content.data
        is PreviewContent.File -> content.file.readBytes()
        else -> null
    }
}

@Composable
private fun BytesImage(content: PreviewContent, onSwipeDown: () -> Unit, onSwipeUp: () -> Unit) {
    var bytes by remember(content) { mutableStateOf<ByteArray?>(null) }
    var failed by remember(content) { mutableStateOf(false) }
    var attempt by remember(content) { mutableIntStateOf(0) }
    LaunchedEffect(content, attempt) {
        bytes = null
        failed = false
        val loaded = try {
            contentBytes(content)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
        if (loaded != null) bytes = loaded else failed = true
    }
    val data = bytes
    when {
        data != null -> ZoomImage(
            bytes = data,
            modifier = Modifier.fillMaxSize(),
            onSwipeDown = onSwipeDown,
            onSwipeUp = onSwipeUp,
        )
        failed -> ViewerState(
            text = stringResource(R.string.viewer_could_not_load),
            retryLabel = stringResource(R.string.viewer_try_again),
            onRetry = { attempt += 1 },
        )
        else -> ViewerState(busy = true)
    }
}

@Composable
fun ViewerPage(
    item: FileItem,
    content: PreviewContent?,
    info: MediaInfo?,
    raw: RawFound?,
    error: String?,
    offline: OfflineState,
    onRetry: () -> Unit,
    onOpenOther: () -> Unit,
    onKeepOffline: () -> Unit,
    onSwipeDown: () -> Unit,
    onSwipeUp: () -> Unit,
    barsVisible: Boolean? = null,
    onBarsVisible: ((Boolean) -> Unit)? = null,
) {
    when {
        error != null -> ViewerState(
            text = error,
            retryLabel = stringResource(R.string.viewer_try_again),
            onRetry = onRetry,
        )
        content == null -> ViewerState(busy = true)
        item.kind == FileKind.Video -> VideoPage(
            content = content,
            modifier = Modifier.fillMaxSize(),
            barsVisible = barsVisible,
            onBarsVisible = onBarsVisible,
        )
        item.kind == FileKind.Raw -> RawPage(
            item = item,
            info = info,
            raw = raw,
            offline = offline,
            onOpenOther = onOpenOther,
            onKeepOffline = onKeepOffline,
            onSwipeDown = onSwipeDown,
            onSwipeUp = onSwipeUp,
        )
        item.kind == FileKind.Image -> BytesImage(
            content = content,
            onSwipeDown = onSwipeDown,
            onSwipeUp = onSwipeUp,
        )
        else -> ViewerState(
            text = stringResource(R.string.viewer_could_not_open),
            retryLabel = stringResource(R.string.viewer_open_other),
            onRetry = onOpenOther,
            backLabel = stringResource(R.string.viewer_back),
            onBack = onSwipeDown,
        )
    }
}
