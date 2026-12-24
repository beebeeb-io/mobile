package io.beebeeb.drive.areas.pdf

import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.lang.reflect.Method

/**
 * The newer things the phone's own PDF reader can do, reached through reflection so the app still builds and runs on
 * older phones; where a phone lacks them the caller gets null or an empty list and says so.
 */
internal object PlatformPdf {
    /** Opens a locked PDF with [password], or returns null when this phone cannot. */
    fun openLocked(descriptor: ParcelFileDescriptor, password: String): PdfRenderer? = try {
        val type = Class.forName("android.graphics.pdf.PdfRenderer\$Builder")
        val builder = type.getDeclaredConstructor().newInstance()
        invoke(type, builder, "setInput", ParcelFileDescriptor::class.java, descriptor)
        invoke(type, builder, "setPassword", String::class.java, password)
        val built = type.getMethod("build").invoke(builder)
        built as? PdfRenderer
    } catch (_: Throwable) {
        null
    }

    /** The words of a page as one string, or null. */
    fun text(page: PdfRenderer.Page): String? = try {
        val method = page.javaClass.getMethod("getTextContents")
        val value = method.invoke(page)
        flatten(value)
    } catch (_: Throwable) {
        null
    }

    /** The web links on a page, with the place each one covers when the phone gives one. */
    fun links(page: PdfRenderer.Page): List<PdfLink> = try {
        val method = page.javaClass.getMethod("getLinkContents")
        val value = method.invoke(page) ?: return emptyList()
        val items = when (value) {
            is Iterable<*> -> value.toList()
            is Array<*> -> value.toList()
            else -> emptyList()
        }
        val out = ArrayList<PdfLink>()
        for (item in items) {
            if (item == null) continue
            val url = invokeGetter(item, "getUri")?.toString()
                ?: invokeGetter(item, "getUrl")?.toString()
                ?: continue
            if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) continue
            val bounds = invokeGetter(item, "getBoundsInPage") ?: invokeGetter(item, "getBounds")
            val rects = unwrapRects(bounds)
            for (r in rects) {
                val l = number(r, "left") ?: continue
                val t = number(r, "top") ?: continue
                val rr = number(r, "right") ?: continue
                val b = number(r, "bottom") ?: continue
                out.add(PdfLink(url, l.toFloat(), t.toFloat(), rr.toFloat(), b.toFloat()))
            }
        }
        out
    } catch (_: Throwable) {
        emptyList()
    }

    private fun invoke(type: Class<*>, target: Any, name: String, arity: Class<*>, arg: Any) {
        val method: Method = type.getMethod(name, arity)
        method.invoke(target, arg)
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

    private fun unwrapRects(value: Any?): List<Any> = when (value) {
        null -> emptyList()
        is Iterable<*> -> value.filterNotNull()
        is Array<*> -> value.filterNotNull()
        else -> listOf(value)
    }

    private fun number(target: Any, name: String): Double? {
        val v = invokeGetter(target, name) ?: invokeGetter(target, "get" + name.replaceFirstChar { it.uppercase() }) ?: return null
        return when (v) {
            is Number -> v.toDouble()
            else -> null
        }
    }
}
