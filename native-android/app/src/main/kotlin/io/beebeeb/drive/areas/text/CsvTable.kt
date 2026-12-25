package io.beebeeb.drive.areas.text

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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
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
import io.beebeeb.kit.Ak

/** The rows of a CSV or TSV file as parsed off the main thread, ready to draw: the first 2,000 rows are kept. */
internal class CsvTable(
    val delimiter: Char,
    val header: List<String>,
    val rows: List<List<String>>,
    val widths: List<Int>,
    val numeric: List<Boolean>,
    val total: Int,
    val columns: Int,
)

private fun delimiterOf(text: String, tabs: Boolean): Char {
    if (tabs) return '\t'
    val first = text.lineSequence().firstOrNull() ?: ""
    return listOf(',', ';', '\t').maxByOrNull { ch -> first.count { it == ch } } ?: ','
}

private fun readCsv(text: String, delimiter: Char, keep: Int): Pair<List<List<String>>, Int> {
    val rows = ArrayList<List<String>>()
    var row = ArrayList<String>()
    val field = StringBuilder()
    var quoted = false
    var total = 0
    fun endRow() {
        row.add(field.toString())
        field.setLength(0)
        if (!(row.size == 1 && row[0].isEmpty())) {
            total++
            if (rows.size < keep) rows.add(row.toList())
        }
        row = ArrayList()
    }
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        i++
        if (quoted) {
            if (ch != '"') {
                field.append(ch)
            } else if (i < text.length && text[i] == '"') {
                field.append(ch)
                i++
            } else {
                quoted = false
            }
        } else if (ch == '"' && field.isEmpty()) {
            quoted = true
        } else if (ch == delimiter) {
            row.add(field.toString())
            field.setLength(0)
        } else if (ch == '\n' || ch == '\r') {
            if (ch == '\r' && i < text.length && text[i] == '\n') i++
            endRow()
        } else {
            field.append(ch)
        }
    }
    if (field.isNotEmpty() || row.isNotEmpty()) endRow()
    return rows to total
}

private fun isNumber(text: String): Boolean {
    val digits = text.trim().filter { it !in ",. %€\$" }
    return digits.isNotEmpty() && digits.toDoubleOrNull() != null
}

internal fun parseCsv(text: String, tabs: Boolean, limit: Int = 2000): CsvTable {
    val delimiter = delimiterOf(text, tabs)
    val (kept, countAll) = readCsv(text, delimiter, limit + 1)
    var all = kept
    var total = countAll
    val maxColumns = all.maxOfOrNull { it.size } ?: 0
    val columns = minOf(maxColumns, 100)
    val header: List<String>
    if (all.isNotEmpty() && all.first().none { isNumber(it) }) {
        val first = all.first()
        header = List(columns) { first.getOrElse(it) { "" } }
        all = all.drop(1)
        total -= 1
    } else {
        header = List(columns) { ('A'.code + it % 26).toChar().toString() }
        all = all.take(limit)
    }
    val rows = all
    val widths = List(columns) { column ->
        val longest = maxOf(
            header.getOrElse(column) { "" }.length,
            rows.maxOfOrNull { row -> row.getOrNull(column)?.length ?: 0 } ?: 0,
        )
        minOf(18, maxOf(3, longest))
    }
    val numeric = List(columns) { column ->
        val values = rows.take(50).mapNotNull { row -> row.getOrNull(column)?.takeIf { it.isNotEmpty() } }
        values.isNotEmpty() && values.all { isNumber(it) }
    }
    return CsvTable(delimiter, header, rows, widths, numeric, total, columns)
}

private fun columnWidths(table: CsvTable, maxWidth: Dp, rowNumber: Dp): List<Dp> {
    val base = table.widths.map { minOf(200.dp, maxOf(32.dp, 8.dp * it + 20.dp)) }
    val sum = base.fold(0.dp) { acc, w -> acc + w }
    val room = maxWidth - rowNumber
    if (base.isEmpty() || sum >= room) return base
    val extra = (room - sum) / base.size
    return base.map { it + extra }
}

