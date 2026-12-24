package io.beebeeb.drive.areas.pdf

import android.graphics.RectF
import android.graphics.pdf.LoadParams
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor

/**
 * The newer things the phone's own PDF reader can do, reached through reflection so the app still builds and runs on
 * older phones; where a phone lacks them the caller gets null or an empty list and says so.
 */
internal object PlatformPdf {
    /** Opens a locked PDF with [password], or returns null when this phone cannot. */
    fun openLocked(descriptor: ParcelFileDescriptor, password: String): PdfRenderer? {
        if (Build.VERSION.SDK_INT < 35) return null
        return try {
            PdfRenderer(descriptor, LoadParams.Builder().setPassword(password).build())
        } catch (_: Throwable) {
            null
        }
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
    fun links(page: PdfRenderer.Page): List<PdfLink> {
        if (Build.VERSION.SDK_INT < 35) return emptyList()
        return try {
            page.linkContents.flatMap { l ->
                val url = l.uri.toString()
                if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
                    emptyList()
                } else {
                    l.bounds.map { r -> PdfLink(url, r.left, r.top, r.right, r.bottom) }
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Every match of [query] on a page, with the places it covers in points from the top left; empty where this phone cannot search. */
    fun find(page: PdfRenderer.Page, query: String): List<List<RectF>> {
        if (Build.VERSION.SDK_INT < 35) return emptyList()
        return try {
            page.searchText(query).map { it.bounds }
        } catch (_: Throwable) {
            emptyList()
        }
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
