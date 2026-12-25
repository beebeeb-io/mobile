package io.beebeeb.drive.areas.audio

import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FilesService
import io.beebeeb.drive.core.PreviewContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Title, artist and cover picture read from the file's own tags; null where the file does not say. */
internal data class AudioTags(
    val title: String? = null,
    val artist: String? = null,
    val artwork: ByteArray? = null,
)

private object TagReader {
    fun read(file: File): AudioTags {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            AudioTags(
                title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() },
                artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)?.trim()?.takeIf { it.isNotEmpty() },
                artwork = retriever.embeddedPicture,
            )
        } catch (_: Throwable) {
            AudioTags()
        } finally {
            runCatching { retriever.release() }
        }
    }
}

/**
 * Tags for what is being played: read straight from the decrypted file, or, for a
 * track that is streamed, from a decrypted copy that is dropped as soon as it is read.
 */
internal suspend fun tagsOf(content: PreviewContent, item: FileItem, files: FilesService): AudioTags = withContext(Dispatchers.IO) {
    when (content) {
        is PreviewContent.File -> TagReader.read(content.file)
        is PreviewContent.Stream -> {
            var copy: File? = null
            try {
                copy = files.exportCopy(listOf(item.id), false).firstOrNull()
                if (copy != null) TagReader.read(copy) else AudioTags()
            } catch (_: Throwable) {
                AudioTags()
            } finally {
                copy?.let { runCatching { files.discardCopies(listOf(it)) } }
            }
        }
        else -> AudioTags()
    }
}

/** The cover picture as Compose draws it; null when the file gave none or a broken one. */
internal fun decodeArtwork(bytes: ByteArray?): ImageBitmap? {
    if (bytes == null || bytes.isEmpty()) return null
    return try {
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        bitmap?.asImageBitmap()
    } catch (_: Throwable) {
        null
    }
}
