package io.beebeeb.drive.areas.pdf

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.pdf.LoadParams
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.PdfRendererPreV
import android.graphics.pdf.RenderParams
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.ext.SdkExtensions
import java.io.Closeable

/**
 * What this phone's own PDF reader can do. Android 15 and newer, and Android 11 to 14 with PDF extension 13, give
 * passwords, text, links and Find. Older phones draw pages only.
 */
internal object PdfCapability {
    val rich: Boolean = Build.VERSION.SDK_INT >= 35 ||
        (Build.VERSION.SDK_INT >= 30 &&
            runCatching { SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) }.getOrDefault(0) >= 13)
}

/** One open PDF, drawn by whichever reader this phone has. */
internal interface PdfReader : Closeable {
    val pageCount: Int
    fun openPage(index: Int): PdfPageReader
    override fun close()
}

/** One page of an open PDF. */
internal interface PdfPageReader : Closeable {
    val width: Int
    val height: Int
    fun render(bitmap: Bitmap, matrix: Matrix)
    fun text(): String?
    fun links(): List<PdfLink>
    fun find(query: String): List<List<RectF>>
    override fun close()
}

/**
 * Opens PDFs with the phone's own reader: [PdfRenderer] on Android 15 and newer, [PdfRendererPreV] on Android 11 to
 * 14 with PDF extension 13, and plain [PdfRenderer] for pages only on older phones. No PDF library is bundled.
 */
internal object PlatformPdf {
    /**
     * Opens [descriptor] with [password] when one is given. Throws when the password is wrong, or
     * [UnsupportedOperationException] when this phone cannot open locked PDFs.
     */
    fun open(descriptor: ParcelFileDescriptor, password: String?): PdfReader {
        if (Build.VERSION.SDK_INT >= 35) {
            val renderer = if (password == null) {
                PdfRenderer(descriptor)
            } else {
                PdfRenderer(descriptor, LoadParams.Builder().setPassword(password).build())
            }
            return ModernReader(renderer)
        }
        if (PdfCapability.rich) return PreVOpen.open(descriptor, password)
        if (password != null) throw UnsupportedOperationException("locked PDF")
        return ModernReader(PdfRenderer(descriptor))
    }

    /** The words of a page as one string, or null when the reader has none. Works for both page classes. */
    internal fun words(page: Any): String? = flatten(call(page, "getTextContents"))

    /** The web links on a page, with the place each one covers when the phone gives one. */
    internal fun webLinks(page: Any): List<PdfLink> {
        val out = ArrayList<PdfLink>()
        val list = call(page, "getLinkContents") as? Iterable<*> ?: return out
        for (entry in list) {
            val item = entry ?: continue
            val url = (call(item, "getUri") ?: call(item, "getUrl"))?.toString().orEmpty()
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) continue
            val bounds = (call(item, "getBounds") as? Iterable<*>) ?: continue
            for (b in bounds) {
                val r = b as? RectF ?: continue
                out.add(PdfLink(url, r.left, r.top, r.right, r.bottom))
            }
        }
        return out
    }

    /** Every match of [query] on a page, with the places it covers in points from the top left. */
    internal fun matches(page: Any, query: String): List<List<RectF>> {
        val found = call(page, "searchText", query) as? Iterable<*> ?: return emptyList()
        val out = ArrayList<List<RectF>>()
        for (entry in found) {
            val item = entry ?: continue
            val bounds = (call(item, "getBounds") as? Iterable<*>)?.mapNotNull { it as? RectF } ?: continue
            out.add(bounds)
        }
        return out
    }

    private fun call(target: Any, name: String, vararg args: Any?): Any? = try {
        val types = args.map { if (it == null) Any::class.java else it.javaClass }.toTypedArray()
        target.javaClass.getMethod(name, *types).invoke(target, *args)
    } catch (_: Throwable) {
        null
    }

    private fun invokeGetter(target: Any, name: String): Any? = try {
        target.javaClass.getMethod(name).invoke(target)
    } catch (_: Throwable) {
        null
    }

    private fun flatten(value: Any?): String? {
        if (value == null) return null
        if (value is CharSequence) return value.toString()
        if (value is Iterable<*>) {
            val parts = value.mapNotNull { flatten(it) }.filter { it.isNotBlank() }
            return if (parts.isEmpty()) null else parts.joinToString("\n")
        }
        if (value is Array<*>) {
            val parts = value.mapNotNull { flatten(it) }.filter { it.isNotBlank() }
            return if (parts.isEmpty()) null else parts.joinToString("\n")
        }
        val inner = invokeGetter(value, "getText") ?: invokeGetter(value, "getValue") ?: invokeGetter(value, "getContents")
        return if (inner != null && inner !== value) flatten(inner) else null
    }
}

private class ModernReader(private val renderer: PdfRenderer) : PdfReader {
    override val pageCount: Int get() = renderer.pageCount
    override fun openPage(index: Int): PdfPageReader = ModernPage(renderer.openPage(index))
    override fun close() {
        renderer.close()
    }
}

private class ModernPage(private val page: PdfRenderer.Page) : PdfPageReader {
    override val width: Int get() = page.width
    override val height: Int get() = page.height
    override fun render(bitmap: Bitmap, matrix: Matrix) {
        page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
    }
    override fun text(): String? = PlatformPdf.words(page)
    override fun links(): List<PdfLink> = PlatformPdf.webLinks(page)
    override fun find(query: String): List<List<RectF>> = PlatformPdf.matches(page, query)
    override fun close() {
        page.close()
    }
}

/** Reached only on Android 11 to 14 where the PDF module extension is 13 or newer. */
private object PreVOpen {
    fun open(descriptor: ParcelFileDescriptor, password: String?): PdfReader {
        val renderer = if (password == null) {
            PdfRendererPreV(descriptor)
        } else {
            PdfRendererPreV(descriptor, LoadParams.Builder().setPassword(password).build())
        }
        return PreVReader(renderer)
    }
}

private class PreVReader(private val renderer: PdfRendererPreV) : PdfReader {
    override val pageCount: Int get() = renderer.pageCount
    override fun openPage(index: Int): PdfPageReader = PreVPage(renderer.openPage(index))
    override fun close() {
        renderer.close()
    }
}

private class PreVPage(private val page: PdfRendererPreV.Page) : PdfPageReader {
    override val width: Int get() = page.width
    override val height: Int get() = page.height
    override fun render(bitmap: Bitmap, matrix: Matrix) {
        page.render(bitmap, null, matrix, RenderParams.Builder(RenderParams.RENDER_MODE_FOR_DISPLAY).build())
    }
    override fun text(): String? = PlatformPdf.words(page)
    override fun links(): List<PdfLink> = PlatformPdf.webLinks(page)
    override fun find(query: String): List<List<RectF>> = PlatformPdf.matches(page, query)
    override fun close() {
        page.close()
    }
}
