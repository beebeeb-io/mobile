package io.beebeeb.drive.areas.scan

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import java.io.ByteArrayOutputStream

/**
 * DA-0419c: all pages become one PDF, in the order of the row, one A4 sheet each. The sheets hold the pictures only:
 * no text layer, no edge finding.
 */
internal object ScanPdf {
    /** A4 in points (1/72 inch): 210 x 297 mm. */
    const val WIDTH = 595
    const val HEIGHT = 842

    fun build(pages: List<Bitmap>): ByteArray {
        val pdf = PdfDocument()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        try {
            val list = pages.ifEmpty {
                listOf(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
            }
            list.forEachIndexed { index, bitmap ->
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(WIDTH, HEIGHT, index + 1).create())
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)
                if (bitmap.width > 0 && bitmap.height > 0) {
                    val scale = minOf(WIDTH.toFloat() / bitmap.width, HEIGHT.toFloat() / bitmap.height)
                    val w = bitmap.width * scale
                    val h = bitmap.height * scale
                    val left = (WIDTH - w) / 2f
                    val top = (HEIGHT - h) / 2f
                    canvas.drawBitmap(bitmap, null, RectF(left, top, left + w, top + h), paint)
                }
                pdf.finishPage(page)
            }
            val out = ByteArrayOutputStream()
            pdf.writeTo(out)
            return out.toByteArray()
        } finally {
            pdf.close()
        }
    }
}
