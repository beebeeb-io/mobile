package io.beebeeb.drive.areas.office

import kotlin.math.ceil

/**
 * Cleans the HTML mammoth makes from a Word file and lays it out as pages, before any of it is shown.
 *
 * Only what a document is made of survives: headings, text, lists, tables, quotes, code, links and inline pictures.
 * Scripts, styles, frames, forms and every attribute that could run or point somewhere are dropped. Text is already
 * escaped by the converter and is kept as it stands; every attribute kept is re-escaped here.
 */
internal object DocxHtml {
    private const val PAGE_UNITS = 17.0
    private const val MAX_PAGES = 80
    private const val CHARS_PER_LINE = 38.0
    private const val MAX_IMAGE_CHARS = 8_000_000
    private const val MAX_ATTR_VALUE = 500_000

    private val ALLOWED: Set<String> = setOf(
        "h1", "h2", "h3", "h4", "h5", "h6", "p", "div", "span", "br", "hr",
        "strong", "b", "em", "i", "u", "s", "strike", "sub", "sup",
        "ul", "ol", "li", "table", "thead", "tbody", "tfoot", "tr", "td", "th",
        "blockquote", "pre", "code", "a", "img", "dl", "dt", "dd", "figure", "figcaption",
    )
    private val VOID: Set<String> = setOf("br", "hr", "img")
    private val SKIP_CONTENT: Set<String> = setOf(
        "script", "style", "iframe", "object", "form", "button", "select", "textarea", "template",
        "noscript", "svg", "math", "video", "audio", "canvas", "applet", "frame", "frameset", "title", "head",
    )
    private val SAFE_HREF = Regex("^(https?://|mailto:)", RegexOption.IGNORE_CASE)
    private val SAFE_IMAGE = Regex("^data:image/(png|jpeg|jpg|gif|webp);base64,[A-Za-z0-9+/=]+$")
    private val TAGS = Regex("<[^>]+>")
    private val SPACES = Regex("\\s+")
    private val TABLE_ROWS = Regex("(?i)<tr[\\s>]")
    private val LIST_ITEMS = Regex("(?i)<li[\\s>]")

    /** Returns the cleaned HTML, with every tag balanced and closed. */
    fun clean(html: String): String {
        val out = StringBuilder(html.length)
        val open = ArrayList<String>()
        var i = 0
        while (i < html.length) {
            val lt = html.indexOf('<', i)
            if (lt < 0) {
                out.append(html.substring(i))
                break
            }
            if (lt > i) out.append(html.substring(i, lt))
            if (html.startsWith("<!--", lt)) {
                val end = html.indexOf("-->", lt + 4)
                i = if (end < 0) html.length else end + 3
                continue
            }
            if (lt + 1 < html.length && (html[lt + 1] == '!' || html[lt + 1] == '?')) {
                val end = html.indexOf('>', lt + 2)
                i = if (end < 0) html.length else end + 1
                continue
            }
            val gt = html.indexOf('>', lt + 1)
            if (gt < 0) break
            val raw = html.substring(lt + 1, gt).trim()
            i = gt + 1
            if (raw.isEmpty()) continue
            val closing = raw.startsWith("/")
            val body = if (closing) raw.substring(1).trim() else raw
            val name = tagName(body)
            if (name.isEmpty() || !name.all { it.isLetterOrDigit() }) continue
            val selfClosed = body.endsWith("/") || name in VOID
            if (name !in ALLOWED) {
                if (!closing && !selfClosed && name in SKIP_CONTENT) i = skipElement(html, i, name)
                continue
            }
            if (closing) {
                val at = open.lastIndexOf(name)
                if (at >= 0) while (open.size > at) out.append("</").append(open.removeAt(open.lastIndex)).append('>')
                continue
            }
            out.append('<').append(name)
            val attrs = cleanAttrs(name, body)
            if (attrs.isNotEmpty()) out.append(' ').append(attrs)
            out.append('>')
            if (!selfClosed) open.add(name)
        }
        while (open.isNotEmpty()) out.append("</").append(open.removeAt(open.lastIndex)).append('>')
        return out.toString()
    }

    /** True when nothing but markup is there: no words and no picture. */
    fun isEmpty(cleaned: String): Boolean {
        val rest = cleaned.replace(TAGS, "").replace(' ', ' ').trim()
        return rest.isEmpty() && !cleaned.contains("<img", ignoreCase = true)
    }