/**
 * The grid of a CSV or TSV file: a sticky header for the column names, row numbers outside the sideways scroll,
 * a tapped cell outlined with its full value in a line above the header.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CsvTableView(table: CsvTable, partial: Boolean, modifier: Modifier = Modifier) {
    val c = Ak.colors
    var selected by remember(table) { mutableStateOf<Pair<Int, Int>?>(null) }
    val hScroll = rememberScrollState()
    val listState = rememberLazyListState()
    val rowNumber = 28.dp
    val cellStyle = Ak.type.body.copy(fontSize = 13.sp, lineHeight = 20.sp, fontFeatureSettings = "tnum")
    BackHandler(enabled = selected != null) { selected = null }
    val shown = if (partial) maxOf(table.rows.size - 1, 0) else table.rows.size

    val kind = stringResource(
        when (table.delimiter) {
            '\t' -> R.string.text_sep_tab
            ';' -> R.string.text_sep_semicolon
            else -> R.string.text_sep_comma
        }
    )
    val columns = if (table.columns == 1) {
        stringResource(R.string.text_columns_one, table.columns)
    } else {
        stringResource(R.string.text_columns_many, table.columns)
    }
    val info = if (partial) {
        stringResource(R.string.text_shape_two, kind, columns)
    } else {
        val rows = if (table.total == 1) stringResource(R.string.text_rows_one) else stringResource(R.string.text_rows_many, table.total)
        stringResource(R.string.text_shape_three, kind, columns, rows)
    }

    Column(modifier) {
        Text(info, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), style = Ak.type.sub, color = c.sub)
        AnimatedVisibility(
            visible = selected != null,
            enter = expandVertically(tween(180)) + fadeIn(tween(180)),
            exit = fadeOut(tween(140)) + shrinkVertically(tween(180)),
        ) {
            val cell = selected
            if (cell != null) {
                val name = table.header.getOrElse(cell.second) { "" }
                val value = table.rows.getOrNull(cell.first)?.getOrNull(cell.second) ?: ""
                val line = if (value.isEmpty()) {
                    stringResource(R.string.text_cell_line_empty, name, cell.first + 1)
                } else {
                    stringResource(R.string.text_cell_line, name, cell.first + 1, value)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 16.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SelectionContainer {
                        Text(
                            text = line,
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            style = Ak.type.body,
                            color = c.ink,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val widths = remember(table, maxWidth) { columnWidths(table, maxWidth, rowNumber) }
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                stickyHeader(key = "header") { HeaderRow(table, widths, hScroll, rowNumber, cellStyle) }
                items(count = shown, key = { it }) { index ->
                    BodyRow(index, table, widths, hScroll, rowNumber, cellStyle, selected) { selected = if (selected == it) null else it }
                }
                if (partial || table.total > table.rows.size) {
                    item(key = "more") {
                        val words = if (partial) {
                            stringResource(R.string.text_showing_rows_first, shown)
                        } else {
                            stringResource(R.string.text_showing_rows_of, shown, table.total)
                        }
                        Text(words, Modifier.padding(16.dp), style = Ak.type.sub, color = c.sub)
                    }
                }
            }
        }
    }
}

@Composable
private fun HeaderRow(table: CsvTable, widths: List<Dp>, hScroll: ScrollState, rowNumber: Dp, style: TextStyle) {
    val c = Ak.colors
    Row(Modifier.fillMaxWidth().background(c.surface)) {
        Box(Modifier.width(rowNumber).heightIn(min = 40.dp).border(0.5.dp, c.line)) {}
        Box(Modifier.weight(1f).horizontalScroll(hScroll)) {
            Row {
                for (column in 0 until table.columns) {
                    val width = widths.getOrElse(column) { 0.dp }
                    Box(
                        Modifier.width(width).heightIn(min = 40.dp).border(0.5.dp, c.line).padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = table.header.getOrElse(column) { "" },
                            modifier = Modifier.fillMaxWidth(),
                            style = style.copy(fontWeight = FontWeight.SemiBold),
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

@Composable
private fun BodyRow(
    index: Int,
    table: CsvTable,
    widths: List<Dp>,
    hScroll: ScrollState,
    rowNumber: Dp,
    style: TextStyle,
    selected: Pair<Int, Int>?,
    onSelect: (Pair<Int, Int>) -> Unit,
) {
    val c = Ak.colors
    val row = table.rows.getOrElse(index) { emptyList() }
    Row(Modifier.fillMaxWidth().background(c.surface)) {
        Box(
            Modifier.width(rowNumber).heightIn(min = 40.dp).border(0.5.dp, c.line),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "${index + 1}",
                modifier = Modifier.clearAndSetSemantics {},
                style = Ak.type.cap.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                color = c.sub,
            )
        }
        Box(Modifier.weight(1f).horizontalScroll(hScroll)) {
            Row {
                for (column in 0 until table.columns) {
                    val width = widths.getOrElse(column) { 0.dp }
                    val value = row.getOrElse(column) { "" }
                    val columnName = table.header.getOrElse(column) { "" }
                    val spoken = if (value.isEmpty()) {
                        columnName
                    } else {
                        stringResource(R.string.text_a11y_cell, columnName, value)
                    }
                    val isSelected = selected == (index to column)
                    val numeric = table.numeric.getOrElse(column) { false }
                    Box(
                        modifier = Modifier
                            .width(width)
                            .heightIn(min = 40.dp)
                            .border(if (isSelected) 2.dp else 0.5.dp, if (isSelected) c.ink else c.line)
                            .clickable { onSelect(index to column) }
                            .semantics(mergeDescendants = true) { contentDescription = spoken }
                            .padding(horizontal = 8.dp),
                        contentAlignment = if (numeric) Alignment.CenterEnd else Alignment.CenterStart,
                    ) {
                        Text(
                            text = value,
                            modifier = Modifier.fillMaxWidth(),
                            style = style,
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
