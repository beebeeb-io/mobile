package io.beebeeb.drive.areas.text

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.ScrollState
import io.beebeeb.drive.R
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.Ak
import java.net.IDN
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val LINK_TAG = "URL"

/** The most Markdown lines that are laid out (the same as the source view). */
private const val MAX_MARKDOWN_LINES = 500

private class MdRow(val kind: Int, val text: String, val level: Int = 0, val indent: Int = 0)

/** One block already styled off the main thread, ready to draw. */
private class MdBlock(val kind: Int, val text: AnnotatedString, val level: Int = 0, val indent: Int = 0)

/** The blocks of a note, and whether the file continues past the lines shown. */
private class MdDoc(val blocks: List<MdBlock>, val more: Boolean, val shown: Int, val total: Int)

/** The lines of a note that are laid out, and the count of the whole file as buildSource counts it. */
private class MdLines(val lines: List<String>, val more: Boolean, val shown: Int, val total: Int)

private fun mdLines(text: String, totalLines: Int?): MdLines {
    val trimmed = if (text.endsWith("\n")) text.dropLast(1) else text
    val all = if (trimmed.isEmpty()) listOf("") else trimmed.split('\n')
    val kept = all.take(MAX_MARKDOWN_LINES)
    val total = totalLines ?: all.size
    val shown = minOf(MAX_MARKDOWN_LINES, all.size)
    return MdLines(kept, total > shown, shown, total)
}

private const val KIND_CODE = 0
private const val KIND_HEADING = 1
private const val KIND_RULE = 2
private const val KIND_LIST = 3
private const val KIND_QUOTE = 4
private const val KIND_PARAGRAPH = 5

private fun parseMarkdown(lines: List<String>): List<MdRow> {
    val rows = ArrayList<MdRow>()
    var fenced = false
    for (raw in lines) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("```")) {
            fenced = !fenced
            continue
        }
        val indent = raw.length - trimmed.length
        if (fenced || trimmed.startsWith("|")) {
            rows.add(MdRow(KIND_CODE, raw))
            continue
        }
        val hashes = trimmed.takeWhile { it == '#' }.length
        if (hashes in 1..6 && trimmed.getOrNull(hashes) == ' ') {
            rows.add(MdRow(KIND_HEADING, trimmed.substring(hashes + 1), level = hashes))
        } else if (trimmed == "---" || trimmed == "***") {
            rows.add(MdRow(KIND_RULE, ""))
        } else if (trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("+ ")) {
            rows.add(MdRow(KIND_LIST, trimmed.substring(2), indent = indent * 6))
        } else if (trimmed.startsWith(">")) {
            rows.add(MdRow(KIND_QUOTE, trimmed.substring(1), indent = 12))
        } else {
            rows.add(MdRow(KIND_PARAGRAPH, trimmed))
        }
    }
    return rows
}

private class MdLook(
    val ink: Color,
    val sub: Color,
    val link: Color,
    val codeBg: Color,
    val mono: FontFamily,
)

private fun appendInline(builder: AnnotatedString.Builder, s: String, look: MdLook, bold: Boolean, italic: Boolean) {
    val base = SpanStyle(
        color = look.ink,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
    )
    var i = 0
    while (i < s.length) {
        if (s.startsWith("![", i)) {
            val close = s.indexOf("](", i + 2)
            val end = if (close >= 0) s.indexOf(')', close + 2) else -1
            if (close >= 0 && end >= 0) {
                val alt = s.substring(i + 2, close)
                val url = s.substring(close + 2, end)
                val shown = alt.ifEmpty { url }
                if (shown.isNotEmpty()) {
                    builder.withStyle(SpanStyle(color = look.sub, fontStyle = FontStyle.Italic)) { append(shown) }
                }
                i = end + 1
                continue
            }
        }
        if (s[i] == '[') {
            val close = s.indexOf("](", i + 1)
            val end = if (close >= 0) s.indexOf(')', close + 2) else -1
            if (close >= 0 && end >= 0) {
                val words = s.substring(i + 1, close)
                val url = s.substring(close + 2, end).trim()
                val web = url.startsWith("http://", true) || url.startsWith("https://", true)
                if (web) {
                    builder.pushStringAnnotation(LINK_TAG, url)
                    builder.withStyle(SpanStyle(color = look.link, textDecoration = TextDecoration.Underline)) {
                        appendInline(builder, words, look, bold, italic)
                    }
                    builder.pop()
                } else {
                    appendInline(builder, words, look, bold, italic)
                }
                i = end + 1
                continue
            }
        }
        if (s.startsWith("**", i) || s.startsWith("__", i)) {
            val mark = s.substring(i, i + 2)
            val close = s.indexOf(mark, i + 2)
            if (close > i + 2) {
                appendInline(builder, s.substring(i + 2, close), look, true, italic)
                i = close + 2
                continue
            }
        }
        val ch = s[i]
        if (ch == '*' || (ch == '_' && (i == 0 || !s[i - 1].isLetterOrDigit())) || ch == '_') {
            val close = s.indexOf(ch, i + 1)
            if (close > i + 1 && (ch != '_' || close + 1 >= s.length || !s[close + 1].isLetterOrDigit())) {
                appendInline(builder, s.substring(i + 1, close), look, bold, true)
                i = close + 1
                continue
            }
        }
        if (ch == '`') {
            val close = s.indexOf('`', i + 1)
            if (close > i) {
                builder.withStyle(SpanStyle(fontFamily = look.mono, background = look.codeBg, color = look.ink)) {
                    append(s.substring(i + 1, close))
                }
                i = close + 1
                continue
            }
        }
        builder.withStyle(base) { append(ch) }
        i++
    }
}

