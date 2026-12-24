package io.beebeeb.drive.areas.setup

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import kotlin.math.roundToInt

internal enum class CompareMode { Stacked, Wipe, Hold }

/**
 * The picture area of the compare: Stacked (original on top, preview below), Wipe (divider the person drags)
 * or Hold (hold to see the original). Pinch zooms both pictures at once; double-tap toggles 1:1.
 */
@Composable
internal fun ComparePhoto(
    modifier: Modifier,
    mode: CompareMode,
    images: CompareImages,
    originalLabel: String,
    previewLabel: String,
    previewAlt: String,
    dividerLabel: String,
) {
    val extra = stringResource(R.string.compare_original_alt)
    var wipe by remember(mode) { mutableFloatStateOf(0.5f) }
    var scale by remember(mode) { mutableFloatStateOf(1f) }
    var offset by remember(mode) { mutableStateOf(Offset.Zero) }
    var holding by remember(mode) { mutableStateOf(false) }

    BoxWithConstraints(
        modifier
            .pointerInput(mode) {
                detectTransformGestures { _, pan, zoom, _ ->
                    val next = (scale * zoom).coerceIn(1f, 5f)
                    scale = next
                    offset = if (next <= 1f) Offset.Zero else offset + pan
                }
            }
            .pointerInput(mode) {
                if (mode == CompareMode.Hold) {
                    detectTapGestures(
                        onPress = {
                            holding = true
                            tryAwaitRelease()
                            holding = false
                        },
                    )
                } else {
                    detectTapGestures(
                        onDoubleTap = {
                            if (scale > 1.5f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                scale = 2f
                                offset = Offset.Zero
                            }
                        },
                    )
                }
            },
    ) {
        val density = LocalDensity.current
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        val both = Modifier.fillMaxSize().graphicsLayer {
            scaleX = scale
            scaleY = scale
            translationX = offset.x
            translationY = offset.y
            transformOrigin = TransformOrigin.Center
        }
        val originalBitmap = images.original.asImageBitmap()
        val previewBitmap = images.preview.asImageBitmap()
        val showOriginal = when (mode) {
            CompareMode.Stacked -> true
            CompareMode.Wipe -> true
            CompareMode.Hold -> holding
        }
        val showPreview = when (mode) {
            CompareMode.Stacked -> true
            CompareMode.Wipe -> true
            CompareMode.Hold -> !holding
        }

        if (showOriginal) {
            Box(
                Modifier.fillMaxSize().drawWithContent {
                    if (mode == CompareMode.Stacked) {
                        clipRect(top = 0f, bottom = size.height / 2f) { this@drawWithContent.drawContent() }
                    } else {
                        this@drawWithContent.drawContent()
                    }
                },
            ) {
                Image(originalBitmap, contentDescription = extra, modifier = both, contentScale = ContentScale.Fit)
            }
        }
        if (showPreview) {
            Box(
                Modifier.fillMaxSize().drawWithContent {
                    when (mode) {
                        CompareMode.Stacked -> clipRect(top = size.height / 2f, bottom = size.height) {
                            this@drawWithContent.drawContent()
                        }
                        CompareMode.Wipe -> clipRect(left = size.width * wipe) {
                            this@drawWithContent.drawContent()
                        }
                        CompareMode.Hold -> this@drawWithContent.drawContent()
                    }
                },
            ) {
                Image(previewBitmap, contentDescription = previewAlt, modifier = both, contentScale = ContentScale.Fit)
            }
        }
        if (mode == CompareMode.Stacked) {
            Box(
                Modifier.align(Alignment.Center).fillMaxWidth().height(2.dp)
                    .background(Color.White.copy(alpha = 0.8f)),
            )
        }
        if (mode == CompareMode.Wipe) {
            CompareDivider(
                wipe = wipe,
                onWipe = { wipe = it },
                widthPx = widthPx,
                heightPx = heightPx,
                label = dividerLabel,
            )
        }
        Row(
            Modifier.align(Alignment.TopStart).fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            LabelGlass(originalLabel)
            LabelGlass(previewLabel)
        }
    }
}

@Composable
private fun CompareDivider(
    wipe: Float,
    onWipe: (Float) -> Unit,
    widthPx: Float,
    heightPx: Float,
    label: String,
) {
    val density = LocalDensity.current
    val currentWipe by rememberUpdatedState(wipe)
    val currentOnWipe by rememberUpdatedState(onWipe)
    val handlePx = with(density) { 48.dp.toPx() }
    val linePx = with(density) { 2.dp.toPx() }
    val x = (wipe * widthPx).coerceIn(0f, widthPx)
    Box(
        Modifier.offset { IntOffset((x - linePx / 2f).roundToInt(), 0) }
            .width(2.dp).fillMaxHeight().background(Color.White.copy(alpha = 0.9f)),
    )
    val left = (x - handlePx / 2f).coerceIn(0f, (widthPx - handlePx).coerceAtLeast(0f))
    val top = (heightPx / 2f - handlePx / 2f).coerceAtLeast(0f)
    Box(
        Modifier.offset { IntOffset(left.roundToInt(), top.roundToInt()) }
            .size(48.dp)
            .shadow(6.dp, CircleShape)
            .systemGestureExclusion()
            .background(Color.White, CircleShape)
            .semantics {
                contentDescription = label
                role = Role.Slider
                stateDescription = "${(wipe * 100).roundToInt()}%"
                progressBarRangeInfo = ProgressBarRangeInfo(wipe, 0f..1f)
                setProgress { target ->
                    currentOnWipe(target.coerceIn(0f, 1f))
                    true
                }
            }
            .pointerInput(widthPx) {
                detectDragGestures { change, drag ->
                    if (widthPx > 0f) currentOnWipe((currentWipe + drag.x / widthPx).coerceIn(0f, 1f))
                    change.consume()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AIcon(AkIcon.ChevronLeft, size = 18.dp, tint = Color.Black)
            AIcon(AkIcon.ChevronRight, size = 18.dp, tint = Color.Black)
        }
    }
}

@Composable
private fun LabelGlass(text: String) {
    Box(
        Modifier.clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.55f)),
    ) {
        Text(
            text,
            Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = Ak.type.cap,
            color = Color.White,
        )
    }
}
