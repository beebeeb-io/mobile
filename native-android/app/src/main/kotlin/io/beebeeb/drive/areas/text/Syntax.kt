package io.beebeeb.drive.areas.text

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.withStyle

/** The colours syntax colouring uses: the readable vault colours of the kit (keywords 8, names 2, strings 6, numbers 1) and quiet for comments. */
data class SyntaxColors(
    val keyword: Color,
    val named: Color,
    val string: Color,
    val number: Color,
    val comment: Color,
)

/**
 * Colours one line at a time: comments, strings, numbers, keywords and the names being defined. Not a parser.
 * Keeps the block and the last word between lines, as the Swift `Syntax` does.
 */
class Syntax(ext: String, private val colors: SyntaxColors?) {
    private val language = languages[ext]
    private val keywords = language?.keywords?.split(' ')?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
    private var inBlock = false
    private var last = ""

    fun colour(line: String): AnnotatedString {
        val lang = language
        val palette = colors
        if (lang == null || palette == null || line.isEmpty()) return AnnotatedString(line.ifEmpty { " " })
        return buildAnnotatedString {
            val plain = StringBuilder()
            fun flush() {
                if (plain.isNotEmpty()) {
                    append(plain.toString())
                    plain.setLength(0)
                }
            }
            fun add(text: String, color: Color, italic: Boolean = false) {
                flush()
                if (italic) {
                    withStyle(SpanStyle(color = color, fontStyle = FontStyle.Italic)) { append(text) }
                } else {
                    withStyle(SpanStyle(color = color)) { append(text) }
                }
            }
            var i = 0
            while (i < line.length) {
                val block = lang.block
                if (inBlock && block != null) {
                    val close = line.indexOf(block.second, i)
                    val end = if (close >= 0) {
                        inBlock = false
                        close + block.second.length
                    } else {
                        line.length
                    }
                    add(line.substring(i, end), palette.comment, italic = true)
                    i = end
                    continue
                }
                if (block != null && line.startsWith(block.first, i)) {
                    inBlock = true
                    add(line.substring(i, i + block.first.length), palette.comment, italic = true)
                    i += block.first.length
                    continue
                }
                val prefix = lang.comment.firstOrNull { line.startsWith(it, i) }
                if (prefix != null) {
                    add(line.substring(i), palette.comment, italic = true)
                    break
                }
                val first = line[i]
                if (lang.quotes.indexOf(first) >= 0) {
                    var end = i + 1
                    var escaped = false
                    while (end < line.length) {
                        val ch = line[end]
                        end++
                        if (ch == first && !escaped) break
                        escaped = ch == '\\' && !escaped
                    }
                    add(line.substring(i, end), palette.string)
                    i = end
                    continue
                }
                if (first.isLetter() || first == '_' || first.isDigit()) {
                    var end = i + 1
                    while (end < line.length) {
                        val ch = line[end]
                        val ok = ch.isLetter() || ch.isDigit() || ch == '_' || (first.isDigit() && ch == '.')
                        if (!ok) break
                        end++
                    }
                    val word = line.substring(i, end)
                    when {
                        first.isDigit() -> add(word, palette.number)
                        word in keywords -> add(word, palette.keyword)
                        last in nameIntroducers -> add(word, palette.named)
                        else -> plain.append(word)
                    }
                    last = word
                    i = end
                    continue
                }
                plain.append(first)
                i++
            }
            flush()
        }
    }

