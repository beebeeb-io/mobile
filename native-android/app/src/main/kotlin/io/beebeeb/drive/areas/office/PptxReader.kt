package io.beebeeb.drive.areas.office

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/** One slide as text: its title, the rest of its text, and its place in the deck. */
internal data class PptxSlide(val number: Int, val title: String, val lines: List<String>)

internal sealed interface PptxRead {
    data class Ready(val slides: List<PptxSlide>) : PptxRead
    data object Empty : PptxRead
    data object TooLarge : PptxRead
    data object Unreadable : PptxRead
}

internal const val MAX_PPTX_UNPACKED = 60L * 1024 * 1024

/**
 * Reads the text of each slide from a PowerPoint file, as the phone app always has: the slides in numbered order,
 * each paragraph's runs joined, empty paragraphs dropped, the first the title and the rest the body. It reads only
 * `ppt/slides/slide<N>.xml` and parses no XML entities beyond decoding: no parser, no macros, no links.
 */
internal object PptxReader {
    private const val MAX_SLIDES = 200
    private const val MAX_SLIDE_XML = 4 * 1024 * 1024
    private val SLIDE = Regex("^ppt/slides/slide(\\d+)\\.xml$")
    private val PARAGRAPH = Regex("<a:p(?:\\s[^>]*)?>([\\s\\S]*?)</a:p>")
    private val RUN = Regex("<a:t(?:\\s[^>]*)?>([\\s\\S]*?)</a:t>")

    fun read(file: File): PptxRead = try {
        ZipFile(file).use { zip ->
            val numbered = zip.entries().asSequence().mapNotNull { entry ->
                val match = SLIDE.matchEntire(entry.name) ?: return@mapNotNull null
                val number = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                number to entry
            }.sortedBy { it.first }.toList()
            when {
                numbered.isEmpty() -> PptxRead.Empty
                numbered.size > MAX_SLIDES -> PptxRead.TooLarge
                else -> {
                    var unpacked = 0L
                    var tooLarge = false
                    val slides = ArrayList<PptxSlide>(numbered.size)
                    for ((_, entry) in numbered) {
                        unpacked += entry.size.coerceAtLeast(0L)
                        if (unpacked > MAX_PPTX_UNPACKED) {
                            tooLarge = true
                            break
                        }
                        val xml = zip.getInputStream(entry).use { readLimited(it, MAX_SLIDE_XML) }
                        if (xml == null) {
                            tooLarge = true
                            break
                        }
                        slides += slide(slides.size + 1, String(xml, Charsets.UTF_8))
                    }
                    if (tooLarge) PptxRead.TooLarge else PptxRead.Ready(slides)
                }
            }
        }
    } catch (_: Exception) {
        PptxRead.Unreadable
    }

    private fun slide(number: Int, xml: String): PptxSlide {
        val blocks = ArrayList<String>()
        for (paragraph in PARAGRAPH.findAll(xml)) {
            val inner = paragraph.groupValues[1]
            val text = buildString {
                for (run in RUN.findAll(inner)) append(OfficeEntities.decode(run.groupValues[1]))
            }.trim()
            if (text.isNotEmpty()) blocks += text
        }
        val title = blocks.firstOrNull().orEmpty()
        val lines = if (blocks.size > 1) blocks.drop(1) else emptyList()
        return PptxSlide(number, title, lines)
    }

    private fun readLimited(input: InputStream, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (out.size() + read > limit) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}