private fun inline(text: String, look: MdLook): AnnotatedString =
    if (text.length > 4000) AnnotatedString(text) else buildAnnotatedString { appendInline(this, text, look, false, false) }

/** Lays out the blocks of a note and styles their inline marks off the main thread. */
private fun buildMarkdown(lines: MdLines, look: MdLook): MdDoc {
    val rows = parseMarkdown(lines.lines)
    val blocks = rows.map { row ->
        when (row.kind) {
            KIND_CODE -> MdBlock(row.kind, AnnotatedString(row.text.ifEmpty { " " }))
            KIND_RULE -> MdBlock(row.kind, AnnotatedString(""))
            KIND_HEADING -> MdBlock(row.kind, inline(row.text, look), level = row.level)
            KIND_LIST -> MdBlock(
                row.kind,
                buildAnnotatedString {
                    withStyle(SpanStyle(color = look.ink)) { append("•  ") }
                    append(inline(row.text, look))
                },
                indent = row.indent,
            )
            else -> MdBlock(row.kind, inline(row.text, look), indent = row.indent)
        }
    }
    return MdDoc(blocks, lines.more, lines.shown, lines.total)
}

@Composable
private fun InlineText(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    onLink: (String) -> Unit,
    style: androidx.compose.ui.text.TextStyle = Ak.type.body,
    color: Color = Ak.colors.ink,
) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    Text(
        text = text,
        modifier = modifier
            .pointerInput(text, onLink) {
                detectTapGestures { position ->
                    val result = layout ?: return@detectTapGestures
                    val offset = result.getOffsetForPosition(position)
                    val link = text.getStringAnnotations(LINK_TAG, offset, offset).firstOrNull()
                    if (link != null) onLink(link.item)
                }
            },
        style = style,
        color = color,
        onTextLayout = { layout = it },
    )
}

