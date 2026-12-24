package io.beebeeb.drive.areas.pdf

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkSize
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Drawing a page off the main thread at the width on screen times the zoom; asks [cache] for it, which holds at
 * most five. The page shows its white sheet until its own draw arrives.
 */
@Composable
fun PdfPageImage(
    engine: PdfEngine,
    cache: PdfCache,
    page: Int,
    widthPx: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
) {
    val preview = LocalInspectionMode.current
    val bitmap by produceState<ImageBitmap?>(
        initialValue = cache.peek(page, widthPx),
        engine, cache, page, widthPx,
    ) {
        value = cache.peek(page, widthPx) ?: cache.get(page, widthPx)
    }
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        val draw = bitmap
        if (draw != null) {
            Image(
                bitmap = draw,
                contentDescription = contentDescription,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
        } else if (!preview) {
            Spacer(Modifier.fillMaxSize())
        }
    }
}

/**
 * The pages on the grey ground, one under another (DA-0408, DA-1505). Pinching or double-tapping changes the zoom;
 * the width drawn follows the zoom and the page on screen. [extraBottom] is the room the keyboard takes at the end,
 * so the current match can sit above it.
 */
@Composable
fun PdfPageList(
    engine: PdfEngine,
    cache: PdfCache,
    sizes: List<PdfPageSize>,
    page: Int,
    zoom: Float,
    find: PdfFindState?,
    extraBottom: Int,
    onPage: (Int) -> Unit,
    onZoomBy: (Float) -> Unit,
    onZoomTo: (Float) -> Unit,
    onLink: (String) -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
) {
    val c = Ak.colors
    val density = LocalDensity.current
    val zoomNow by rememberUpdatedState(zoom)
    val count = sizes.size
    val current = find?.current
    val query = find?.query.orEmpty()

    LaunchedEffect(current?.page, current?.on) {
        val hit = current ?: return@LaunchedEffect
        if (hit.page in 0 until count) listState.animateScrollToItem(hit.page)
    }

    val visiblePage by remember(count, listState) {
        derivedStateOf {
            val info = listState.layoutInfo.visibleItemsInfo
            if (info.isEmpty() || count == 0) {
                0
            } else {
                val mid = (listState.layoutInfo.viewportStartOffset + listState.layoutInfo.viewportEndOffset) / 2
                info.minByOrNull { abs(it.offset + it.size / 2 - mid) }?.index?.coerceIn(0, count - 1) ?: 0
            }
        }
    }
    LaunchedEffect(visiblePage) { if (visiblePage != page) onPage(visiblePage) }

    BoxWithConstraints(modifier.fillMaxSize().background(c.tile).padding(horizontal = AkSize.gutter)) {
        val viewportPx = with(density) { maxWidth.roundToPx() }.coerceAtLeast(1)
        val pageWidthPx = (viewportPx * zoom).roundToInt().coerceAtLeast(1)
        val pageWidth = with(density) { pageWidthPx.toDp() }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = AkSize.gutter, bottom = AkSize.gutter),
            verticalArrangement = Arrangement.spacedBy(AkSize.gutter),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            items(count = count, key = { it }) { index ->
                val size = sizes[index]
                val heightDp = with(density) {
                    (pageWidthPx * size.height.toFloat() / size.width.coerceAtLeast(1).toFloat()).toDp()
                }
                val desc = stringResource(R.string.pdf_page_no, index + 1)
                Box(
                    modifier = Modifier
                        .pointerInput(Unit) { detectPinch { onZoomBy(it) } }
                        .pointerInput(Unit) {
                            detectTapGestures(onDoubleTap = {
                                onZoomTo(if (zoomNow > 1.01f) PDF_MIN_ZOOM else 2f)
                            })
                        }
                        .horizontalScroll(rememberScrollState()),
                ) {
                    val sheet = RoundedCornerShape(2.dp)
                    Box(
                        modifier = Modifier
                            .size(pageWidth, heightDp)
                            .shadow(6.dp, sheet)
                            .background(Color.White, sheet),
                    ) {
                        PdfPageImage(
                            engine = engine,
                            cache = cache,
                            page = index,
                            widthPx = pageWidthPx.coerceAtMost(3072),
                            contentDescription = desc,
                            modifier = Modifier.fillMaxSize(),
                        )
                        val curOn = if (current?.page == index) current.on else -1
                        if (query.isNotEmpty()) {
                            PdfMarks(engine, index, query, curOn, Modifier.fillMaxSize())
                        }
                        PdfLinks(engine, index, size, onLink, Modifier.fillMaxSize())
                    }
                }
            }
            item(key = "tail") {
                Spacer(Modifier.height(with(density) { extraBottom.toDp() }))
            }
        }
    }
}

