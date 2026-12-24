package io.beebeeb.drive.areas.viewer

import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect

internal object BitmapRegionDecoderFactory {
    fun newInstance(bytes: ByteArray): BitmapRegionDecoder? =
        BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
}

/** A bitmap decoded for an exact base-image rectangle, ready to draw over that rectangle. */
internal class SharpPiece(val bitmap: Bitmap, val baseRect: Rect)
