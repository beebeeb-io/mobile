package io.beebeeb.drive.areas.viewer

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.PreviewContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Writes the original into the phone's shared pictures or movies through MediaStore. */
object SaveToPhone {
    class Unsupported : Exception("This file can't be saved here")

    suspend fun save(context: Context, item: FileItem, content: PreviewContent): Unit = withContext(Dispatchers.IO) {
        if (content !is PreviewContent.Image && content !is PreviewContent.File) throw Unsupported()
        val video = item.kind == FileKind.Video
        val resolver = context.contentResolver
        val collection = if (video) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val mime = mimeOf(item.name) ?: if (video) "video/mp4" else "image/jpeg"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, if (video) "Movies/Beebeeb" else "Pictures/Beebeeb")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(collection, values) ?: throw IllegalStateException("No place to save")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("No stream to save")
            out.use { stream ->
                when (content) {
                    is PreviewContent.Image -> stream.write(content.data)
                    is PreviewContent.File -> content.file.inputStream().use { it.copyTo(stream) }
                    else -> throw Unsupported()
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
            Unit
        } catch (e: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }
}
