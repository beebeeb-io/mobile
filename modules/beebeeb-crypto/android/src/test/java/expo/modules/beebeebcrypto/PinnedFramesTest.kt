package expo.modules.beebeebcrypto

import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A v2 file decrypts through each Android content path: the offline copy, the video chunk reader
 * and the per-chunk bridge's opener. The fake core below opens a frame only when it is read with its
 * pinned position (index, last flag), like core's v2 reader; the raw reader cannot open any v2 frame.
 */
class PinnedFramesTest {
  private val chunk = 8L
  private val plain = ByteArray(20) { (it * 7 + 1).toByte() } // 3 chunks: 8 + 8 + 4

  /** v2 frame: nonce(12) | body xor (index+1) | 16-byte tag binding index and last flag. */
  private fun seal(index: Int, isLast: Boolean, pt: ByteArray): ByteArray {
    val nonce = ByteArray(12) { index.toByte() }
    val body = ByteArray(pt.size) { (pt[it].toInt() xor (index + 1)).toByte() }
    val tag = ByteArray(16) { (index * 2 + if (isLast) 1 else 0).toByte() }
    return nonce + body + tag
  }

  private fun openV2(index: Int, isLast: Boolean, frame: ByteArray): ByteArray {
    val tag = frame.copyOfRange(frame.size - 16, frame.size)
    check(tag.all { it.toInt() == index * 2 + (if (isLast) 1 else 0) }) { "frame $index fails the pinned check" }
    return ByteArray(frame.size - 28) { (frame[12 + it].toInt() xor (index + 1)).toByte() }
  }

  private fun v2File(dir: File): File {
    val f = File(dir, "v2.enc")
    val out = ByteArrayOutputStream()
    for (i in 0 until 3) {
      val s = (i * chunk).toInt()
      val e = minOf(plain.size, s + chunk.toInt())
      out.write(seal(i, i == 2, plain.copyOfRange(s, e)))
    }
    f.writeBytes(out.toByteArray())
    return f
  }

  private fun tempDir(): File = java.nio.file.Files.createTempDirectory("pinned").toFile().also { it.deleteOnExit() }

  /** Mirrors the ChunkDecryptor push form: frames in order, finish() fails on a short stream. */
  private class FakePush(val total: Int, val open: (Int, Boolean, ByteArray) -> ByteArray) : PushDecryptor {
    var next = 0
    var finished = false
    override fun push(frame: ByteArray): ByteArray = open(next, next == total - 1, frame).also { next++ }
    override fun finish() { check(next == total) { "truncated" }; finished = true }
  }

  @Test
  fun offlineCopyOfV2FileDecryptsThroughThePinnedReader() {
    val enc = v2File(tempDir())
    val out = ByteArrayOutputStream()
    val d = FakePush(3, ::openV2)
    PinnedFrames.decryptWindows(enc, chunk, 3, plain.size.toLong(), d, out)
    assertArrayEquals(plain, out.toByteArray())
    assertTrue(d.finished)
  }

  @Test
  fun offlineCopyThroughTheRawReaderFailsOnV2() {
    val enc = v2File(tempDir())
    val raw = object : PushDecryptor {
      override fun push(frame: ByteArray): ByteArray = error("raw decryptChunk cannot open a v2 frame")
      override fun finish() {}
    }
    assertThrows(IllegalStateException::class.java) {
      PinnedFrames.decryptWindows(enc, chunk, 3, plain.size.toLong(), raw, ByteArrayOutputStream())
    }
  }

  @Test
  fun offlineCopyWithATruncatedPayloadFails() {
    val enc = v2File(tempDir())
    enc.writeBytes(enc.readBytes().copyOf(enc.length().toInt() - 5))
    assertThrows(Exception::class.java) {
      PinnedFrames.decryptWindows(enc, chunk, 3, plain.size.toLong(), FakePush(3, ::openV2), ByteArrayOutputStream())
    }
  }

  @Test
  fun videoChunksOfV2FileDecryptAtAnyIndexThroughTheOpener() {
    val enc = v2File(tempDir())
    val opener = FrameOpener(::openV2)
    // The pump fills last-first, then 0..n-2: out of order, each chunk on its own.
    for (i in listOf(2, 0, 1)) {
      val s = (i * chunk).toInt()
      val e = minOf(plain.size, s + chunk.toInt())
      assertArrayEquals(
        plain.copyOfRange(s, e),
        PinnedFrames.decryptStreamChunk(enc, i, 3, chunk, plain.size.toLong(), opener),
      )
    }
  }

  @Test
  fun videoOpenerGetsTheLastFlagOnlyForTheLastChunk() {
    val enc = v2File(tempDir())
    val seen = mutableListOf<Pair<Int, Boolean>>()
    val opener = FrameOpener { i, last, f -> seen.add(i to last); openV2(i, last, f) }
    for (i in 0 until 3) PinnedFrames.decryptStreamChunk(enc, i, 3, chunk, plain.size.toLong(), opener)
    assertEquals(listOf(0 to false, 1 to false, 2 to true), seen)
    assertFalse(seen.any { it.first < 2 && it.second })
  }

  @Test
  fun bridgeFrameRejectsAWrongPosition() {
    val frame = seal(1, false, plain.copyOfRange(8, 16))
    val opener = FrameOpener(::openV2)
    assertArrayEquals(plain.copyOfRange(8, 16), opener.open(1, false, frame))
    assertThrows(IllegalStateException::class.java) { opener.open(1, true, frame) }
    assertThrows(IllegalStateException::class.java) { opener.open(0, false, frame) }
  }
}
