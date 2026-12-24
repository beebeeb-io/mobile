package io.beebeeb.drive.areas.office

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.beebeeb.drive.R
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import java.text.NumberFormat
import kotlin.math.max

/**
 * DA-1508: the grid of one sheet. A LazyColumn of rows sharing one horizontal ScrollState, a sticky header for the
 * column letters, and the row numbers outside the sideways scroll. A tapped cell is outlined and DA-1508b shows its
 * whole value in a line above the letters. Pinching zooms the grid; back takes the line away before it leaves the file.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SheetGridView(grid: SheetGrid, modifier: Modifier = Modifier) {
    val c = Ak.colors
    var selected by remember(grid) { mutableStateOf<Pair<Int, Int>?>(null) }
    var zoom by remember(grid) { mutableFloatStateOf(1f) }
    val hScroll = remember(grid) { ScrollState(0) }
    val listState = rememberLazyListState()
    val numberFormat = remember { NumberFormat.getIntegerInstance() }
    val rowNumber = 34.dp * zoom
    val bases = remember(grid) { columnBases(grid) }
    val cellStyle = Ak.type.body.copy(
        fontSize = (13f * zoom).sp,
        lineHeight = (20f * zoom).sp,
        fontFeatureSettings = "tnum",
    )
    val headStyle = Ak.type.cap.copy(
        fontSize = (12f * zoom).sp,
        lineHeight = (16f * zoom).sp,
        fontWeight = FontWeight.Medium,
    )
    val rowHeight = 40.dp * zoom

    BackHandler(enabled = selected != null) { selected = null }

    if (grid.empty) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            AEmpty(
                icon = AkIcon.Sheet,
                title = stringResource(R.string.sheet_empty_title),
                text = stringResource(R.string.sheet_empty_sheet_text),
            )
        }
        return
    }

    Column(modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = selected != null,
            enter = expandVertically(tween(180)) + fadeIn(tween(180)),
            exit = fadeOut(tween(140)) + shrinkVertically(tween(180)),
        ) {
            val cell = selected
            if (cell != null) {
                val name = SheetReader.columnName(cell.second) + (cell.first + 1)
                val value = grid.rows.getOrNull(cell.first)?.getOrNull(cell.second)?.text.orEmpty()
                val spoken = if (value.isEmpty()) {
                    name
                } else {
                    stringResource(R.string.sheet_cell_a11y, name, value)
                }
                Column(Modifier.fillMaxWidth().background(c.surface)) {
                    Line()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 16.dp)
                            .semantics(mergeDescendants = true) {
                                contentDescription = spoken
                                liveRegion = LiveRegionMode.Polite
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = name,
                            modifier = Modifier.clearAndSetSemantics { },
                            style = Ak.type.sub.copy(fontWeight = FontWeight.SemiBold),
                            color = c.ink,
                            maxLines = 1,
                            softWrap = false,
                        )
                        if (value.isNotEmpty()) {
                            Spacer(Modifier.width(12.dp))
                            Box(Modifier.width(1.dp).height(20.dp).background(c.line))
                            Spacer(Modifier.width(12.dp))
                            val lineScroll = remember(cell) { ScrollState(0) }
                            SelectionContainer {
                                Text(
                                    text = value,
                                    modifier = Modifier.horizontalScroll(lineScroll),
                                    style = Ak.type.body.copy(fontSize = 15.sp, lineHeight = 20.sp),
                                    color = c.ink,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }
        }
        Line(Modifier.fillMaxWidth())
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(grid) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.changes.count { it.pressed } >= 2) {
                                val change = event.calculateZoom()
                                if (change != 1f) {
                                    zoom = (zoom * change).coerceIn(0.8f, 2.2f)
                                    event.changes.forEach { if (it.pressed) it.consume() }
                                }
                            }
                            if (event.changes.none { it.pressed }) break
                        }
                    }
                },
        ) {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                stickyHeader(key = "letters") {
                    Row(Modifier.fillMaxWidth().background(c.surface)) {
                        Box(Modifier.width(rowNumber).heightIn(min = rowHeight).border(0.5.dp, c.line)) {}
                        Box(Modifier.weight(1f).horizontalScroll(hScroll)) {
                            Row {
                                for (column in 0 until grid.columns) {
                                    val width = bases.getOrElse(column) { 64.dp } * zoom
                                    Box(
                                        Modifier.width(width).heightIn(min = rowHeight).border(0.5.dp, c.line).padding(horizontal = 8.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = SheetReader.columnName(column),
                                            modifier = Modifier.fillMaxWidth(),
                                            style = headStyle,
                                            color = c.sub,
                                            textAlign = TextAlign.Center,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                items(count = grid.rows.size, key = { it }) { index ->
                    BodyRow(
                        index = index,
                        grid = grid,
                        bases = bases,
                        zoom = zoom,
                        hScroll = hScroll,
                        rowNumber = rowNumber,
                        rowHeight = rowHeight,
                        cellStyle = cellStyle,
                        headStyle = headStyle,
                        selected = selected,
                        onSelect = { picked -> selected = if (selected == picked) null else picked },
                    )
                }
                if (grid.more) {
                    item(key = "more") {
                        Text(
                            text = stringResource(R.string.sheet_showing_first, numberFormat.format(minOf(2_000, grid.totalRows))),
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            style = Ak.type.sub,
                            color = c.sub,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Line(modifier: Modifier = Modifier) {
    Box(modifier.height(0.5.dp).background(Ak.colors.line))
}

@Composable
private fun BodyRow(
    index: Int,
    grid: SheetGrid,
    bases: List<Dp>,
    zoom: Float,
    hScroll: ScrollState,
    rowNumber: Dp,
    rowHeight: Dp,
    cellStyle: TextStyle,
    headStyle: TextStyle,
    selected: Pair<Int, Int>?,
    onSelect: (Pair<Int, Int>) -> Unit,
) {
    val c = Ak.colors
    val row = grid.rows.getOrElse(index) { emptyList() }
    Row(Modifier.fillMaxWidth().background(c.surface)) {
        Box(
            Modifier.width(rowNumber).heightIn(min = rowHeight).border(0.5.dp, c.line),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "${index + 1}",
                modifier = Modifier.clearAndSetSemantics { },
                style = headStyle,
                color = c.sub,
                maxLines = 1,
            )
        }
        Box(Modifier.weight(1f).horizontalScroll(hScroll)) {
            Row {
                for (column in 0 until grid.columns) {
                    val width = bases.getOrElse(column) { 64.dp } * zoom
                    val cell = row.getOrElse(column) { SheetCell("", false) }
                    val name = SheetReader.columnName(column) + (index + 1)
                    val spoken = if (cell.text.isEmpty()) {
                        name
                    } else {
                        stringResource(R.string.sheet_cell_a11y, name, cell.text)
                    }
                    val isSelected = selected == (index to column)
                    val numeric = grid.numeric.getOrElse(column) { cell.numeric }
                    Box(
                        modifier = Modifier
                            .width(width)
                            .heightIn(min = rowHeight)
                            .border(if (isSelected) 2.dp else 0.5.dp, if (isSelected) c.ink else c.line)
                            .clickable { onSelect(index to column) }
                            .semantics(mergeDescendants = true) { contentDescription = spoken }
                            .padding(horizontal = 8.dp),
                        contentAlignment = if (numeric) Alignment.CenterEnd else Alignment.CenterStart,
                    ) {
                        Text(
                            text = cell.text,
                            modifier = Modifier.fillMaxWidth(),
                            style = cellStyle,
                            color = c.ink,
                            textAlign = if (numeric) TextAlign.End else TextAlign.Start,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/** A column is as wide as its longest shown value, between 64 and 120, so long texts are cut off to be read in full. */
private fun columnBases(grid: SheetGrid): List<Dp> {
    val out = ArrayList<Dp>(grid.columns)
    for (column in 0 until grid.columns) {
        var longest = 0
        for (row in grid.rows) {
            val text = row.getOrNull(column)?.text ?: continue
            if (text.length > longest) longest = text.length
        }
        val width = max(64f, (longest * 7.2f + 16f).coerceAtMost(120f))
        out.add(width.dp)
    }
    return out
}