/** The row under a note that continues past the lines shown, as a code file shows it. */
@Composable
private fun ShowingLinesRow(shown: Int, total: Int) {
    val c = Ak.colors
    val numberFormat = remember { NumberFormat.getIntegerInstance() }
    Column(Modifier.fillMaxWidth().background(c.surface)) {
        HorizontalDivider(color = c.line)
        Text(
            text = stringResource(R.string.text_showing_lines, numberFormat.format(shown), numberFormat.format(total)),
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            style = Ak.type.sub,
            color = c.sub,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * A note rendered by our own Markdown code as Compose text: headings, lists, quotes, code, rules and inline marks.
 * The first 500 lines are shown, then the row that says so. [totalLines] is the whole file's count when [text] is
 * only its start.
 */
@Composable
fun MarkdownView(
    text: String,
    scroll: ScrollState,
    onLink: (String) -> Unit,
    modifier: Modifier = Modifier,
    totalLines: Int? = null,
) {
    val c = Ak.colors
    val mono = Ak.type.mono.fontFamily ?: FontFamily.Monospace
    val look = remember(c, c.ink, c.sub, c.tile, mono) {
        MdLook(ink = c.ink, sub = c.sub, link = c.ink, codeBg = c.tile, mono = mono)
    }
    val doc by produceState(initialValue = MdDoc(emptyList(), false, 0, 0), text, look, totalLines) {
        value = withContext(Dispatchers.Default) { buildMarkdown(mdLines(text, totalLines), look) }
    }
    val rows = doc.blocks
    Column(modifier.fillMaxWidth().verticalScroll(scroll)) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp)) {
            SelectionContainer {
                Column {
                    rows.forEach { row ->
                        when (row.kind) {
                            KIND_CODE -> Text(
                                text = row.text,
                                modifier = Modifier.padding(vertical = 3.dp),
                                style = Ak.type.mono.copy(fontFeatureSettings = "liga 0"),
                                color = c.ink,
                            )
                            KIND_HEADING -> {
                                val style = when {
                                    row.level == 1 -> Ak.type.large.copy(fontWeight = FontWeight.Bold)
                                    row.level == 2 -> Ak.type.title.copy(fontWeight = FontWeight.Bold)
                                    else -> Ak.type.head.copy(fontWeight = FontWeight.SemiBold)
                                }
                                InlineText(
                                    text = row.text,
                                    modifier = Modifier.padding(top = if (row.level == 1) 0.dp else 10.dp, bottom = 2.dp).semantics { heading() },
                                    onLink = onLink,
                                    style = style,
                                )
                            }
                            KIND_RULE -> HorizontalDivider(Modifier.padding(vertical = 6.dp), color = c.line)
                            KIND_LIST -> InlineText(row.text, Modifier.padding(start = row.indent.dp), onLink = onLink)
                            KIND_QUOTE -> InlineText(
                                text = row.text,
                                modifier = Modifier.padding(start = row.indent.dp),
                                onLink = onLink,
                                color = c.sub,
                            )
                            else -> InlineText(row.text, onLink = onLink)
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                }
            }
        }
        if (doc.more) ShowingLinesRow(doc.shown, doc.total)
    }
}

/** The full address as shown in the link question, and the span of its host: punycode when the host has letters outside a to z. */
internal fun linkAddress(url: String): Pair<String, IntRange?> {
    val scheme = url.indexOf("://")
    if (scheme < 0) return url to null
    val authStart = scheme + 3
    var authEnd = url.length
    for (i in authStart until url.length) {
        val ch = url[i]
        if (ch == '/' || ch == '?' || ch == '#' || ch == '\\') {
            authEnd = i
            break
        }
    }
    val at = url.lastIndexOf('@', authEnd - 1)
    val hostStart = if (at >= authStart) at + 1 else authStart
    var hostEnd = authEnd
    for (i in hostStart until authEnd) {
        if (url[i] == ':') {
            hostEnd = i
            break
        }
    }
    if (hostStart >= hostEnd) return url to null
    val host = url.substring(hostStart, hostEnd)
    val ascii = try {
        if (host.any { it.code > 127 }) IDN.toASCII(host, IDN.ALLOW_UNASSIGNED) else host
    } catch (_: Exception) {
        host
    }
    val shown = url.substring(0, hostStart) + ascii + url.substring(hostEnd)
    return shown to (hostStart until hostStart + ascii.length)
}

/** Asks first and shows the full address, the host in ink and semibold and the rest quieter, then opens it in the browser. */
@Composable
fun LinkDialog(url: String, onDismiss: () -> Unit, onCopied: () -> Unit) {
    val context = LocalContext.current
    val c = Ak.colors
    val (shown, host) = remember(url) { linkAddress(url) }
    val address = remember(shown, host, c) {
        buildAnnotatedString {
            if (host == null) {
                withStyle(SpanStyle(color = c.sub)) { append(shown) }
            } else {
                withStyle(SpanStyle(color = c.sub)) { append(shown.substring(0, host.first)) }
                withStyle(SpanStyle(color = c.ink, fontWeight = FontWeight.SemiBold)) { append(shown.substring(host)) }
                withStyle(SpanStyle(color = c.sub)) { append(shown.substring(host.last + 1)) }
            }
        }
    }
    fun copy() {
        val manager = context.getSystemService(ClipboardManager::class.java)
        manager?.setPrimaryClip(ClipData.newPlainText(null, url))
        onDismiss()
        onCopied()
    }
    fun open() {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
        try {
            context.startActivity(intent)
            onDismiss()
        } catch (_: Exception) {
            // No app took it: the dialog stays, so the address can still be copied.
        }
    }
    ADialog(
        title = stringResource(R.string.text_open_link),
        onDismiss = onDismiss,
        text = stringResource(R.string.text_open_link_text),
        actions = listOf(
            ADialogAction(stringResource(R.string.text_cancel)) { onDismiss() },
            ADialogAction(stringResource(R.string.text_copy_link)) { copy() },
            ADialogAction(stringResource(R.string.text_open)) { open() },
        ),
    ) {
        SelectionContainer {
            Box(Modifier.fillMaxWidth().padding(top = 16.dp)) {
                Text(address, style = Ak.type.body, softWrap = true, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

/**
 * Source mode of a note: the Markdown marks in the quiet colour, code in mono, and links with their full address
 * shown. The first 500 lines are shown, then the row that says so.
 */
@Composable
fun MarkdownSourceView(
    text: String,
    scroll: ScrollState,
    modifier: Modifier = Modifier,
    totalLines: Int? = null,
) {
    val c = Ak.colors
    val doc by produceState(initialValue = MdDoc(emptyList(), false, 0, 0), text, c, totalLines) {
        value = withContext(Dispatchers.Default) {
            val md = mdLines(text, totalLines)
            val lines = md.lines.map { sourceLine(it, c.ink, c.sub, c.tile) }
            buildMarkdownDoc(lines, md)
        }
    }
    val lines = doc.blocks
    Column(modifier.fillMaxWidth().verticalScroll(scroll)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            SelectionContainer {
                Column {
                    lines.forEach { block ->
                        Text(
                            text = block.text,
                            modifier = Modifier.padding(vertical = 2.dp),
                            style = Ak.type.mono.copy(lineHeight = 24.sp, fontFeatureSettings = "liga 0, calt 0"),
                            color = c.ink,
                        )
                    }
                }
            }
        }
        if (doc.more) ShowingLinesRow(doc.shown, doc.total)
    }
}

private fun buildMarkdownDoc(lines: List<AnnotatedString>, md: MdLines): MdDoc = MdDoc(
    blocks = lines.map { MdBlock(KIND_PARAGRAPH, it) },
    more = md.more,
    shown = md.shown,
    total = md.total,
)

private fun sourceLine(raw: String, ink: Color, sub: Color, codeBg: Color): AnnotatedString {
    val mono = FontFamily.Monospace
    val trimmed = raw.trimStart()
    val lead = raw.length - trimmed.length
    val headingMarks = trimmed.takeWhile { it == '#' }.length
    val marker = when {
        headingMarks in 1..6 && trimmed.getOrNull(headingMarks) == ' ' -> headingMarks + 1
        trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("+ ") -> 2
        trimmed.startsWith("> ") -> 1
        else -> 0
    }
    return buildAnnotatedString {
        if (lead > 0) append(raw.substring(0, lead))
        if (marker > 0) {
            withStyle(SpanStyle(color = sub)) { append(trimmed.substring(0, marker)) }
        }
        val rest = trimmed.substring(marker)
        var i = 0
        while (i < rest.length) {
            val ch = rest[i]
            if (ch == '`') {
                val close = rest.indexOf('`', i + 1)
                if (close > i) {
                    withStyle(SpanStyle(color = sub)) { append("`") }
                    withStyle(SpanStyle(color = ink, fontFamily = mono, background = codeBg)) { append(rest.substring(i + 1, close)) }
                    withStyle(SpanStyle(color = sub)) { append("`") }
                    i = close + 1
                    continue
                }
            }
            if (ch == '[') {
                val close = rest.indexOf("](", i + 1)
                val end = if (close >= 0) rest.indexOf(')', close + 2) else -1
                if (close >= 0 && end >= 0) {
                    withStyle(SpanStyle(color = sub)) { append("[") }
                    withStyle(SpanStyle(color = ink)) { append(rest.substring(i + 1, close)) }
                    withStyle(SpanStyle(color = sub)) { append("](" + rest.substring(close + 2, end) + ")") }
                    i = end + 1
                    continue
                }
            }
            if (ch == '*' || ch == '_' || ch == '#' || ch == '>') {
                withStyle(SpanStyle(color = sub)) { append(ch) }
                i++
                continue
            }
            withStyle(SpanStyle(color = ink)) { append(ch) }
            i++
        }
    }
}
