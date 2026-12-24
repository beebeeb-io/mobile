package io.beebeeb.drive.areas.viewer

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.TransformableState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import io.beebeeb.drive.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

private const val MAX_SCALE = 8f
private const val SHARP_FROM_SCALE = 1.15f
private const val DOUBLE_ZOOM = 2.5f

private fun fitScale(base: Bitmap, view: IntSize): Float {
    if (base.width <= 0 || base.height <= 0 || view.width <= 0 || view.height <= 0) return 1f
    return minOf(view.width.toFloat() / base.width, view.height.toFloat() / base.height)
}

private fun decodeBase(bytes: ByteArray): Bitmap {
    val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
    return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val w = info.size.width
        val h = info.size.height
        val maxSide = maxOf(w, h)
        if (maxSide > 2160) {
            val scale = 2160f / maxSide
            decoder.setTargetSize(
                (w * scale).roundToInt().coerceAtLeast(1),
                (h * scale).roundToInt().coerceAtLeast(1),
            )
        }
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
}

@Composable
fun ZoomImage(
    bytes: ByteArray,
    modifier: Modifier = Modifier,
    onSwipeDown: () -> Unit,
    onSwipeUp: () -> Unit,
) {
    var base by remember(bytes) { mutableStateOf<Bitmap?>(null) }
    var regionSource by remember(bytes) { mutableStateOf<RegionSource?>(null) }
    var sharp by remember(bytes) { mutableStateOf<SharpPiece?>(null) }
    var failed by remember(bytes) { mutableStateOf(false) }
    var attempt by remember(bytes) { mutableIntStateOf(0) }

    var scale by remember(bytes) { mutableFloatStateOf(1f) }
    var offset by remember(bytes) { mutableStateOf(Offset.Zero) }
    var dragY by remember(bytes) { mutableFloatStateOf(0f) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    var lastTapAt by remember { mutableLongStateOf(0L) }
    var lastTapPos by remember { mutableStateOf(Offset.Zero) }
    val density = LocalDensity.current

    LaunchedEffect(bytes, attempt) {
        base = null
        regionSource = null
        sharp = null
        failed = false
        scale = 1f
        offset = Offset.Zero
        dragY = 0f
        val loaded = try {
            withContext(Dispatchers.IO) {
                val bitmap = decodeBase(bytes)
                bitmap to RegionSource.open(bytes)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
        if (loaded == null) {
            failed = true
        } else {
            base = loaded.first
            regionSource = loaded.second
        }
    }

    val transformState = remember(bytes) {
        TransformableState { zoomChange, panChange, _ ->
            val bitmap = base
            val next = (scale * zoomChange).coerceIn(1f, MAX_SCALE)
            if (bitmap != null && viewSize.width > 0 && viewSize.height > 0) {
                val f = fitScale(bitmap, viewSize)
                val maxX = ((bitmap.width * f * next - viewSize.width) / 2f).coerceAtLeast(0f)
                val maxY = ((bitmap.height * f * next - viewSize.height) / 2f).coerceAtLeast(0f)
                offset = Offset(
                    (offset.x + panChange.x).coerceIn(-maxX, maxX),
                    (offset.y + panChange.y).coerceIn(-maxY, maxY),
                )
            } else {
                offset = offset + panChange
            }
            scale = next
        }
    }

    fun toggleZoom(pos: Offset) {
        if (scale > 1.01f) {
            scale = 1f
            offset = Offset.Zero
            return
        }
        val bitmap = base ?: return
        if (viewSize.width <= 0 || viewSize.height <= 0) return
        val f = fitScale(bitmap, viewSize)
        val maxX = ((bitmap.width * f * DOUBLE_ZOOM - viewSize.width) / 2f).coerceAtLeast(0f)
        val maxY = ((bitmap.height * f * DOUBLE_ZOOM - viewSize.height) / 2f).coerceAtLeast(0f)
        val center = Offset(viewSize.width / 2f, viewSize.height / 2f)
        val d = pos - center
        offset = Offset(
            (-DOUBLE_ZOOM * d.x).coerceIn(-maxX, maxX),
            (-DOUBLE_ZOOM * d.y).coerceIn(-maxY, maxY),
        )
        scale = DOUBLE_ZOOM
    }

    LaunchedEffect(base, scale, offset, viewSize) {
        val bitmap = base
        if (bitmap == null) {
            sharp = null
            return@LaunchedEffect
        }
        val source = regionSource
        if (source == null || scale < SHARP_FROM_SCALE || viewSize.width <= 0 || viewSize.height <= 0) {
            sharp = null
            return@LaunchedEffect
        }
        sharp = null
        val f = fitScale(bitmap, viewSize)
        val bw = bitmap.width.toFloat()
        val bh = bitmap.height.toFloat()
        val cx = viewSize.width / 2f
        val cy = viewSize.height / 2f
        val halfW = cx / (scale * f)
        val halfH = cy / (scale * f)
        val bcx = bw / 2f - offset.x / (scale * f)
        val bcy = bh / 2f - offset.y / (scale * f)
        val l = (bcx - halfW * 1.05f).coerceIn(0f, bw)
        val t = (bcy - halfH * 1.05f).coerceIn(0f, bh)
        val r = (bcx + halfW * 1.05f).coerceIn(0f, bw)
        val b = (bcy + halfH * 1.05f).coerceIn(0f, bh)
        if (r - l < 2f || b - t < 2f) return@LaunchedEffect
        val baseRect = Rect(l.roundToInt(), t.roundToInt(), r.roundToInt(), b.roundToInt())
        val sx = source.nativeWidth / bw
        val sy = source.nativeHeight / bh
        val nativeRect = Rect(
            (baseRect.left * sx).roundToInt().coerceIn(0, source.nativeWidth - 1),
            (baseRect.top * sy).roundToInt().coerceIn(0, source.nativeHeight - 1),
            (baseRect.right * sx).roundToInt().coerceIn(1, source.nativeWidth),
            (baseRect.bottom * sy).roundToInt().coerceIn(1, source.nativeHeight),
        )
        if (nativeRect.width() < 2 || nativeRect.height() < 2) return@LaunchedEffect
        val decoded = try {
            source.decode(nativeRect)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        } ?: return@LaunchedEffect
        sharp = SharpPiece(decoded, baseRect)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged { viewSize = it }
            .pointerInput(bytes) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downPos = down.position
                    var moved = false
                    var dragging = false
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.changes.count { it.pressed } > 1) {
                            if (dragging) {
                                dragging = false
                                dragY = 0f
                            }
                            break
                        }
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            if (!moved && !change.isConsumed) {
                                val pos = change.position
                                val now = change.uptimeMillis
                                if (now - lastTapAt < 320L && (pos - lastTapPos).getDistance() < viewConfiguration.touchSlop * 2f) {
                                    lastTapAt = 0L
                                    toggleZoom(pos)
                                } else {
                                    lastTapAt = now
                                    lastTapPos = pos
                                }
                            }
                            break
                        }
                        if (!moved && (change.position - downPos).getDistance() > viewConfiguration.touchSlop) {
                            moved = true
                        }
                        if (moved && scale <= 1.01f) {
                            val delta = change.positionChange()
                            if (!dragging && abs(delta.y) > abs(delta.x)) dragging = true
                            if (dragging) {
                                dragY += delta.y
                                change.consume()
                            }
                        }
                    }
                    if (dragging) {
                        val limit = viewSize.height * 0.12f
                        val travel = dragY
                        dragY = 0f
                        if (travel > limit) onSwipeDown() else if (travel < -limit) onSwipeUp()
                    }
                }
            }
            .transformable(state = transformState, enabled = base != null, canPan = { scale > 1.01f }),
    ) {
        val bitmap = base
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = stringResource(R.string.viewer_photo),
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y + dragY
                    },
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.High,
            )
            val piece = sharp
            if (piece != null) {
                val fs = fitScale(bitmap, viewSize)
                val dst = RectF(
                    viewSize.width / 2f + offset.x + scale * fs * (piece.baseRect.left - bitmap.width / 2f),
                    viewSize.height / 2f + offset.y + scale * fs * (piece.baseRect.top - bitmap.height / 2f),
                    viewSize.width / 2f + offset.x + scale * fs * (piece.baseRect.right - bitmap.width / 2f),
                    viewSize.height / 2f + offset.y + scale * fs * (piece.baseRect.bottom - bitmap.height / 2f),
                )
                Image(
                    bitmap = piece.bitmap.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier
                        .offset { IntOffset(dst.left.roundToInt(), dst.top.roundToInt()) }
                        .size(
                            with(density) { (dst.right - dst.left).coerceAtLeast(1f).toDp() },
                            with(density) { (dst.bottom - dst.top).coerceAtLeast(1f).toDp() },
                        ),
                    contentScale = ContentScale.FillBounds,
                    filterQuality = FilterQuality.None,
                )
            }
        } else if (failed) {
            ViewerState(
                text = stringResource(R.string.viewer_could_not_load),
                retryLabel = stringResource(R.string.viewer_try_again),
                onRetry = { attempt += 1 },
            )
        } else {
            ViewerState(busy = true)
        }
    }
}