    companion object {
        /** What the head calls the file: the language, else plain text. */
        fun name(ext: String): String = languages[ext]?.name ?: if (ext == "log") "Log" else "Text"

        private val nameIntroducers = setOf("def", "func", "fun", "fn", "function", "class", "struct", "enum", "interface", "protocol", "trait", "type")

        private class Language(
            val name: String,
            val comment: List<String> = emptyList(),
            val block: Pair<String, String>? = null,
            val quotes: String = "\"'",
            val keywords: String = "",
        )

        private val c = "/*" to "*/"
        private val js = "async await break case catch class const continue default delete do else export extends false finally for from function if import in instanceof let new null of return static super switch this throw true try typeof undefined var void while yield"

        private val languages: Map<String, Language> = mapOf(
            "py" to Language(name = "Python", comment = listOf("#"), keywords = "and as assert async await break class continue def del elif else except False finally for from global if import in is lambda None nonlocal not or pass raise return True try while with yield"),
            "go" to Language(name = "Go", comment = listOf("//"), block = c, quotes = "\"'`", keywords = "break case chan const continue default defer else fallthrough for func go goto if import interface map package range return select struct switch type var nil true false"),
            "rs" to Language(name = "Rust", comment = listOf("//"), block = c, quotes = "\"", keywords = "as async await break const continue crate else enum extern false fn for if impl in let loop match mod move mut pub ref return self Self static struct super trait true type unsafe use where while"),
            "ts" to Language(name = "TypeScript", comment = listOf("//"), block = c, quotes = "\"'`", keywords = js + " interface type enum implements private public protected readonly"),
            "tsx" to Language(name = "TypeScript", comment = listOf("//"), block = c, quotes = "\"'`", keywords = js + " interface type enum implements private public protected readonly"),
            "js" to Language(name = "JavaScript", comment = listOf("//"), block = c, quotes = "\"'`", keywords = js),
            "java" to Language(name = "Java", comment = listOf("//"), block = c, keywords = "abstract boolean break case catch class continue default do else enum extends false final finally for if implements import instanceof int interface new null package private protected public return static super switch this throw throws true try void while"),
            "kt" to Language(name = "Kotlin", comment = listOf("//"), block = c, keywords = "as break class continue data do else false for fun if in interface is null object override package private return sealed super this throw true try typealias val var when while import"),
            "swift" to Language(name = "Swift", comment = listOf("//"), block = c, quotes = "\"", keywords = "actor as async await break case catch class continue default defer do else enum extension false for func guard if import in init let nil private protocol public return self static struct switch throw throws true try var where while"),
            "c" to Language(name = "C", comment = listOf("//"), block = c, keywords = "break case char const continue default do double else enum extern float for goto if int long return short signed sizeof static struct switch typedef union unsigned void volatile while"),
            "cpp" to Language(name = "C++", comment = listOf("//"), block = c, keywords = "auto bool break case catch char class const continue default delete do double else enum false float for if int long namespace new nullptr private protected public return static struct switch template this throw true try typename using virtual void while"),
            "h" to Language(name = "C header", comment = listOf("//"), block = c, keywords = "class const enum extern int char void struct typedef static unsigned return"),
            "cs" to Language(name = "C#", comment = listOf("//"), block = c, keywords = "abstract as async await base bool break case catch class const continue default do else enum false finally for foreach if in int interface namespace new null override private protected public readonly return static string struct switch this throw true try using var void while"),
            "rb" to Language(name = "Ruby", comment = listOf("#"), keywords = "alias and begin break case class def do else elsif end ensure false for if in module next nil not or redo rescue retry return self super then true undef unless until when while yield require"),
            "php" to Language(name = "PHP", comment = listOf("//", "#"), block = c, keywords = "abstract array as break case catch class const continue default do echo else elseif extends false final for foreach function if implements interface namespace new null private protected public return static switch throw true try use while"),
            "sh" to Language(name = "Shell", comment = listOf("#"), keywords = "case do done elif else esac fi for function if in local return then until while export"),
            "sql" to Language(name = "SQL", comment = listOf("--"), block = c, keywords = "select from where insert into values update set delete create table drop alter join left right inner outer on group by order having limit and or not null primary key as distinct SELECT FROM WHERE INSERT INTO VALUES UPDATE SET DELETE CREATE TABLE DROP ALTER JOIN LEFT RIGHT INNER OUTER ON GROUP BY ORDER HAVING LIMIT AND OR NOT NULL PRIMARY KEY AS DISTINCT"),
            "css" to Language(name = "CSS", block = c, keywords = "important media import"),
            "toml" to Language(name = "TOML", comment = listOf("#"), keywords = "true false"),
            "ini" to Language(name = "INI", comment = listOf(";", "#")),
            "dockerfile" to Language(name = "Dockerfile", comment = listOf("#"), keywords = "FROM RUN CMD LABEL EXPOSE ENV ADD COPY ENTRYPOINT VOLUME USER WORKDIR ARG AS"),
            "json" to Language(name = "JSON", quotes = "\"", keywords = "true false null"),
            "yaml" to Language(name = "YAML", comment = listOf("#"), keywords = "true false null"),
            "yml" to Language(name = "YAML", comment = listOf("#"), keywords = "true false null"),
            "xml" to Language(name = "XML", block = ("<!--", "-->"), quotes = "\""),
            "html" to Language(name = "HTML", block = ("<!--", "-->"), quotes = "\""),
        )
    }
}
