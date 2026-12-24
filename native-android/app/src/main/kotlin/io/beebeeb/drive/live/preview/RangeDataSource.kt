package io.beebeeb.drive.live.preview

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import io.beebeeb.drive.live.DriveErrors
import kotlinx.coroutines.CancellationException
import uniffi.beebeeb_uniffi.DownloadData
import uniffi.beebeeb_uniffi.RangeReaderHandle
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.max
import kotlin.math.min

/**
 * Reads a video or sound through core's [RangeReaderHandle], span by span: the file is decrypted only in the pieces
 * the player asks for and never written open to disk.
 */
@OptIn(UnstableApi::class)
internal class RangeDataSource(
    private val reader: RangeReaderHandle,
    private val size: Long,
    private val chunk: Long,
    private val uri: Uri,
) : DataSource {
    private val listeners = CopyOnWriteArrayList<TransferListener>()
    private var position = 0L
    private var limit = C.LENGTH_UNSET.toLong()
    private var buffer = ByteArray(0)
    private var bufferStart = 0L
    private var openSpec: DataSpec? = null

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
    }

    override fun open(dataSpec: DataSpec): Long {
        val start = max(0L, dataSpec.position)
        position = start
        limit = if (dataSpec.length == C.LENGTH_UNSET.toLong()) -1L else start + dataSpec.length
        buffer = ByteArray(0)
        bufferStart = 0L
        openSpec = dataSpec
        for (l in listeners) runCatching { l.onTransferInitializing(this, dataSpec, false) }
        for (l in listeners) runCatching { l.onTransferStart(this, dataSpec, false) }
        return when {
            size <= 0L -> C.LENGTH_UNSET.toLong()
            limit >= 0L -> max(0L, min(size, limit) - position)
            else -> max(0L, size - position)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val end = when {
            size <= 0L -> return C.RESULT_END_OF_INPUT
            limit >= 0L -> min(size, limit)
            else -> size
        }
        if (position >= end) return C.RESULT_END_OF_INPUT
        val want = min(length.toLong(), end - position).toInt()
        if (want <= 0) return C.RESULT_END_OF_INPUT
        var copied = 0
        while (copied < want) {
            val available = if (position >= bufferStart && position < bufferStart + this.buffer.size) {
                bufferStart + this.buffer.size - position
            } else {
                0L
            }
            if (available <= 0L) {
                fill(end)
                continue
            }
            val take = min(want - copied.toLong(), available).toInt()
            System.arraycopy(this.buffer, (position - bufferStart).toInt(), buffer, offset + copied, take)
            position += take
            copied += take
        }
        notifyBytes(copied)
        return copied
    }

    private fun fill(end: Long) {
        val span = max(chunk, 1L)
        var next = min(end, (position / span + 1L) * span)
        if (next <= position) next = min(end, position + span)
        val got = try {
            reader.read(position.toULong(), next.toULong())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw IOException(DriveErrors.of(e).text, e)
        }
        if (got.isEmpty() && next > position) {
            throw IOException("The file ended early.")
        }
        buffer = got
        bufferStart = position
    }

    private fun notifyBytes(bytes: Int) {
        val spec = openSpec ?: return
        for (l in listeners) runCatching { l.onBytesTransferred(this, spec, false, bytes) }
    }

    override fun getUri(): Uri = uri

    override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()

    override fun close() {
        val spec = openSpec
        openSpec = null
        if (spec != null) {
            for (l in listeners) runCatching { l.onTransferEnd(this, spec, false) }
        }
        position = 0L
        limit = C.LENGTH_UNSET.toLong()
        buffer = ByteArray(0)
        bufferStart = 0L
    }

    companion object {
        fun uriFor(fileId: String, name: String): Uri = Uri.Builder()
            .scheme("beebeeb")
            .authority("stream")
            .appendPath(fileId)
            .appendPath(safeName(name))
            .build()

        fun mediaSource(reader: RangeReaderHandle, file: DownloadData, uri: Uri, mime: String?): MediaSource {
            val size = if (file.sizeBytes > Long.MAX_VALUE.toULong()) Long.MAX_VALUE else file.sizeBytes.toLong()
            val chunk = if (file.chunkSizeBytes > Long.MAX_VALUE.toULong()) {
                Long.MAX_VALUE
            } else {
                max(1L, file.chunkSizeBytes.toLong())
            }
            val factory = object : DataSource.Factory {
                override fun createDataSource(): DataSource = RangeDataSource(reader, size, chunk, uri)
            }
            val item = MediaItem.Builder()
                .setUri(uri)
                .setMediaId(file.fileId)
                .apply { if (!mime.isNullOrBlank()) setMimeType(mime) }
                .build()
            return ProgressiveMediaSource.Factory(factory).createMediaSource(item)
        }
    }
}
