package io.beebeeb.drive.areas.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.os.ParcelFileDescriptor
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A page's size in the PDF's own points (72 to the inch). */
data class PdfPageSize(val width: Int, val height: Int)

/** A link in a PDF: its address and the place it covers on its page, in points from the top left. */
data class PdfLink(val url: String, val left: Float, val top: Float, val right: Float, val bottom: Float)

/** One match of a search: the page, and which match on that page it is, counted from 1. */
data class PdfHit(val page: Int, val on: Int)

/** What opening a PDF gave back. */
sealed interface PdfOpen {
    class Ready(val engine: PdfEngine) : PdfOpen
    data object NeedsPassword : PdfOpen
    data object WrongPassword : PdfOpen
    /** Locked, and this phone's reader has no password support; the PDF opens in another app. */
    data object NoPasswordSupport : PdfOpen
    data object Unreadable : PdfOpen
}

/**
 * A PDF open from a file descriptor. Pages are drawn off the main thread at the width asked for; the caller keeps at
 * most five draws in memory.
 *
 * The file is the decrypted copy the preview service gave; it is opened as a descriptor and never as a path another
 * app could open. Passwords, text, links and Find exist where the phone's own reader has them (Android 15 and newer,
 * and Android 11 to 14 with PDF extension 13); elsewhere the PDF is pages only.
 */
