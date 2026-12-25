package io.beebeeb.drive.areas.text

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

/**
 * DA-1523: in the editor the Markdown marks stand in a quieter colour: the marks at the start of a line
 * (#, -, *, +, >, 1.), the backticks around inline code and the brackets of a link. The text between stays ink.
 * Only the last text is kept, since Compose asks for it on every measure.
 */
internal class MarkdownMarks(private val quiet: Color) : VisualTransformation {
    private var last: String? = null
    private var lastOut: AnnotatedString? = null

    override fun filter(text: AnnotatedString): TransformedText {
        val raw = text.text
        val out = lastOut?.takeIf { raw == last } ?: marked(raw).also {
            last = raw
            lastOut = it
        }
        return TransformedText(out, OffsetMapping.Identity)
    }

    private fun marked(source: String): AnnotatedString = buildAnnotatedString {
        append(source)
        fun mark(start: Int, end: Int) {
            if (end > start) addStyle(SpanStyle(color = quiet), start, end)
        }
        // A heading, a list item or a quote: the mark that opens the line.
        Regex("(?m)^[ \\t]*((#{1,6}|[-*+]|>|\\d+\\.)(?=[ \\t]|$|\\n))").findAll(source).forEach { match ->
            val range = match.groups[1]!!.range
            mark(range.first, range.last + 1)
        }
        // Inline code: the two backticks around it, on one line.
        Regex("`[^`\\n]+`").findAll(source).forEach { match ->
            mark(match.range.first, match.range.first + 1)
            mark(match.range.last, match.range.last + 1)
        }
        // A link: the opening bracket and the closing ](...).
        Regex("\\[[^\\]\\n]+\\]\\([^)\\n]*\\)").findAll(source).forEach { match ->
            val start = match.range.first
            mark(start, start + 1)
            val close = source.indexOf(']', start)
            if (close >= 0) mark(close, match.range.last + 1)
        }
    }
}