    /** Cuts the cleaned document into pages, each wrapped as a white sheet ready for the WebView. */
    fun pages(cleaned: String): List<String> {
        val parts = blocks(cleaned)
        if (parts.isEmpty()) return emptyList()
        val pages = ArrayList<String>()
        var current = StringBuilder()
        var used = 0.0
        for (part in parts) {
            val weight = weight(part)
            if (current.isNotEmpty() && used + weight > PAGE_UNITS && pages.size < MAX_PAGES - 1) {
                pages += displayPage(current.toString())
                current = StringBuilder()
                used = 0.0
            }
            current.append(part)
            used += weight
        }
        if (current.isNotEmpty()) pages += displayPage(current.toString())
        return pages
    }

    /** One page of paper: white with the fixed dark ink, at most the width of the phone, growing with its text. */
    fun displayPage(bodyHtml: String): String {
        val ink = paperHex(PaperInk)
        val ink2 = paperHex(PaperInk2)
        val line = paperHex(PaperLine)
        return """<!doctype html>
<html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=4, user-scalable=yes">
<style>
html,body{margin:0;padding:0;background:#ffffff;color:$ink;-webkit-text-size-adjust:100%;}
body{padding:28px 24px;font-family:sans-serif;font-size:16px;line-height:1.6;overflow-wrap:anywhere;word-wrap:break-word;}
h1{font-size:24px;line-height:1.25;margin:0 0 16px;font-weight:700;}
h2{font-size:19px;line-height:1.3;margin:20px 0 10px;font-weight:700;}
h3{font-size:17px;line-height:1.35;margin:16px 0 8px;font-weight:600;}
h4,h5,h6{font-size:16px;line-height:1.4;margin:14px 0 8px;font-weight:600;}
p{margin:0 0 12px;}
ul,ol{margin:0 0 12px;padding-left:24px;}
li{margin:0 0 4px;}
table{border-collapse:collapse;width:100%;margin:0 0 12px;font-size:14px;}
td,th{border:1px solid $line;padding:6px 8px;vertical-align:top;text-align:left;}
th{font-weight:600;}
img{max-width:100%;height:auto;display:block;margin:8px 0;}
blockquote{margin:0 0 12px;padding:0 0 0 12px;border-left:3px solid $line;color:$ink2;}
pre{background:#ffffff;border:1px solid $line;padding:12px;border-radius:8px;overflow-x:auto;font-size:13px;line-height:1.5;margin:0 0 12px;}
code{font-family:monospace;font-size:0.92em;}
hr{border:0;border-top:1px solid $line;margin:16px 0;}
a{color:$ink;text-decoration:underline;}
</style></head>
<body>$bodyHtml</body></html>"""
    }

    private fun tagName(body: String): String =
        body.substringBefore(' ').substringBefore('\t').substringBefore('\n').substringBefore('\r')
            .substringBefore('/').trim().lowercase()

    private fun cleanAttrs(tag: String, body: String): String {
        val space = body.indexOfFirst { it.isWhitespace() }
        if (space < 0) return ""
        val rest = body.substring(space).trim().removeSuffix("/").trim()
        if (rest.isEmpty()) return ""
        val out = StringBuilder()
        var i = 0
        while (i < rest.length) {
            while (i < rest.length && rest[i].isWhitespace()) i++
            if (i >= rest.length) break
            val start = i
            while (i < rest.length && !rest[i].isWhitespace() && rest[i] != '=') i++
            val key = rest.substring(start, i).lowercase()
            while (i < rest.length && rest[i].isWhitespace()) i++
            var value: String? = null
            if (i < rest.length && rest[i] == '=') {
                i++
                while (i < rest.length && rest[i].isWhitespace()) i++
                if (i < rest.length && (rest[i] == '"' || rest[i] == '\'')) {
                    val quote = rest[i]
                    i++
                    val vs = i
                    while (i < rest.length && rest[i] != quote) i++
                    value = rest.substring(vs, i)
                    if (i < rest.length) i++
                } else {
                    val vs = i
                    while (i < rest.length && !rest[i].isWhitespace()) i++
                    value = rest.substring(vs, i)
                }
            }
            val raw = value ?: continue
            val cap = if (tag == "img" && key == "src") MAX_IMAGE_CHARS else MAX_ATTR_VALUE
            if (raw.length > cap) continue
            val text = OfficeEntities.decode(raw)
            val kept = when {
                tag == "a" && key == "href" -> SAFE_HREF.containsMatchIn(text.trim())
                tag == "img" && key == "src" -> text.length <= MAX_IMAGE_CHARS && SAFE_IMAGE.matches(text.trim())
                tag == "img" && key == "alt" -> true
                (tag == "td" || tag == "th") && (key == "colspan" || key == "rowspan") ->
                    text.isNotEmpty() && text.length <= 3 && text.all { it.isDigit() }
                else -> false
            }
            if (kept) {
                if (out.isNotEmpty()) out.append(' ')
                out.append(key).append("=\"").append(escapeAttr(text.trim())).append('"')
            }
        }
        return out.toString()
    }

