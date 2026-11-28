package tech.devline.scropy_ui.adb

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Represents one logical ADB stream (one OPEN/WRTE/OKAY/CLSE conversation).
 * Data received from the device is readable via [inputStream].
 * Use [write] to send data to the device.
 */
class AdbStream internal constructor(val localId: Int) {

    @Volatile internal var remoteId: Int = 0

    private val readLock = Object()
    private var pendingData: ByteArray? = null
    private var pendingOffset = 0

    /** Read device→app data. ACK only consumed packets, never block the ADB dispatcher. */
    val inputStream: InputStream = object : InputStream() {
        override fun read(): Int {
            val byte = ByteArray(1)
            return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            var acknowledge = false
            val count = synchronized(readLock) {
                while (pendingData == null && !closed) readLock.wait()
                val data = pendingData ?: return -1
                val size = minOf(len, data.size - pendingOffset)
                data.copyInto(b, off, pendingOffset, pendingOffset + size)
                pendingOffset += size
                if (pendingOffset == data.size) {
                    pendingData = null
                    pendingOffset = 0
                    acknowledge = true
                }
                size
            }
            if (acknowledge && !closed) sendOkay()
            return count
        }

        override fun available(): Int = synchronized(readLock) {
            (pendingData?.size ?: 0) - pendingOffset
        }

        override fun close() = this@AdbStream.close()
    }

    companion object {
        // ADB max payload per WRTE message (safe for all devices).
        internal const val MAX_PAYLOAD = 4096
    }

    /** Writable side — uses flow-controlled [write] internally. */
    val outputStream: OutputStream = object : OutputStream() {
        override fun write(b: Int) = this@AdbStream.write(byteArrayOf(b.toByte()))
        override fun write(b: ByteArray, off: Int, len: Int) {
            var pos = off
            val end = off + len
            while (pos < end) {
                val chunk = minOf(end - pos, MAX_PAYLOAD)
                this@AdbStream.write(b.copyOfRange(pos, pos + chunk))
                pos += chunk
            }
        }
        override fun write(b: ByteArray) = write(b, 0, b.size)
    }

    // Flow-control: ADB requires waiting for OKAY before sending next WRTE
    // Starts at 0 — first permit is released when device sends OKAY for OPEN
    private val writeLock = Semaphore(0)
    private val readyLatch = CountDownLatch(1)

    @Volatile private var closed = false

    // Callbacks supplied by AdbConnection
    internal lateinit var writeToDevice: (ByteArray) -> Unit
    internal lateinit var sendOkay: () -> Unit
    internal lateinit var onCloseCallback: () -> Unit

    // ─── Called by AdbConnection dispatcher ──────────────────────────────

    internal fun onData(data: ByteArray) {
        if (data.isEmpty()) {
            if (!closed) sendOkay()
            return
        }
        synchronized(readLock) {
            if (closed) return
            // Standard ADB allows only one unacknowledged WRTE per stream.
            if (pendingData != null) throw IOException("ADB peer sent data before acknowledgement")
            pendingData = data
            readLock.notifyAll()
        }
    }

    internal fun onOkay() {
        if (closed) return
        readyLatch.countDown()
        writeLock.release()
    }

    internal fun onClose() {
        synchronized(readLock) {
            if (closed) return
            closed = true
            readLock.notifyAll()
        }
        readyLatch.countDown()
        writeLock.release()
    }

    // ─── Public API ────────────────────────────────────────────────────────

    /** Block until the device acknowledges OPEN (sets remoteId). */
    fun waitReady(timeoutMs: Long = 5000) {
        if (!readyLatch.await(timeoutMs, TimeUnit.MILLISECONDS))
            throw IOException("ADB stream open timed out")
        if (closed) throw IOException("ADB stream was closed")
    }

    fun write(data: ByteArray) {
        if (closed) throw IOException("Stream closed")
        // Chunk to MAX_PAYLOAD — each chunk is a separate WRTE/OKAY cycle
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + MAX_PAYLOAD, data.size)
            val chunk = if (offset == 0 && end == data.size) data else data.copyOfRange(offset, end)
            if (!writeLock.tryAcquire(5, TimeUnit.SECONDS))
                throw IOException("ADB WRTE timed out waiting for OKAY")
            if (closed) throw IOException("Stream closed")
            writeToDevice(chunk)
            offset = end
        }
    }

    fun close() {
        val notifyPeer = synchronized(readLock) {
            val wasOpen = !closed
            closed = true
            pendingData = null
            pendingOffset = 0
            readLock.notifyAll()
            wasOpen
        }
        readyLatch.countDown()
        writeLock.release()
        if (notifyPeer) onCloseCallback()
    }

    fun isClosed() = closed
}
