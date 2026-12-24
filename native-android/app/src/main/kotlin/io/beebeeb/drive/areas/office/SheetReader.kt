package io.beebeeb.drive.areas.office

import android.util.Xml
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile
import kotlin.math.max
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

/** The result of reading a workbook: its sheets, or why it could not be shown. */
internal sealed interface SheetRead {
    class Ready(val sheets: List<SheetGrid>) : SheetRead
    data object OldFormat : SheetRead
    data object TooLarge : SheetRead
    data object Unreadable : SheetRead
}

/** One cell style: only its number-format id is needed here. */
private class SheetStyle(val numFmtId: Int)

private const val MAX_ROWS = 2_000
private const val MAX_UNPACKED = 200L * 1024L * 1024L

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
        } catch (_: Exception) {
            return SheetRead.Unreadable
        }
        return try {
            val budget = Budget()
            val workbook = entry(zip, "xl/workbook.xml", budget) ?: return SheetRead.Unreadable
            val rels = entry(zip, "xl/_rels/workbook.xml.rels", budget)?.use { readRels(it) } ?: emptyMap()
            val sheets = readWorkbook(workbook, rels).also { workbook.close() }
            if (sheets.isEmpty()) return SheetRead.Ready(emptyList())
            val shared = entry(zip, "xl/sharedStrings.xml", budget)?.use { readShared(it) } ?: emptyList()
            val styles = entry(zip, "xl/styles.xml", budget)?.use { readStyles(it) } ?: emptyList()
            val out = ArrayList<SheetGrid>(sheets.size)
            for ((title, path) in sheets) {
                val part = entry(zip, path, budget) ?: continue
                out.add(part.use { readSheet(it, title, shared, styles) })
            }
            SheetRead.Ready(out)
        } catch (_: TooLarge) {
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

    private fun readWorkbook(stream: InputStream, rels: Map<String, String>): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val parser = parserOn(stream)
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && local(parser) == "sheet") {
                val title = parser.getAttributeValue(null, "name") ?: "Sheet ${out.size + 1}"
                val rid = attributeEnding(parser, ":id")
                val target = rid?.let { rels[it] }
                normalizeTarget(target)?.let { out.add(title to it) }
            }
            event = parser.next()
        }
        return out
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
        val out = ArrayList<SheetStyle>()
        val parser = parserOn(stream)
        var event = parser.eventType
        var inCells = false
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (local(parser)) {
                    "cellXfs" -> inCells = true
                    "xf" -> if (inCells) {
                        val fmt = parser.getAttributeValue(null, "numFmtId")?.toIntOrNull() ?: 0
                        out.add(SheetStyle(fmt))
                    }
                }
            } else if (event == XmlPullParser.END_TAG && local(parser) == "cellXfs") {
                inCells = false
            }
            event = parser.next()
        }
        return out
    }

    private fun readSheet(stream: InputStream, name: String, shared: List<String>, styles: List<SheetStyle>): SheetGrid {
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
                        maxColumn = max(maxColumn, nextColumn + 1)
                        nextColumn += 1
                        value = null
                        inline = null
                    }
                    "v" -> value = parser.nextText()
                    "is" -> inline = StringBuilder()
                    "t" -> if (inline != null) inline.append(parser.nextText())
                }
                XmlPullParser.END_TAG -> if (local(parser) == "c") {
                    val col = (cellRef?.let { columnOf(it) }?.takeIf { it >= 0 }) ?: (nextColumn - 1)
                    val raw = when (cellType) {
                        "s" -> value?.toIntOrNull()?.let { shared.getOrNull(it) }
                        "inlineStr" -> inline?.toString()
                        "b" -> value?.let { if (it == "1" || it.equals("true", true)) "TRUE" else "FALSE" }
                        else -> value
                    }
                    if (col >= 0 && raw != null && raw.isNotEmpty()) {
                        if (rowIndex in 0 until MAX_ROWS) {
                            val row = rows[rowIndex] ?: LinkedHashMap<Int, SheetCell>().also { rows[rowIndex] = it }
                            row[col] = SheetCell(raw, isNumeric(raw, cellType))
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
        val columns = max(1, maxColumn)
        val shown = minOf(totalRows, MAX_ROWS)
        val outRows = ArrayList<List<SheetCell>>(shown)
        val numeric = BooleanArray(columns)
        for (r in 0 until shown) {
            val map = rows[r]
            val cells = ArrayList<SheetCell>(columns)
            for (c in 0 until columns) {
                val cell = map?.get(c) ?: SheetCell("", false)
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

    /** A1 -> 0, B1 -> 1, AA1 -> 26; -1 when the reference is not one. */
    internal fun columnOf(ref: String): Int {
        var col = 0
        var seen = false
        for (ch in ref) {
            when (ch) {
                in 'A'..'Z' -> {
                    col = col * 26 + (ch - 'A' + 1)
                    seen = true
                }
                in 'a'..'z' -> {
                    col = col * 26 + (ch - 'a' + 1)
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
        val cleaned = raw.trim().replace(',', '.').let { if (it.startsWith("−")) "-" + it.substring(1) else it }
        if (cleaned.isEmpty() || cleaned == "-" || cleaned == ".") return false
        return cleaned.toDoubleOrNull() != null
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