/** Soft yellow for every match on the page, amber for the one the arrows stand on (DA-1506). */
@Composable
private fun PdfMarks(engine: PdfEngine, page: Int, query: String, currentOn: Int, modifier: Modifier) {
    val body by produceState<String?>(initialValue = null, engine, page) { value = engine.text(page) }
    val text = body
    if (text.isNullOrEmpty()) return
    val marks = remember(text, query, currentOn) { layoutMarks(text, query, currentOn) }
    if (marks.isEmpty()) return
    val soft = Color(0xFFFBF0D4)
    val strong = Color(0xFFF7B900)
    Layout(
        modifier = modifier,
        content = {
            marks.forEach { m ->
                Box(Modifier.background(if (m.current) strong else soft, RoundedCornerShape(2.dp)))
            }
        },
    ) { measurables, constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val placeables = measurables.mapIndexed { i, m ->
            val b = marks.getOrNull(i) ?: return@mapIndexed m.measure(Constraints())
            val pw = ((b.right - b.left) * w).roundToInt().coerceAtLeast(4)
            val ph = ((b.bottom - b.top) * h).roundToInt().coerceAtLeast(8)
            m.measure(Constraints.fixed(pw, ph))
        }
        layout(w, h) {
            marks.forEachIndexed { i, b ->
                val p = placeables[i]
                val x = (b.left * w).roundToInt().coerceIn(0, (w - p.width).coerceAtLeast(0))
                val y = (b.top * h).roundToInt().coerceIn(0, (h - p.height).coerceAtLeast(0))
                p.placeRelative(x, y)
            }
        }
    }
}

private data class MarkBox(val left: Float, val right: Float, val top: Float, val bottom: Float, val current: Boolean)

/** Where the matches stand, in fractions of the page's width and height, line by line. */
private fun layoutMarks(body: String, query: String, currentOn: Int): List<MarkBox> {
    if (query.isEmpty()) return emptyList()
    val lines = body.split('\n')
    if (lines.isEmpty()) return emptyList()
    val maxLine = (lines.maxOfOrNull { it.length } ?: 1).coerceAtLeast(1)
    val lineHeight = 1f / lines.size
    val out = ArrayList<MarkBox>()
    var on = 0
    lines.forEachIndexed { li, line ->
        if (line.isNotEmpty()) {
            var from = 0
            while (from <= line.length - query.length) {
                val at = line.indexOf(query, from, ignoreCase = true)
                if (at < 0) break
                on += 1
                val left = at.toFloat() / maxLine
                val right = ((at + query.length).toFloat() / maxLine).coerceAtMost(1f)
                val top = li * lineHeight
                out.add(MarkBox(left, right, top, top + lineHeight, on == currentOn))
                from = at + query.length
            }
        }
    }
    return out
}

/** The web links on a page as places to tap; a tap asks first (DA-1505). */
@Composable
private fun PdfLinks(engine: PdfEngine, page: Int, size: PdfPageSize, onLink: (String) -> Unit, modifier: Modifier) {
    val links by produceState<List<PdfLink>>(initialValue = emptyList(), engine, page) { value = engine.links(page) }
    val list = links
    if (list.isEmpty()) return
    val wPts = size.width.coerceAtLeast(1).toFloat()
    val hPts = size.height.coerceAtLeast(1).toFloat()
    Layout(
        modifier = modifier,
        content = {
            list.forEach { link ->
                Box(
                    Modifier
                        .clickable(role = Role.Button) { onLink(link.url) }
                        .semantics { contentDescription = link.url },
                )
            }
        },
    ) { measurables, constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val placeables = measurables.mapIndexed { i, m ->
            val l = list[i]
            val pw = ((l.right - l.left) / wPts * w).roundToInt().coerceAtLeast(1)
            val ph = ((l.bottom - l.top) / hPts * h).roundToInt().coerceAtLeast(1)
            m.measure(Constraints.fixed(pw, ph))
        }
        layout(w, h) {
            list.forEachIndexed { i, l ->
                val p = placeables[i]
                val x = (l.left / wPts * w).roundToInt().coerceIn(0, (w - p.width).coerceAtLeast(0))
                val y = (l.top / hPts * h).roundToInt().coerceIn(0, (h - p.height).coerceAtLeast(0))
                p.placeRelative(x, y)
            }
        }
    }
}

/** Two fingers change the zoom; one finger is left to the scroll. */
private suspend fun PointerInputScope.detectPinch(onZoom: (Float) -> Unit) {
    awaitEachGesture {
        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.filter { it.pressed }
            if (pressed.size >= 2) {
                val factor = event.calculateZoom()
                if (factor != 1f) {
                    onZoom(factor)
                    pressed.forEach { it.consume() }
                }
            }
            if (event.changes.none { it.pressed }) break
        }
    }
}