    private fun escapeAttr(text: String): String = buildString(text.length) {
        for (ch in text) when (ch) {
            '&' -> append("&amp;")
            '"' -> append("&quot;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(ch)
        }
    }

    private fun skipElement(html: String, from: Int, name: String): Int {
        val open = Regex("<$name(?=[\\s/>])", RegexOption.IGNORE_CASE)
        val close = Regex("</$name\\s*>", RegexOption.IGNORE_CASE)
        var depth = 1
        var i = from
        while (i < html.length && depth > 0) {
            val nextClose = close.find(html, i) ?: return html.length
            val nextOpen = open.find(html, i)
            if (nextOpen != null && nextOpen.range.first < nextClose.range.first) {
                val end = html.indexOf('>', nextOpen.range.first)
                if (end < 0) return html.length
                val tag = html.substring(nextOpen.range.first, end)
                if (!tag.trimEnd().endsWith("/")) depth++
                i = end + 1
            } else {
                depth--
                i = nextClose.range.last + 1
            }
        }
        return i
    }

    /** The top-level elements of the cleaned HTML, in order. */
    private fun blocks(html: String): List<String> {
        val parts = ArrayList<String>()
        var depth = 0
        var start = 0
        var i = 0
        while (i < html.length) {
            val lt = html.indexOf('<', i)
            if (lt < 0) break
            val gt = html.indexOf('>', lt + 1)
            if (gt < 0) break
            val raw = html.substring(lt + 1, gt).trim()
            i = gt + 1
            if (raw.isEmpty() || raw.startsWith("!") || raw.startsWith("?")) continue
            val closing = raw.startsWith("/")
            val body = if (closing) raw.substring(1).trim() else raw
            val name = tagName(body)
            val selfClosed = body.endsWith("/") || name in VOID
            if (closing) {
                if (depth > 0) depth--
                if (depth == 0 && raw.isNotEmpty()) {
                    parts += html.substring(start, gt + 1)
                    start = gt + 1
                }
            } else if (selfClosed) {
                if (depth == 0) {
                    parts += html.substring(start, gt + 1)
                    start = gt + 1
                }
            } else {
                if (depth == 0) start = lt
                depth++
            }
        }
        if (depth > 0 && start < html.length) parts += html.substring(start)
        return parts
    }

    /** A rough height in body lines, enough to cut pages without laying them out twice. */
    private fun weight(block: String): Double {
        val name = tagName(block.removePrefix("<").substringBefore('>'))
        val text = block.replace(TAGS, " ").replace(SPACES, " ").trim()
        val chars = text.length
        val lines = when (name) {
            "h1" -> maxOf(1.0, ceil(chars / 18.0)) * 1.5 + 0.6
            "h2" -> maxOf(1.0, ceil(chars / 22.0)) * 1.3 + 0.5
            "h3", "h4", "h5", "h6" -> maxOf(1.0, ceil(chars / 26.0)) * 1.15 + 0.4
            "img" -> 9.0
            "hr" -> 1.2
            "table" -> {
                val rows = TABLE_ROWS.findAll(block).count().coerceAtLeast(1)
                rows * 1.8 + ceil(chars / 70.0)
            }
            "pre" -> block.count { it == '\n' } + 1.6
            "blockquote" -> maxOf(1.0, ceil(chars / 34.0)) + 0.8
            "ul", "ol" -> LIST_ITEMS.findAll(block).count().coerceAtLeast(1) * 1.1 + 0.4
            else -> maxOf(1.0, ceil(chars / CHARS_PER_LINE)) + 0.4
        }
        return maxOf(1.0, lines)
    }
}
