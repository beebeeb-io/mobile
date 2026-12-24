package io.beebeeb.drive.areas.scan

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.beebeeb.drive.R
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.BeebeebTheme
import io.beebeeb.kit.R as KitR

/**
 * DA-0419b: the page just taken, large, with the pages so far in a row under it, Save in the bar and
 * Retake / Add another page under the row. A dark page in both themes.
 */
@Composable
internal fun ScanViewer(
    pages: List<ScanPage>,
    selected: Int,
    saved: Boolean,
    onSelect: (Int) -> Unit,
    onRetake: () -> Unit,
    onAddAnother: () -> Unit,
    onSave: () -> Unit,
    onDiscard: () -> Unit,
) {
    BeebeebTheme(dark = true) {
        val shown = selected.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        val title = stringResource(R.string.scan_title)
        val countText = if (pages.size == 1) {
            stringResource(R.string.scan_page_one)
        } else {
            stringResource(R.string.scan_pages, pages.size)
        }
        val pageOf = stringResource(R.string.scan_page_of, shown + 1, pages.size)
        val saveLabel = stringResource(R.string.scan_save)
        var readOut by remember { mutableStateOf("") }
        LaunchedEffect(title, pageOf) { readOut = "$title, $pageOf" }

        BackHandler { onDiscard() }

        Box(Modifier.fillMaxSize().background(Color.Black)) {
            Column(Modifier.fillMaxSize()) {
                ScanBar(
                    title = title,
                    sub = countText,
                    saveLabel = saveLabel,
                    enabled = pages.isNotEmpty() && !saved,
                    onClose = onDiscard,
                    onSave = onSave,
                )
                // The title and then the page that is open are read out when the page opens.
                Text(
                    text = readOut,
                    modifier = Modifier
                        .height(0.dp)
                        .semantics {
                            liveRegion = LiveRegionMode.Polite
                            contentDescription = readOut
                        },
                )
                ScanStage(
                    page = pages.getOrNull(shown),
                    pageKey = shown,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
                val listState = rememberLazyListState()
                LaunchedEffect(pages.size, shown) {
                    if (pages.isNotEmpty()) listState.animateScrollToItem(shown.coerceIn(0, pages.size - 1))
                }
                LazyRow(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                ) {
                    itemsIndexed(pages) { index, page ->
                        ScanThumb(page = page, number = index + 1, chosen = index == shown, onSelect = { onSelect(index) })
                    }
                }
                ScanActionsBar(onRetake = onRetake, onAddAnother = onAddAnother)
            }
        }
    }
}

@Composable
private fun ScanBar(
    title: String,
    sub: String,
    saveLabel: String,
    enabled: Boolean,
    onClose: () -> Unit,
    onSave: () -> Unit,
) {
    val closeLabel = stringResource(KitR.string.ak_bar_close)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(start = 8.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(AkSize.touch)
                .clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Button, onClick = onClose)
                .semantics { contentDescription = closeLabel },
            contentAlignment = Alignment.Center,
        ) {
            AIcon(AkIcon.Close, size = 24.dp, tint = Color.White)
        }
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Text(
                title,
                style = Ak.type.bar.copy(fontWeight = FontWeight.SemiBold),
                color = Color.White,
                maxLines = 1,
            )
            Text(sub, style = Ak.type.sub, color = Color.White.copy(alpha = 0.72f), maxLines = 1)
        }
        Text(
            saveLabel,
            style = Ak.type.button.copy(fontWeight = FontWeight.SemiBold),
            color = if (enabled) Color.Black else Color.Black.copy(alpha = 0.5f),
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(if (enabled) Ak.colors.amber else Ak.colors.amber.copy(alpha = 0.45f))
                .clickable(enabled = enabled, role = Role.Button, onClick = onSave)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun ScanStage(page: ScanPage?, pageKey: Int, modifier: Modifier = Modifier) {
    var scale by remember(pageKey) { mutableFloatStateOf(1f) }
    var dx by remember(pageKey) { mutableFloatStateOf(0f) }
    var dy by remember(pageKey) { mutableFloatStateOf(0f) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        val next = (scale * zoom).coerceIn(1f, 4f)
        scale = next
        if (next > 1f) {
            dx += pan.x
            dy += pan.y
        } else {
            dx = 0f
            dy = 0f
        }
    }
    Box(
        modifier = modifier.clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        if (page != null) {
            Image(
                bitmap = page.image,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = dx
                        translationY = dy
                    }
                    .transformable(transform)
                    .pointerInput(pageKey) {
                        detectTapGestures(onDoubleTap = {
                            if (scale > 1f) {
                                scale = 1f
                                dx = 0f
                                dy = 0f
                            } else {
                                scale = 2f
                            }
                        })
                    },
            )
        }
    }
}

@Composable
private fun ScanThumb(page: ScanPage, number: Int, chosen: Boolean, onSelect: () -> Unit) {
    val shownLabel = if (chosen) {
        stringResource(R.string.scan_page_selected, number)
    } else {
        stringResource(R.string.scan_page, number)
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .semantics {
                contentDescription = shownLabel
                selected = chosen
            }
            .clickable(role = Role.Button, onClick = onSelect),
    ) {
        Image(
            bitmap = page.image,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .width(54.dp)
                .height(76.dp)
                .then(
                    if (chosen) {
                        Modifier.border(2.dp, Ak.colors.amber, RoundedCornerShape(6.dp))
                    } else {
                        Modifier.border(1.dp, Color.White.copy(alpha = 0.3f), RoundedCornerShape(6.dp))
                    },
                )
                .padding(2.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color.White),
        )
        Text(
            number.toString(),
            style = Ak.type.cap.copy(fontSize = 12.sp, lineHeight = 14.sp),
            color = if (chosen) Ak.colors.amber else Color.White.copy(alpha = 0.72f),
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

/** The actions bar of the viewer (AViewerBar): Retake and Add another page. */
@Composable
private fun ScanActionsBar(onRetake: () -> Unit, onAddAnother: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 8.dp),
    ) {
        ScanAction(
            icon = AkIcon.Refresh,
            label = stringResource(R.string.scan_retake),
            onClick = onRetake,
            modifier = Modifier.weight(1f),
        )
        ScanAction(
            icon = AkIcon.Plus,
            label = stringResource(R.string.scan_add_another),
            onClick = onAddAnother,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ScanAction(icon: AkIcon, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        AIcon(icon, size = 24.dp, tint = Color.White)
        Text(
            label,
            style = Ak.type.cap.copy(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
            color = Color.White,
            textAlign = TextAlign.Center,
        )
    }
}
