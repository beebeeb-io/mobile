package io.beebeeb.drive.live.photos

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt
import uniffi.beebeeb_uniffi.ImageCodecCallback

/**
 * Core's image encoder on Android: pictures through [ImageDecoder], which applies the EXIF turn itself, and videos
 * through [MediaMetadataRetriever], turned by the track's rotation. WebP is written for thumbnails, JPEG for the
 * previews. A picture that cannot be read gives null, and core takes the next step of its policy.
 */
class ThumbnailCodec : ImageCodecCallback {
    override fun encode(sourcePath: String, maxDimension: UInt, quality: Float, format: String): ByteArray? {
        val edge = maxDimension.toInt().coerceAtLeast(1)
        val bitmap = decodeUpright(sourcePath, edge) ?: return null
        return try {
            encodeBitmap(bitmap, format, quality)
        } finally {
            bitmap.recycle()
        }
    }
}

/** A picture or video frame at most [maxEdge] on its long side, turned the way the camera stood. */
internal fun decodeUpright(sourcePath: String, maxEdge: Int): Bitmap? {
    val file = File(sourcePath)
    if (!file.isFile) return null
    return decodeSource(ImageDecoder.createSource(file), maxEdge) ?: videoFrame(sourcePath, maxEdge)
}

/** A picture from its original bytes (the photo backup's originals), at most [maxEdge] on its long side. */
internal fun decodeUpright(bytes: ByteArray, maxEdge: Int): Bitmap? =
    decodeSource(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), maxEdge)

private fun decodeSource(source: ImageDecoder.Source, maxEdge: Int): Bitmap? = try {
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val width = info.size.width
        val height = info.size.height
        if (width > 0 && height > 0) {
            val edge = max(width, height)
            if (edge > maxEdge) {
                val scale = maxEdge.toFloat() / edge
                decoder.setTargetSize(
                    (width * scale).roundToInt().coerceAtLeast(1),
                    (height * scale).roundToInt().coerceAtLeast(1),
                )
            }
        }
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
} catch (_: Throwable) {
    null
}

private fun videoFrame(sourcePath: String, maxEdge: Int): Bitmap? {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(sourcePath)
        var frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
        val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        if (rotation != 0) {
            val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
            val turned = Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, matrix, true)
            if (turned != frame) {
                frame.recycle()
                frame = turned
            }
        }
        val edge = max(frame.width, frame.height)
        if (edge > maxEdge) {
            val scale = maxEdge.toFloat() / edge
            val scaled = Bitmap.createScaledBitmap(
                frame,
                (frame.width * scale).roundToInt().coerceAtLeast(1),
                (frame.height * scale).roundToInt().coerceAtLeast(1),
                true,
            )
            if (scaled != frame) frame.recycle()
            frame = scaled
        }
        return frame
    } catch (_: Throwable) {
        return null
    } finally {
        runCatching { retriever.release() }
    }
}

/** WebP for "webp" (Android cannot write HEIC, so that falls to WebP too) and JPEG for "jpeg". Quality is 0..100. */
internal fun encodeBitmap(bitmap: Bitmap, format: String, quality: Float): ByteArray? {
    val out = ByteArrayOutputStream()
    val q = percent(quality)
    val ok = when (format.lowercase()) {
        "jpeg", "jpg" -> bitmap.compress(Bitmap.CompressFormat.JPEG, q, out)
        else -> if (Build.VERSION.SDK_INT >= 30) {
            bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, q, out)
        } else {
            @Suppress("DEPRECATION")
            bitmap.compress(Bitmap.CompressFormat.WEBP, q, out)
        }
    }
    return if (ok) out.toByteArray() else null
}

private fun percent(quality: Float): Int {
    // Core passes 0..100; a fraction from one to zero is taken as the same scale.
    val pct = if (quality > 0f && quality <= 1f) quality * 100f else quality
    return pct.roundToInt().coerceIn(0, 100)
}

/** A preview at 80, and once more at 60 when the first does not fit the server's cap. */
internal fun encodeFitting(bytes: ByteArray, longEdge: Int, maxBytes: Int): ByteArray? {
    val bitmap = decodeUpright(bytes, longEdge) ?: return null
    return try {
        val first = encodeBitmap(bitmap, "jpeg", 80f) ?: return null
        if (first.size <= maxBytes) first else encodeBitmap(bitmap, "jpeg", 60f)
    } finally {
        bitmap.recycle()
    }
}

/** One JPEG of the original bytes, at most [longEdge] on its long side; [quality] is 0..1 or 0..100. */
internal fun encodeJpeg(bytes: ByteArray, longEdge: Int, quality: Float): ByteArray? {
    val bitmap = decodeUpright(bytes, longEdge) ?: return null
    return try {
        encodeBitmap(bitmap, "jpeg", quality)
    } finally {
        bitmap.recycle()
    }
}
