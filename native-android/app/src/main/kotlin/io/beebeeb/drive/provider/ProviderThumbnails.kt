package io.beebeeb.drive.provider

import android.content.Context
import io.beebeeb.drive.core.ThumbSize
import io.beebeeb.drive.live.DriveLive

/**
 * A thumbnail is only given when the phone already holds a preview for the file. Nothing is downloaded from here.
 */
internal object ProviderThumbnails {
    suspend fun load(context: Context, id: String): ByteArray? {
        return runCatching { DriveLive.services.files.thumbnail(id, ThumbSize.Tile) }.getOrNull()
    }
}
