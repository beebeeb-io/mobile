package io.beebeeb.drive.areas.office

import android.util.Xml
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToLong
import org.xmlpull.v1.XmlPullParser

/** One sheet of a workbook, as far as the phone shows it: its name and its rows. */
internal class SheetGrid(
    val name: String,
    val rows: List<List<SheetCell>>,
    val columns: Int,
    val numeric: List<Boolean>,
    val totalRows: Int,
    val more: Boolean,
) {
    val empty: Boolean get() = totalRows == 0 || columns == 0
}

/** One cell: its text as it stands in the file, and whether it is a number (right aligned). */
internal class SheetCell(val text: String, val numeric: Boolean)

internal val EMPTY = SheetCell("", false)

/** The result of reading a workbook: its sheets, or why it could not be shown. */
internal sealed interface SheetRead {
    class Ready(val sheets: List<SheetGrid>) : SheetRead
    data object OldFormat : SheetRead
    data object TooLarge : SheetRead
    data object Unreadable : SheetRead
}

/** One cell style: its number-format id and the custom code when the file names one. */
private class SheetStyle(val numFmtId: Int, val formatCode: String?)

/** The workbook's sheets and its date system (1900 or 1904). */
private class Workbook(val sheets: List<Pair<String, String>>, val date1904: Boolean)

private const val MAX_ROWS = 2_000
private const val MAX_COLUMNS = 16_384
private const val SHOWN_COLUMNS = 512
private const val MAX_UNPACKED = 200L * 1024L * 1024L

private val DayFormat = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.getDefault())
private val ClockFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.UK)
private val ClockSecondsFormat = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.UK)
private val Epoch1900 = LocalDate.of(1899, 12, 30)
private val Epoch1900Early = LocalDate.of(1899, 12, 31)
private val Epoch1904 = LocalDate.of(1904, 1, 1)

/** How a numeric cell shows: as written, as a date or time, or as a percentage. */
private enum class FormatKind { Plain, Date, Time, DateTime, Percent }

/**
 * Reads an .xlsx workbook with java.util.zip and XmlPullParser. Only the saved results in the file are read: a formula
 * is never calculated here. A file that unpacks to more than 200 MB is refused. Old .xls files are named as such so
 * the screen can show the page of DA-1517.
 */
internal object SheetReader {
    fun read(file: File, name: String): SheetRead {
        if (name.substringAfterLast('.', "").lowercase() == "xls") return SheetRead.OldFormat
        val zip = try {
            ZipFile(file)
        } catch (_: OutOfMemoryError) {
            return SheetRead.TooLarge
        } catch (_: Exception) {
            return SheetRead.Unreadable
        }
        return try {
            val budget = Budget()
            val workbook = entry(zip, "xl/workbook.xml", budget) ?: return SheetRead.Unreadable
            val rels = entry(zip, "xl/_rels/workbook.xml.rels", budget)?.use { readRels(it) } ?: emptyMap()
            val book = readWorkbook(workbook, rels).also { workbook.close() }
            val sheets = book.sheets
            if (sheets.isEmpty()) return SheetRead.Ready(emptyList())
            val shared = entry(zip, "xl/sharedStrings.xml", budget)?.use { readShared(it) } ?: emptyList()
            val styles = entry(zip, "xl/styles.xml", budget)?.use { readStyles(it) } ?: emptyList()
            val out = ArrayList<SheetGrid>(sheets.size)
            for ((title, path) in sheets) {
                val part = entry(zip, path, budget) ?: continue
                out.add(part.use { readSheet(it, title, shared, styles, book.date1904) })
            }
            SheetRead.Ready(out)
        } catch (_: TooLarge) {
            SheetRead.TooLarge
        } catch (_: OutOfMemoryError) {
            SheetRead.TooLarge
        } catch (_: Exception) {
            SheetRead.Unreadable
        } finally {
            runCatching { zip.close() }
        }
    }

    /** Reads one zip entry through a counting stream, so a declared size that lies cannot pass the limit. */
    private fun entry(zip: ZipFile, path: String, budget: Budget): InputStream? {
        val found = zip.getEntry(path) ?: return null
        val raw = zip.getInputStream(found)
        return object : InputStream() {
            override fun read(): Int {
                val b = raw.read()
                if (b >= 0) budget.add(1)
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = raw.read(b, off, len)
                if (n > 0) budget.add(n.toLong())
                return n
            }

            override fun close() = raw.close()
        }
    }

