package io.beebeeb.drive.kit

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FilesService
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.ThumbSize
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import io.beebeeb.kit.ATile
import io.beebeeb.kit.AkType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * The picture or kind tile for a file. Row: 40 square. Tile: fills a square.
 * Screen: fits the given frame with a 900 px decode.
 */
@Composable
fun FileThumbnail(
    item: FileItem,
    size: ThumbSize = ThumbSize.Row,
    files: FilesService,
    modifier: Modifier = Modifier,
) {
    val frame = when (size) {
        ThumbSize.Row -> Modifier.size(AkSize.tile)
        ThumbSize.Tile -> modifier.aspectRatio(1f)
        ThumbSize.Screen -> modifier
    }
    BoxWithConstraints(frame) {
        val side = if (maxHeight == Dp.Infinity) maxWidth else minOf(maxWidth, maxHeight)
        val step = if (size == ThumbSize.Tile) ceil(maxWidth.value / 50f).toInt().coerceAtLeast(1) else 0
        val target = when (size) {
            ThumbSize.Row -> with(LocalDensity.current) { AkSize.tile.roundToPx() }
            ThumbSize.Tile -> with(LocalDensity.current) { (step * 50).dp.roundToPx() }
            ThumbSize.Screen -> 900
        }
        Thumb(
            item = item,
            size = size,
            files = files,
            step = step,
            side = side,
            targetPx = target,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun Thumb(
    item: FileItem,
    size: ThumbSize,
    files: FilesService,
    step: Int,
    side: Dp,
    targetPx: Int,
    modifier: Modifier,
) {
    val key = "${item.id} ${item.versionID ?: ""} ${item.locked}"
    var shown by remember(key) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(key, step) {
        val blocked = item.locked || item.isFolder || (size == ThumbSize.Tile && step <= 0)
        if (blocked) {
            shown = null
            return@LaunchedEffect
        }
        val bytes = try {
            files.thumbnail(item.id, size)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
        if (bytes == null || bytes.isEmpty()) {
            shown = null
            return@LaunchedEffect
        }
        shown = withContext(Dispatchers.Default) { decodeThumbnail(bytes, targetPx) }
    }
    DisposableEffect(key) {
        onDispose { shown = null }
    }
    val picture = item.isPicture
    val shape = when (size) {
        ThumbSize.Row, ThumbSize.Tile -> RoundedCornerShape(AkSize.corner)
        ThumbSize.Screen -> RoundedCornerShape(0.dp)
    }
    val spoken = when {
        item.isFolder -> stringResource(R.string.kit_folder)
        item.locked && size == ThumbSize.Screen -> stringResource(R.string.kit_locked_file)
        else -> null
    }
    val semantics = if (spoken != null) {
        Modifier.semantics {
            contentDescription = spoken
            role = Role.Image
        }
    } else {
        Modifier.clearAndSetSemantics { }
    }
    val image = shown
    val showIcon = image == null && !(size == ThumbSize.Tile && picture && !item.locked)
    Box(
        modifier = modifier
            .clip(shape)
            .background(if (image == null) Ak.colors.tile else Color.Transparent)
            .then(semantics),
        contentAlignment = Alignment.Center,
    ) {
        if (image != null) {
            Image(
                bitmap = image.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = if (size == ThumbSize.Screen) ContentScale.Fit else ContentScale.Crop,
            )
        } else if (showIcon) {
            val icon = if (item.locked) AkIcon.Lock else item.symbol
            val iconSize = if (size == ThumbSize.Row) 22.dp else (side.value * 0.42f).dp
            AIcon(icon, size = iconSize, tint = Ak.colors.glyph)
        }
    }
}

private fun decodeThumbnail(bytes: ByteArray, targetPx: Int): Bitmap? {
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null
        var sample = 1
        if (targetPx > 0) {
            while (width / (sample * 2) >= targetPx && height / (sample * 2) >= targetPx) sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        null
    }
}

/** A kind tile on its own, hidden from readers (the title beside it speaks). */
@Composable
fun FileIcon(kind: io.beebeeb.drive.core.FileKind, modifier: Modifier = Modifier) {
    Box(modifier.clearAndSetSemantics { }) {
        ATile(icon = kind.symbol, tone = AkTone.Neutral, size = AkSize.tile, filled = false)
    }
}

/** "Shared" and "Locked" marks beside a name. */
@Composable
fun FileBadges(item: FileItem, modifier: Modifier = Modifier) {
    if (!item.shared && !item.locked) return
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (item.shared) {
            AIcon(
                icon = AkIcon.People,
                size = 12.dp,
                tint = Ak.colors.glyph,
                label = stringResource(R.string.kit_shared),
            )
        }
        if (item.locked) {
            AIcon(
                icon = AkIcon.Lock,
                size = 12.dp,
                tint = Ak.colors.glyph,
                label = stringResource(R.string.kit_locked),
            )
        }
    }
}

/** The offline mark at the corner of a thumbnail or tile. */
@Composable
fun OfflineMark(state: OfflineState, modifier: Modifier = Modifier) {
    when (state) {
        OfflineState.No -> Unit
        OfflineState.Queued -> {
            val label = stringResource(R.string.kit_offline_queued)
            Box(
                modifier = modifier.clearAndSetSemantics { contentDescription = label },
                contentAlignment = Alignment.Center,
            ) {
                MiniRing(value = null, color = Ak.colors.glyph, modifier = Modifier.size(14.dp))
            }
        }
        is OfflineState.Loading -> {
            val fraction = state.fraction.coerceIn(0.0, 1.0)
            val percent = (fraction * 100.0).roundToInt()
            val label = stringResource(R.string.kit_offline_downloading, percent)
            Row(
                modifier = modifier.clearAndSetSemantics { contentDescription = label },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MiniRing(value = fraction.toFloat(), color = Ak.colors.glyph, modifier = Modifier.size(14.dp))
                Text(
                    text = stringResource(R.string.kit_percent, percent),
                    style = Ak.type.cap.copy(fontFeatureSettings = "tnum"),
                    color = Ak.colors.amberDeep,
                )
            }
        }
        OfflineState.Ready -> AIcon(
            icon = AkIcon.OfflineDone,
            modifier = modifier,
            size = 16.dp,
            tint = Ak.colors.amberDeep,
            label = stringResource(R.string.kit_offline_ready),
        )
        OfflineState.Failed -> AIcon(
            icon = AkIcon.Error,
            modifier = modifier,
            size = 16.dp,
            filled = true,
            tint = Ak.colors.red,
            label = stringResource(R.string.kit_offline_failed),
        )
    }
}

@Composable
private fun MiniRing(value: Float?, color: Color, modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "offline-ring")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "offline-ring-angle",
    )
    Canvas(modifier = modifier) {
        val stroke = 2.dp.toPx()
        val diameter = size.minDimension - stroke
        val start = if (value != null) -90f else angle
        val sweep = if (value != null) 360f * value.coerceIn(0f, 1f) else 270f
        drawArc(
            color = color,
            startAngle = start,
            sweepAngle = sweep,
            useCenter = false,
            topLeft = Offset(stroke / 2f, stroke / 2f),
            size = Size(diameter, diameter),
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
    }
}

/**
 * A file in a grid: a picture fills a square with its offline mark; other
 * kinds show their tile over the name and badges.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileTile(
    item: FileItem,
    files: FilesService,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    val clickable = if (onClick != null || onLongClick != null) {
        Modifier.combinedClickable(
            role = Role.Button,
            onClick = onClick ?: {},
            onLongClick = onLongClick,
        )
    } else {
        Modifier
    }
    val large = LocalDensity.current.fontScale >= 1.5f
    if (item.isPicture && !item.locked) {
        Box(
            modifier = modifier
                .then(clickable)
                .semantics(mergeDescendants = true) { contentDescription = item.name },
        ) {
            FileThumbnail(item = item, size = ThumbSize.Tile, files = files, modifier = Modifier.fillMaxWidth())
            OfflineMark(
                state = item.offline,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp),
            )
        }
    } else {
        Column(
            modifier = modifier
                .then(clickable)
                .semantics(mergeDescendants = true) { }
                .padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.fillMaxWidth()) {
                FileThumbnail(item = item, size = ThumbSize.Tile, files = files, modifier = Modifier.fillMaxWidth())
                OfflineMark(
                    state = item.offline,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = item.name,
                    modifier = Modifier.weight(1f, fill = false),
                    style = Ak.type.sub,
                    color = Ak.colors.sub,
                    textAlign = TextAlign.Center,
                    maxLines = if (large) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.shared || item.locked) {
                    Spacer(Modifier.width(4.dp))
                    FileBadges(item)
                }
            }
        }
    }
}
