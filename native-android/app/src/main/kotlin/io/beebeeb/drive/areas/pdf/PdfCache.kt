package io.beebeeb.drive.areas.pdf

import androidx.compose.ui.graphics.ImageBitmap

/**
 * Keeps the last renders asked for and drops the oldest: at most [max] bitmaps in memory. A render that is asked
 * for twice, at the same page and width, is drawn once.
 */
class PdfCache(private val engine: PdfEngine, private val max: Int = 5) {
    private data class Key(val page: Int, val width: Int)

    private val map = object : LinkedHashMap<Key, ImageBitmap>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, ImageBitmap>?): Boolean = size > max
    }

    fun peek(page: Int, width: Int): ImageBitmap? = synchronized(map) { map[Key(page, width)] }

    suspend fun get(page: Int, width: Int): ImageBitmap? {
        synchronized(map) { map[Key(page, width)] }?.let { return it }
        val drawn = engine.render(page, width) ?: return null
        synchronized(map) { map[Key(page, width)] = drawn }
        return drawn
    }

    fun clear() {
        synchronized(map) { map.clear() }
    }
}
