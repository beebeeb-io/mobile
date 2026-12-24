package io.beebeeb.drive.kit

import java.util.Locale
import kotlin.math.round

/**
 * Sizes as the list shows them: bytes below a thousand, then KB, MB, GB, TB.
 * One decimal under ten ("3.6 MB"), whole numbers above ("84 KB"), and a
 * rounding that would read "1000 KB" or "10.0 KB" steps up to "1.0 MB" or "10 KB".
 */
fun formatSize(bytes: Long): String {
    val size = if (bytes < 0L) 0L else bytes
    if (size < 1000L) return if (size == 1L) "1 byte" else "$size bytes"
    var value = size.toDouble()
    var unit = -1
    while (value >= 1000.0 && unit < UNITS.lastIndex) {
        value /= 1000.0
        unit++
    }
    return withUnit(value, unit)
}

private fun withUnit(value: Double, unit: Int): String {
    if (value < 10.0) {
        val one = round(value * 10.0) / 10.0
        if (one < 10.0) return String.format(Locale.UK, "%.1f %s", one, UNITS[unit])
        return whole(one, unit)
    }
    return whole(value, unit)
}

private fun whole(value: Double, unit: Int): String {
    val rounded = round(value)
    if (rounded >= 1000.0 && unit < UNITS.lastIndex) {
        return withUnit(rounded / 1000.0, unit + 1)
    }
    return String.format(Locale.UK, "%.0f %s", rounded, UNITS[unit])
}

private val UNITS = listOf("KB", "MB", "GB", "TB", "PB")

fun Long.fileSize(): String = formatSize(this)

/**
 * The two parts of "Uploading, 2.1 of 3.6 MB": the sent part drops its unit
 * when it is the same unit as the whole, so the line is not "3.6 MB of 3.6 MB".
 */
fun uploadParts(progress: Double, totalBytes: Long): Pair<String, String> {
    val clamped = progress.coerceIn(0.0, 1.0)
    val total = if (totalBytes < 0L) 0L else totalBytes
    val sent = (total * clamped).toLong()
    val all = formatSize(total)
    var part = formatSize(sent)
    val unit = all.substringAfterLast(' ')
    if (unit.length < all.length && part.endsWith(" $unit")) {
        part = part.removeSuffix(" $unit").trimEnd()
    }
    return part to all
}
