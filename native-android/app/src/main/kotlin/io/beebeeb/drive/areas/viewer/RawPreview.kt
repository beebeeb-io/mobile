package io.beebeeb.drive.areas.viewer

import android.graphics.BitmapFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.MediaInfo
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon

/** The largest JPEG the camera stored inside a RAW file, with its pixel size. A null jpeg means no usable preview. */
class RawFound(val jpeg: ByteArray?, val width: Int, val height: Int)

object RawJpeg {
    private const val MAX_CANDIDATES = 512

    fun find(data: ByteArray): RawFound {
        var bestStart = -1
        var bestEnd = -1
        var i = 0
        var checked = 0
        val n = data.size
        while (i + 3 < n && checked < MAX_CANDIDATES) {
            if ((data[i].toInt() and 0xFF) == 0xFF &&
                (data[i + 1].toInt() and 0xFF) == 0xD8 &&
                (data[i + 2].toInt() and 0xFF) == 0xFF
            ) {
                checked += 1
                val end = jpegEnd(data, i)
                if (end != null) {
                    if (end - i > bestEnd - bestStart) {
                        bestStart = i
                        bestEnd = end
                    }
                    i = end
                    continue
                }
            }
            i += 1
        }
        if (bestStart < 0) return RawFound(null, 0, 0)
        val jpeg = data.copyOfRange(bestStart, bestEnd)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return RawFound(null, 0, 0)
        return RawFound(jpeg, options.outWidth, options.outHeight)
    }

    /** Walks the JPEG segments from an SOI at [start] and returns the index after its EOI, or null. */
    private fun jpegEnd(data: ByteArray, start: Int): Int? {
        var p = start + 2
        val n = data.size
        while (p + 2 <= n) {
            if ((data[p].toInt() and 0xFF) != 0xFF) return null
            var m = p + 1
            while (m < n && (data[m].toInt() and 0xFF) == 0xFF) m += 1
            if (m >= n) return null
            val marker = data[m].toInt() and 0xFF
            p = m + 1
            when {
                marker == 0xD9 -> return p
                marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7 -> Unit
                marker == 0xDA -> {
                    if (p + 2 > n) return null
                    val len = ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)
                    if (len < 2 || p + len > n) return null
                    p += len
                    var next = false
                    while (p + 1 < n) {
                        if ((data[p].toInt() and 0xFF) == 0xFF) {
                            val nm = data[p + 1].toInt() and 0xFF
                            when {
                                nm == 0x00 || nm in 0xD0..0xD7 -> p += 2
                                nm == 0xFF -> p += 1
                                nm == 0xD9 -> return p + 2
                                else -> {
                                    next = true
                                    break
                                }
                            }
                        } else {
                            p += 1
                        }
                    }
                    if (!next) return null
                }
                else -> {
                    if (p + 2 > n) return null
                    val len = ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)
                    if (len < 2 || p + len > n) return null
                    p += len
                }
            }
        }
        return null
    }
}

@Composable
fun RawPage(
    item: FileItem,
    info: MediaInfo?,
    raw: RawFound?,
    offline: OfflineState,
    onOpenOther: () -> Unit,
    onKeepOffline: () -> Unit,
    onSwipeDown: () -> Unit,
    onSwipeUp: () -> Unit,
) {
    val jpeg = raw?.jpeg
    if (jpeg != null) {
        ZoomImage(
            bytes = jpeg,
            modifier = Modifier.fillMaxSize(),
            onSwipeDown = onSwipeDown,
            onSwipeUp = onSwipeUp,
        )
    } else {
        RawCard(item = item, info = info, offline = offline, onOpenOther = onOpenOther, onKeepOffline = onKeepOffline)
    }
}

@Composable
private fun RawCard(
    item: FileItem,
    info: MediaInfo?,
    offline: OfflineState,
    onOpenOther: () -> Unit,
    onKeepOffline: () -> Unit,
) {
    val width = info?.width
    val height = info?.height
    val dims = if (width != null && height != null) stringResource(R.string.viewer_dims, width, height) else null
    val lines = listOfNotNull(info?.camera, info?.lens, info?.exposure, info?.focalLength, dims)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(72.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color.White.copy(alpha = 0.08f)),
            contentAlignment = Alignment.Center,
        ) {
            AIcon(icon = AkIcon.File, size = 32.dp, tint = Color.White)
        }
        Spacer(Modifier.height(18.dp))
        Text(
            text = stringResource(R.string.viewer_no_preview),
            color = Color.White,
            style = Ak.type.title,
            textAlign = TextAlign.Center,
        )
        lines.forEach { line ->
            Spacer(Modifier.height(6.dp))
            Text(
                text = line,
                color = Color.White.copy(alpha = 0.72f),
                style = Ak.type.sub,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(12.dp))
        Text(
            text = item.name,
            color = Color.White,
            style = Ak.type.body,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = formatSize(item.size),
            color = Color.White.copy(alpha = 0.72f),
            style = Ak.type.sub,
        )
        Spacer(Modifier.height(22.dp))
        ViewerPill(label = stringResource(R.string.viewer_open_other), primary = true, onClick = onOpenOther)
        Spacer(Modifier.height(10.dp))
        when (offline) {
            OfflineState.Ready -> ViewerPill(
                label = stringResource(R.string.viewer_on_phone),
                primary = false,
                enabled = false,
                onClick = {},
            )
            OfflineState.No -> ViewerPill(
                label = stringResource(R.string.viewer_keep_offline),
                primary = false,
                onClick = onKeepOffline,
            )
            else -> ViewerPill(
                label = stringResource(R.string.viewer_keeping),
                primary = false,
                enabled = false,
                onClick = {},
            )
        }
    }
}
