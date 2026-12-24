package io.beebeeb.drive.areas.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Rect
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

/** Decodes a region of a JPEG at native resolution, applied with its EXIF orientation. */
class RegionSource private constructor(
    private val bytes: ByteArray,
    private val orientation: Int,
    val nativeWidth: Int,
    val nativeHeight: Int,
    private val rawWidth: Int,
    private val rawHeight: Int,
) {
    suspend fun decode(rect: Rect): Bitmap? = withContext(Dispatchers.IO) {
        val raw = orientedToRaw(rect)
        if (raw.width() < 1 || raw.height() < 1) return@withContext null
        val decoder = try {
            BitmapRegionDecoderFactory.newInstance(bytes)
        } catch (e: Exception) {
            null
        } ?: return@withContext null
        try {
            val options = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val chunk = decoder.decodeRegion(raw, options) ?: return@withContext null
            if (orientation == ExifInterface.ORIENTATION_NORMAL || orientation == ExifInterface.ORIENTATION_UNDEFINED) {
                chunk
            } else {
                val matrix = orientationMatrix(orientation, chunk.width, chunk.height)
                Bitmap.createBitmap(chunk, 0, 0, chunk.width, chunk.height, matrix, true)
            }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { decoder.recycle() }
        }
    }

    private fun orientedToRaw(rect: Rect): Rect = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_180 -> Rect(
            rawWidth - rect.right, rawHeight - rect.bottom,
            rawWidth - rect.left, rawHeight - rect.top,
        )
        ExifInterface.ORIENTATION_ROTATE_90 -> Rect(
            rect.top, rawHeight - rect.right,
            rect.bottom, rawHeight - rect.left,
        )
        ExifInterface.ORIENTATION_ROTATE_270 -> Rect(
            rawWidth - rect.bottom, rect.left,
            rawWidth - rect.top, rect.right,
        )
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Rect(
            rawWidth - rect.right, rect.top,
            rawWidth - rect.left, rect.bottom,
        )
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> Rect(
            rect.left, rawHeight - rect.bottom,
            rect.right, rawHeight - rect.top,
        )
        ExifInterface.ORIENTATION_TRANSPOSE -> Rect(
            rect.top, rect.left,
            rect.bottom, rect.right,
        )
        ExifInterface.ORIENTATION_TRANSVERSE -> Rect(
            rawWidth - rect.bottom, rawHeight - rect.right,
            rawWidth - rect.top, rawHeight - rect.left,
        )
        else -> Rect(rect)
    }

    companion object {
        fun open(bytes: ByteArray): RegionSource? {
            val jpeg = bytes.size > 3 &&
                (bytes[0].toInt() and 0xFF) == 0xFF &&
                (bytes[1].toInt() and 0xFF) == 0xD8
            if (!jpeg) return null
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            val rw = options.outWidth
            val rh = options.outHeight
            if (rw <= 0 || rh <= 0) return null
            val orientation = try {
                ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            } catch (e: Exception) {
                ExifInterface.ORIENTATION_NORMAL
            }
            val swapped = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
                orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                orientation == ExifInterface.ORIENTATION_TRANSVERSE
            val nw = if (swapped) rh else rw
            val nh = if (swapped) rw else rh
            return RegionSource(bytes, orientation, nw, nh, rw, rh)
        }

        fun orientationMatrix(orientation: Int, w: Int, h: Int): Matrix {
            val wf = w.toFloat()
            val hf = h.toFloat()
            return when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> Matrix().apply {
                    setRotate(90f)
                    postTranslate(hf, 0f)
                }
                ExifInterface.ORIENTATION_ROTATE_180 -> Matrix().apply {
                    setRotate(180f)
                    postTranslate(wf, hf)
                }
                ExifInterface.ORIENTATION_ROTATE_270 -> Matrix().apply {
                    setRotate(270f)
                    postTranslate(0f, wf)
                }
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Matrix().apply {
                    setScale(-1f, 1f)
                    postTranslate(wf, 0f)
                }
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> Matrix().apply {
                    setScale(1f, -1f)
                    postTranslate(0f, hf)
                }
                ExifInterface.ORIENTATION_TRANSPOSE -> Matrix().apply {
                    setRotate(90f)
                    postTranslate(hf, 0f)
                    postScale(-1f, 1f)
                    postTranslate(hf, 0f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> Matrix().apply {
                    setRotate(90f)
                    postTranslate(hf, 0f)
                    postScale(1f, -1f)
                    postTranslate(0f, wf)
                }
                else -> Matrix()
            }
        }
    }
}