    private fun parserOn(stream: InputStream): XmlPullParser {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(stream, null)
        return parser
    }

    private fun local(parser: XmlPullParser): String = parser.name?.substringAfter(':') ?: ""

    private fun readWorkbook(stream: InputStream, rels: Map<String, String>): Workbook {
        val out = ArrayList<Pair<String, String>>()
        var date1904 = false
        val parser = parserOn(stream)
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (local(parser)) {
                    "workbookPr" -> {
                        val v = parser.getAttributeValue(null, "date1904")
                        date1904 = v == "1" || v.equals("true", ignoreCase = true)
                    }
                    "sheet" -> {
                        val title = parser.getAttributeValue(null, "name") ?: "Sheet ${out.size + 1}"
                        val rid = attributeEnding(parser, ":id")
                        val target = rid?.let { rels[it] }
                        normalizeTarget(target)?.let { out.add(title to it) }
                    }
                }
            }
            event = parser.next()
        }
        return Workbook(out, date1904)
    }

    private fun readRels(stream: InputStream): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val parser = parserOn(stream)
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && local(parser) == "Relationship") {
                val id = parser.getAttributeValue(null, "Id")
                val target = parser.getAttributeValue(null, "Target")
                if (id != null && target != null) out[id] = target
            }
            event = parser.next()
        }
        return out
    }

    /** An attribute by its local name, with or without a namespace prefix. */
    private fun attributeEnding(parser: XmlPullParser, suffix: String): String? {
        for (i in 0 until parser.attributeCount) {
            val attr = parser.getAttributeName(i)
            if (attr.substringAfter(':').endsWith(suffix.removePrefix(":"))) return parser.getAttributeValue(i)
        }
        return null
    }

    private fun normalizeTarget(target: String?): String? {
        if (target.isNullOrBlank()) return null
        val cleaned = target.trim().trimStart('/')
        return if (cleaned.startsWith("xl/")) cleaned else "xl/$cleaned"
    }

    private fun readShared(stream: InputStream): List<String> {
        val out = ArrayList<String>()
        val parser = parserOn(stream)
        var event = parser.eventType
        var current: StringBuilder? = null
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (local(parser)) {
                    "si" -> current = StringBuilder()
                    "t" -> if (current != null) current.append(parser.nextText())
                }
            } else if (event == XmlPullParser.END_TAG && local(parser) == "si") {
                current?.let { out.add(it.toString()) }
                current = null
            }
            event = parser.next()
        }
        return out
    }

    private fun readStyles(stream: InputStream): List<SheetStyle> {
        val codes = HashMap<Int, String>()
        val ids = ArrayList<Int>()
        val parser = parserOn(stream)
        var event = parser.eventType
        var inCells = false
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (local(parser)) {
                    "numFmt" -> {
                        val id = parser.getAttributeValue(null, "numFmtId")?.toIntOrNull()
                        val code = parser.getAttributeValue(null, "formatCode")
                        if (id != null && code != null) codes[id] = code
                    }
                    "cellXfs" -> inCells = true
                    "xf" -> if (inCells) {
                        ids.add(parser.getAttributeValue(null, "numFmtId")?.toIntOrNull() ?: 0)
                    }
                }
            } else if (event == XmlPullParser.END_TAG && local(parser) == "cellXfs") {
                inCells = false
            }
            event = parser.next()
        }
        return ids.map { SheetStyle(it, codes[it]) }
    }

    private fun readSheet(
        stream: InputStream,
        name: String,
        shared: List<String>,
        styles: List<SheetStyle>,
        date1904: Boolean,
    ): SheetGrid {
        val parser = parserOn(stream)
        val rows = arrayOfNulls<LinkedHashMap<Int, SheetCell>>(MAX_ROWS)
        var totalRows = 0
        var maxColumn = 0
        var lastRow = -1
        var rowIndex = 0
        var nextColumn = 0
        var cellRef: String? = null
        var cellType: String? = null
        var cellStyle = 0
        var value: String? = null
        var inline: StringBuilder? = null
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (local(parser)) {
                    "row" -> {
                        rowIndex = parser.getAttributeValue(null, "r")?.toIntOrNull()?.minus(1) ?: (lastRow + 1)
                        lastRow = rowIndex
                        totalRows = max(totalRows, rowIndex + 1)
                        nextColumn = 0
                    }
                    "c" -> {
                        cellRef = parser.getAttributeValue(null, "r")
                        cellType = parser.getAttributeValue(null, "t")
                        cellStyle = parser.getAttributeValue(null, "s")?.toIntOrNull() ?: 0
                        val refColumn = cellRef?.let { columnOf(it) }?.takeIf { it >= 0 }
                        nextColumn = refColumn ?: nextColumn
                        nextColumn += 1
                        value = null
                        inline = null
                    }
                    "v" -> value = parser.nextText()
                    "is" -> inline = StringBuilder()
                    "t" -> if (inline != null) inline.append(parser.nextText())
                }
                XmlPullParser.END_TAG -> if (local(parser) == "c") {
                    val col = cellRef?.let { columnOf(it) } ?: (nextColumn - 1)
                    val raw = when (cellType) {
                        "s" -> value?.toIntOrNull()?.let { shared.getOrNull(it) }
                        "inlineStr" -> inline?.toString()
                        "b" -> value?.let { if (it == "1" || it.equals("true", true)) "TRUE" else "FALSE" }
                        else -> value
                    }
                    if (col in 0 until MAX_COLUMNS && raw != null && raw.isNotEmpty()) {
                        if (rowIndex in 0 until MAX_ROWS) {
                            maxColumn = max(maxColumn, col + 1)
                            val row = rows[rowIndex] ?: LinkedHashMap<Int, SheetCell>().also { rows[rowIndex] = it }
                            val shownText = showValue(raw, cellType, styles.getOrNull(cellStyle), date1904)
                            row[col] = SheetCell(shownText, isNumeric(raw, cellType))
                        }
                    }
                    cellRef = null
                    cellType = null
                    inline = null
                    value = null
                }
            }
            event = parser.next()
        }
        val columns = minOf(max(1, maxColumn), SHOWN_COLUMNS)
        val shown = minOf(totalRows, MAX_ROWS)
        val outRows = ArrayList<List<SheetCell>>(shown)
        val numeric = BooleanArray(columns)
        for (r in 0 until shown) {
            val map = rows[r]
            val cells = ArrayList<SheetCell>(columns)
            for (c in 0 until columns) {
                val cell = map?.get(c) ?: EMPTY
                if (cell.numeric) numeric[c] = true
                cells.add(cell)
            }
            outRows.add(cells)
        }
        return SheetGrid(
            name = name,
            rows = outRows,
            columns = columns,
            numeric = numeric.toList(),
            totalRows = totalRows,
            more = totalRows > MAX_ROWS,
        )
    }

    /** A1 -> 0, B1 -> 1, AA1 -> 26; -1 when the reference is not one or past column 16,384. */
    internal fun columnOf(ref: String): Int {
        var col = 0
        var seen = false
        for (ch in ref) {
            when (ch) {
                in 'A'..'Z' -> {
                    col = col * 26 + (ch - 'A' + 1)
                    if (col > MAX_COLUMNS) return -1
                    seen = true
                }
                in 'a'..'z' -> {
                    col = col * 26 + (ch - 'a' + 1)
                    if (col > MAX_COLUMNS) return -1
                    seen = true
                }
                in '0'..'9' -> break
                else -> return -1
            }
        }
        return if (seen) col - 1 else -1
    }

    /** The letters of a column: 0 -> A, 25 -> Z, 26 -> AA. */
    internal fun columnName(index: Int): String {
        var n = index + 1
        val out = StringBuilder()
        while (n > 0) {
            val rem = (n - 1) % 26
            out.insert(0, ('A' + rem))
            n = (n - 1) / 26
        }
        return out.toString()
    }

    private fun isNumeric(raw: String, type: String?): Boolean {
        if (type == "s" || type == "inlineStr" || type == "b" || type == "e" || type == "str") return false
        val cleaned = cleanedNumber(raw)
        if (cleaned.isEmpty() || cleaned == "-" || cleaned == ".") return false
        return cleaned.toDoubleOrNull() != null
    }

    /** The text of a numeric cell with its number format applied when it shows a date, time or percentage. */
    private fun showValue(raw: String, cellType: String?, style: SheetStyle?, date1904: Boolean): String {
        if (cellType != null && cellType != "n") return raw
        return when (formatKind(style)) {
            FormatKind.Plain -> raw
            FormatKind.Percent -> percentText(raw) ?: raw
            FormatKind.Date -> serialText(raw, date1904, FormatKind.Date) ?: raw
            FormatKind.Time -> serialText(raw, date1904, FormatKind.Time) ?: raw
            FormatKind.DateTime -> serialText(raw, date1904, FormatKind.DateTime) ?: raw
        }
    }

    /** What a style's number format shows: built-in ids, or a custom code's own letters outside quotes and brackets. */
    private fun formatKind(style: SheetStyle?): FormatKind {
        if (style == null) return FormatKind.Plain
        val code = style.formatCode
        if (code != null) {
            var date = false
            var time = false
            var percent = false
            var i = 0
            while (i < code.length) {
                when (code[i]) {
                    '"' -> {
                        i++
                        while (i < code.length && code[i] != '"') i++
                    }
                    '[' -> {
                        i++
                        while (i < code.length && code[i] != ']') i++
                    }
                    '\\', '_', '*' -> i++
                    'y', 'Y', 'd', 'D' -> date = true
                    'h', 'H', 's', 'S' -> time = true
                    '%' -> percent = true
                }
                i++
            }
            if (percent) return FormatKind.Percent
            if (date && time) return FormatKind.DateTime
            if (date) return FormatKind.Date
            if (time) return FormatKind.Time
        }
        return when (style.numFmtId) {
            9, 10 -> FormatKind.Percent
            in 14..17 -> FormatKind.Date
            in 18..21, in 45..47 -> FormatKind.Time
            22 -> FormatKind.DateTime
            else -> FormatKind.Plain
        }
    }

    /** 0.12 as a percentage: 12%. */
    private fun percentText(raw: String): String? {
        val cleaned = cleanedNumber(raw)
        if (cleaned.length > 40) return null
        val value = runCatching { BigDecimal(cleaned) }.getOrNull() ?: return null
        val scaled = value.movePointRight(2).stripTrailingZeros()
        if (scaled.scale() < -100 || scaled.scale() > 100) return null
        return scaled.toPlainString() + "%"
    }

    /** A serial date, time or both from the workbook's 1900 or 1904 day count. */
    private fun serialText(raw: String, date1904: Boolean, kind: FormatKind): String? {
        val serial = cleanedNumber(raw).toDoubleOrNull() ?: return null
        if (!serial.isFinite() || serial < 0.0 || serial >= 2_958_466.0) return null
        var days = floor(serial).toLong()
        var secs = ((serial - floor(serial)) * 86_400.0).roundToLong()
        if (secs >= 86_400) {
            days += 1
            secs -= 86_400
        }
        val time = if (secs % 60 == 0L) {
            ClockFormat.format(LocalTime.ofSecondOfDay(secs))
        } else {
            ClockSecondsFormat.format(LocalTime.ofSecondOfDay(secs))
        }
        if (kind == FormatKind.Time) return time
        val date = when {
            date1904 -> Epoch1904.plusDays(days)
            days < 60 -> Epoch1900Early.plusDays(days)
            else -> Epoch1900.plusDays(days)
        }
        if (date.year > 9999) return null
        val day = DayFormat.format(date)
        return if (kind == FormatKind.Date) day else "$day $time"
    }

    private fun cleanedNumber(raw: String): String {
        val trimmed = raw.trim().replace(',', '.')
        return if (trimmed.startsWith("−")) "-" + trimmed.substring(1) else trimmed
    }

    private class Budget {
        private var used = 0L

        fun add(bytes: Long) {
            used += bytes
            if (used > MAX_UNPACKED) throw TooLarge()
        }
    }

    private class TooLarge : IOException()
}
