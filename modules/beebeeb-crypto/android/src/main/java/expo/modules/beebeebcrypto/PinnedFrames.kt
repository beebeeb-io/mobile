package expo.modules.beebeebcrypto

import expo.modules.kotlin.exception.CodedException
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import uniffi.beebeeb_uniffi.ChunkDecryptorHandle
import uniffi.beebeeb_uniffi.FileKeyHandle
import uniffi.beebeeb_uniffi.NameMetadataDto

/** Sequential frame reader: one wire frame (`nonce || ciphertext || tag`) in, plaintext out. */
internal interface PushDecryptor {
  fun push(frame: ByteArray): ByteArray
  /** End-of-stream check (v2 truncation); throws when the stream ended early. */
  fun finish()
}

/** Random-access frame reader (video seeks): chunk [index] of a file whose last chunk is known. */
internal fun interface FrameOpener {
  fun open(index: Int, isLast: Boolean, frame: ByteArray): ByteArray
}

/**
 * Every content read on Android goes through core's pinned chunk readers (the file's own sealed
 * name record gives the chunk format, version id and commitment), never raw `decryptChunk`, which
 * cannot open a v2 file. The loops live here, free of module state, so the JVM tests drive them.
 */
internal object PinnedFrames {
  fun sequential(handle: ChunkDecryptorHandle): PushDecryptor = object : PushDecryptor {
    override fun push(frame: ByteArray): ByteArray = handle.pushFrame(frame).data
    override fun finish() { handle.finish() }
  }

  fun opener(key: FileKeyHandle, fileId: String, metadata: NameMetadataDto): FrameOpener =
    FrameOpener { index, isLast, frame ->
      key.decryptChunkFrame(fileId, metadata, index.toUInt(), isLast, frame)
    }

  /** Offline copy: every window of [encFile] through [decryptor] into [out]. */
  fun decryptWindows(
    encFile: File,
    chunkSizeBytes: Long,
    chunkCount: Int,
    originalSize: Long,
    decryptor: PushDecryptor,
    out: OutputStream,
    isCancelled: () -> Boolean = { false },
    onChunk: (Int) -> Unit = {},
  ) {
    val encSize = encFile.length()
    RandomAccessFile(encFile, "r").use { raf ->
      var chunkStart = 0L
      for (index in 0 until chunkCount) {
        if (isCancelled()) throw CodedException("ERR_CANCELLED", "Offline decrypt cancelled", null)
        val plaintextSize = VideoChunkMath.plaintextSize(index, chunkCount, chunkSizeBytes, originalSize)
        if (plaintextSize <= 0L) throw CodedException("ERR_CHUNK_SIZE", "Invalid chunk size", null)
        val windowSize = VideoChunkMath.CHUNK_OVERHEAD_BYTES + plaintextSize
        if (chunkStart + windowSize > encSize) {
          throw CodedException("ERR_TRUNCATED", "Encrypted payload ended before chunk $index", null)
        }
        val window = ByteArray(windowSize.toInt())
        raf.seek(chunkStart)
        raf.readFully(window)
        out.write(decryptor.push(window))
        chunkStart += windowSize
        onChunk(index + 1)
      }
      if (chunkStart != encSize) {
        throw CodedException("ERR_TRAILING", "Encrypted payload has trailing bytes", null)
      }
      decryptor.finish()
      out.flush()
    }
  }

  /** Video stream: chunk [index] of the downloaded ciphertext through [opener]. */
  fun decryptStreamChunk(
    encFile: File,
    index: Int,
    chunkCount: Int,
    chunkSize: Long,
    originalSize: Long,
    opener: FrameOpener,
  ): ByteArray {
    val window = ByteArray(VideoChunkMath.windowSize(index, chunkCount, chunkSize, originalSize).toInt())
    RandomAccessFile(encFile, "r").use { raf ->
      raf.seek(VideoChunkMath.encOffset(index, chunkCount, chunkSize))
      raf.readFully(window)
    }
    return opener.open(index, index == chunkCount - 1, window)
  }
}