class PdfEngine private constructor(
    private val descriptor: ParcelFileDescriptor,
    private val reader: PdfReader,
) {
    private val lock = Mutex()
    @Volatile private var released = false
    @Volatile private var sizeCache: List<PdfPageSize>? = null
    private var textCache: Array<String?>? = null
    private var linkCache: Array<List<PdfLink>?>? = null

    val pageCount: Int
        get() = if (released) 0 else reader.pageCount

    /** Whether this phone's reader gives text, links, Find and passwords. */
    val rich: Boolean
        get() = PdfCapability.rich

    /** Every page's width and height in points, read once. */
    suspend fun sizes(): List<PdfPageSize> = withContext(Dispatchers.IO) {
        sizeCache?.let { return@withContext it }
        lock.withLock {
            sizeCache ?: run {
                if (released) return@withLock emptyList()
                val out = ArrayList<PdfPageSize>(reader.pageCount)
                for (i in 0 until reader.pageCount) {
                    currentCoroutineContext().ensureActive()
                    val page = reader.openPage(i)
                    try {
                        out.add(PdfPageSize(page.width, page.height))
                    } finally {
                        page.close()
                    }
                }
                sizeCache = out
                out
            }
        }
    }

    /** Draws [index] at [widthPx] wide, keeping the page's shape; null when it cannot be drawn. */
    suspend fun render(index: Int, widthPx: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        lock.withLock {
            if (released || index < 0 || index >= reader.pageCount) return@withLock null
            try {
                val page = reader.openPage(index)
                try {
                    val aspect = page.height.toFloat() / page.width.coerceAtLeast(1).toFloat()
                    var w = widthPx.coerceIn(1, MAX_SIDE)
                    var h = (w * aspect).roundToInt().coerceAtLeast(1)
                    if (w.toLong() * h.toLong() > MAX_PIXELS) {
                        val k = sqrt(MAX_PIXELS.toDouble() / (w.toDouble() * h.toDouble()))
                        w = (w * k).toInt().coerceAtLeast(1)
                        h = (h * k).toInt().coerceAtLeast(1)
                    }
                    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    val matrix = Matrix()
                    matrix.setScale(w.toFloat() / page.width.coerceAtLeast(1), h.toFloat() / page.height.coerceAtLeast(1))
                    page.render(bitmap, matrix)
                    bitmap.asImageBitmap()
                } finally {
                    page.close()
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                null
            }
        }
    }

    /** The words of [index], or null when the phone's reader cannot give them or the page has none. */
    suspend fun text(index: Int): String? {
        if (!PdfCapability.rich) return null
        return withContext(Dispatchers.IO) {
            lock.withLock {
                if (released) return@withLock null
                val cache = textCache ?: arrayOfNulls<String>(reader.pageCount).also { textCache = it }
                if (index !in cache.indices) return@withLock null
                cache[index]?.let { return@withLock it }
                try {
                    val page = reader.openPage(index)
                    val body = try {
                        page.text()
                    } finally {
                        page.close()
                    }
                    cache[index] = body
                    body
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    /** The web links on [index], with the place each one covers; empty where the reader has none. */
    suspend fun links(index: Int): List<PdfLink> {
        if (!PdfCapability.rich) return emptyList()
        return withContext(Dispatchers.IO) {
            lock.withLock {
                if (released) return@withLock emptyList()
                val cache = linkCache ?: arrayOfNulls<List<PdfLink>>(reader.pageCount).also { linkCache = it }
                if (index !in cache.indices) return@withLock emptyList()
                cache[index]?.let { return@withLock it }
                val out = try {
                    val page = reader.openPage(index)
                    try {
                        page.links()
                    } finally {
                        page.close()
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Exception) {
                    emptyList()
                }
                cache[index] = out
                out
            }
        }
    }

    /** Whether any page holds words a search could look through. */
    suspend fun hasText(): Boolean {
        if (!PdfCapability.rich) return false
        val count = pageCount
        for (i in 0 until count) {
            currentCoroutineContext().ensureActive()
            if (!text(i).isNullOrBlank()) return true
        }
        return false
    }

    /** Every match of [query] on [index], with the places each one covers in points from the top left. */
    suspend fun find(index: Int, query: String): List<List<RectF>> {
        if (query.isEmpty() || !PdfCapability.rich) return emptyList()
        return withContext(Dispatchers.IO) {
            lock.withLock {
                if (released) return@withLock emptyList()
                try {
                    val page = reader.openPage(index)
                    try {
                        page.find(query)
                    } finally {
                        page.close()
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }
    }

    /** Every place [query] stands in the file, any case, page by page, without overlap. */
    suspend fun search(query: String): List<PdfHit> = withContext(Dispatchers.IO) {
        if (query.isEmpty() || !PdfCapability.rich) return@withContext emptyList()
        val out = ArrayList<PdfHit>()
        val count = pageCount
        for (i in 0 until count) {
            currentCoroutineContext().ensureActive()
            val found = find(i, query).size
            for (on in 1..found) out.add(PdfHit(i, on))
        }
        out
    }

    /** Closes the reader and its descriptor; safe to call twice. */
    suspend fun release() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (released) return@withLock
            released = true
            runCatching { reader.close() }
            runCatching { descriptor.close() }
        }
    }

    companion object {
        private const val MAX_SIDE = 3072
        private const val MAX_PIXELS = 5_000_000L

        /**
         * Opens [file], with the password typed for this opening when there is one. The password is used once to
         * open and is kept nowhere. A locked PDF on a phone without password support gives [PdfOpen.NoPasswordSupport].
         */
        suspend fun open(file: File, password: String?): PdfOpen = withContext(Dispatchers.IO) {
            if (!file.isFile) return@withContext PdfOpen.Unreadable
            val encrypted = looksEncrypted(file)
            if (encrypted && !PdfCapability.rich) return@withContext PdfOpen.NoPasswordSupport
            var descriptor: ParcelFileDescriptor? = null
            try {
                val opened = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                descriptor = opened
                val reader = PlatformPdf.open(opened, password)
                PdfOpen.Ready(PdfEngine(opened, reader))
            } catch (c: CancellationException) {
                runCatching { descriptor?.close() }
                throw c
            } catch (_: UnsupportedOperationException) {
                runCatching { descriptor?.close() }
                PdfOpen.NoPasswordSupport
            } catch (_: Exception) {
                runCatching { descriptor?.close() }
                when {
                    encrypted && password == null -> PdfOpen.NeedsPassword
                    encrypted -> PdfOpen.WrongPassword
                    else -> PdfOpen.Unreadable
                }
            }
        }

        /** A PDF that is locked says so in its encryption dictionary. */
        private fun looksEncrypted(file: File): Boolean {
            val needle = "/Encrypt".toByteArray(Charsets.US_ASCII)
            return try {
                file.inputStream().buffered().use { input ->
                    val buffer = ByteArray(16 * 1024)
                    var keep = 0
                    while (true) {
                        val read = input.read(buffer, keep, buffer.size - keep)
                        if (read < 0) break
                        val size = keep + read
                        if (indexOf(buffer, size, needle) >= 0) return true
                        val carry = (needle.size - 1).coerceAtMost(size)
                        System.arraycopy(buffer, size - carry, buffer, 0, carry)
                        keep = carry
                    }
                    false
                }
            } catch (_: IOException) {
                false
            }
        }

        private fun indexOf(data: ByteArray, size: Int, needle: ByteArray): Int {
            outer@ for (i in 0..size - needle.size) {
                for (j in needle.indices) {
                    if (data[i + j] != needle[j]) continue@outer
                }
                return i
            }
            return -1
        }
    }
}

internal const val PDF_MIN_ZOOM = 1f
internal const val PDF_MAX_ZOOM = 4f
