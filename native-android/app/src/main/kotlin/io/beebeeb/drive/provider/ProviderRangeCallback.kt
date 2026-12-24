package io.beebeeb.drive.provider

import android.os.ProxyFileDescriptorCallback
import android.system.ErrnoException
import android.system.OsConstants
import uniffi.beebeeb_uniffi.RangeReaderHandle

/** Turns P21's range reader into the descriptor Android's file picker reads from. */
internal class ProviderRangeCallback(
    private val reader: RangeReaderHandle,
    private val fileSize: Long,
) : ProxyFileDescriptorCallback() {
    override fun onGetSize(): Long = fileSize

    override fun onRead(offset: Long, size: Int, out: ByteArray): Int {
        if (offset < 0 || offset >= fileSize || size <= 0) return 0
        val end = minOf(fileSize, offset + size.toLong())
        val bytes = try {
            reader.read(offset.toULong(), end.toULong())
        } catch (e: Exception) {
            throw ErrnoException("read", OsConstants.EIO, e)
        }
        val count = minOf(out.size, bytes.size)
        if (count > 0) System.arraycopy(bytes, 0, out, 0, count)
        return count
    }

    override fun onRelease() {
        runCatching { reader.close() }
    }
}
