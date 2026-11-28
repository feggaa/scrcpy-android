package tech.devline.scropy_ui.adb

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.ArrayDeque

/**
 * Single-use, persistent shell-v2 PTY. Public operations never perform transport I/O.
 * Input and resize requests are ordered, including requests made before [onReady].
 * Callbacks run serially on I/O workers; dispatch them to the UI as needed. Explicit
 * [close] suppresses subsequent callbacks (an already executing callback may finish).
 * EOF without an exit packet reports a null exit status. Queue overflow ends the
 * session with an error rather than silently dropping terminal input.
 */
class AdbPtySession(
    private val connection: AdbConnection,
    private val onOutput: (ByteArray) -> Unit,
    private val onExit: (Int?) -> Unit,
    private val onError: (String) -> Unit,
    private val onReady: () -> Unit = {},
) {
    private companion object {
        const val MAX_QUEUED_BYTES = 1024 * 1024
        const val MAX_QUEUED_FRAMES = 256
        const val OUTPUT_CHUNK_SIZE = 16 * 1024
        const val STDIN = 0
        const val STDOUT = 1
        const val STDERR = 2
        const val EXIT = 3
        const val WINDOW_SIZE = 5
    }

    private data class Frame(val id: Int, val data: ByteArray)

    private val lock = Object()
    private val callbackLock = Any()
    private val queue = ArrayDeque<Frame>()
    private var queuedBytes = 0
    private var queuedFrames = 0
    private var started = false
    private var streamReady = false
    private var stream: AdbStream? = null
    private var reader: Thread? = null
    private var writer: Thread? = null
    @Volatile private var terminated = false
    @Volatile private var explicitlyClosed = false

    /** Open an interactive shell once; repeated starts are ignored. */
    fun start(columns: Int, rows: Int) {
        synchronized(lock) {
            if (started || terminated) return
            started = true
            if (!validSize(columns, rows)) {
                terminate(null, "Invalid terminal size: ${columns}x$rows", asynchronous = true)
                return
            }
            val size = sizeFrame(columns, rows)
            queue.addLast(size)
            queuedBytes = size.data.size + 5
            queuedFrames = 1
            reader = Thread(::readLoop, "adb-pty-reader").apply { isDaemon = true }
            writer = Thread(::writeLoop, "adb-pty-writer").apply { isDaemon = true }
            reader!!.start()
            writer!!.start()
        }
    }

    /** Queue a copy of stdin. Calls before start or after termination are ignored. */
    fun write(data: ByteArray) {
        if (data.isNotEmpty()) enqueue(STDIN, data)
    }

    /** Send the shell-v2 window-size control packet, never shell command text. */
    fun resize(columns: Int, rows: Int) {
        synchronized(lock) {
            if (!started || terminated) return
            if (!validSize(columns, rows)) {
                terminate(null, "Invalid terminal size: ${columns}x$rows", asynchronous = true)
                return
            }
            enqueue(WINDOW_SIZE, sizeFrame(columns, rows).data)
        }
    }

    /** Cancel only this session. Does not wait for workers or close the connection. */
    fun close() {
        explicitlyClosed = true
        terminate(null, null, asynchronous = true)
    }

    private fun validSize(columns: Int, rows: Int) = columns in 1..65535 && rows in 1..65535

    private fun sizeFrame(columns: Int, rows: Int) =
        Frame(WINDOW_SIZE, "${rows}x${columns},0x0\u0000".toByteArray(Charsets.US_ASCII))

    private fun enqueue(id: Int, data: ByteArray) {
        synchronized(lock) {
            if (!started || terminated) return
            // Include the in-flight frame and headers in the budget. Check before copying.
            if (queuedFrames >= MAX_QUEUED_FRAMES || data.size > MAX_QUEUED_BYTES - queuedBytes - 5) {
                terminate(null, "Terminal input queue overflow; session closed to avoid lost input", asynchronous = true)
                return
            }
            queue.addLast(Frame(id, data.copyOf()))
            queuedBytes += data.size + 5
            queuedFrames++
            lock.notifyAll()
        }
    }

    private fun readLoop() {
        try {
            val opened = connection.open("shell,v2,TERM=xterm-256color,pty:") { created ->
                synchronized(lock) {
                    if (terminated) {
                        // The connection's open failure path unregisters and closes it.
                        throw IOException("Terminal session closed during open")
                    }
                    stream = created
                }
            }
            synchronized(lock) {
                if (terminated) return
                streamReady = true
                lock.notifyAll()
            }
            readPackets(opened.inputStream)
        } catch (e: Exception) {
            terminate(null, "Terminal read failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun writeLoop() {
        try {
            var readyReported = false
            while (true) {
                val frame: Frame
                val opened: AdbStream
                synchronized(lock) {
                    while (!terminated && (!streamReady || queue.isEmpty())) lock.wait()
                    if (terminated) return
                    frame = queue.removeFirst()
                    opened = stream ?: throw IOException("Terminal stream is unavailable")
                }
                // A single writer owns complete shell frames, even across ADB WRTE chunks.
                val packet = ByteArray(frame.data.size + 5)
                packet[0] = frame.id.toByte()
                for (index in 0..3) packet[index + 1] = (frame.data.size ushr (index * 8)).toByte()
                frame.data.copyInto(packet, 5)
                opened.write(packet)
                synchronized(lock) {
                    if (terminated) return
                    queuedBytes -= packet.size
                    queuedFrames--
                }
                if (!readyReported) {
                    readyReported = true
                    callback { onReady() }
                }
            }
        } catch (e: Exception) {
            terminate(null, "Terminal write failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun readPackets(input: InputStream) {
        val header = ByteArray(5)
        val chunk = ByteArray(OUTPUT_CHUNK_SIZE)
        while (!terminated) {
            if (!readHeader(input, header)) {
                terminate(null, null)
                return
            }
            val id = header[0].toInt() and 0xff
            var remaining = 0L
            for (index in 0..3) {
                remaining = remaining or ((header[index + 1].toLong() and 0xffL) shl (index * 8))
            }
            if (id == EXIT) {
                if (remaining != 1L) throw IOException("Invalid shell-v2 exit packet length: $remaining")
                val status = input.read()
                if (status < 0) throw EOFException("Truncated shell-v2 exit packet")
                terminate(status, null)
                return
            }
            // Never allocate from the peer's unsigned 32-bit payload length.
            while (remaining > 0 && !terminated) {
                val count = input.read(chunk, 0, minOf(remaining, chunk.size.toLong()).toInt())
                if (count < 0) throw EOFException("Truncated shell-v2 payload")
                if (count == 0) continue
                remaining -= count
                if (id == STDOUT || id == STDERR) {
                    val output = chunk.copyOf(count)
                    callback { onOutput(output) }
                }
            }
        }
    }

    private fun readHeader(input: InputStream, header: ByteArray): Boolean {
        var offset = 0
        while (offset < header.size) {
            val count = input.read(header, offset, header.size - offset)
            if (count < 0) {
                if (offset == 0) return false
                throw EOFException("Truncated shell-v2 header")
            }
            offset += count
        }
        return true
    }

    private fun callback(action: () -> Unit) {
        synchronized(callbackLock) {
            if (!explicitlyClosed && !terminated) runCatching(action)
        }
    }

    private fun terminate(exitCode: Int?, error: String?, asynchronous: Boolean = false) {
        val owned: AdbStream?
        val readerThread: Thread?
        val writerThread: Thread?
        synchronized(lock) {
            if (terminated) return
            terminated = true
            owned = stream
            stream = null
            readerThread = reader
            writerThread = writer
            queue.clear()
            queuedBytes = 0
            queuedFrames = 0
            lock.notifyAll()
        }
        val cleanup = {
            if (readerThread != Thread.currentThread()) readerThread?.interrupt()
            if (writerThread != Thread.currentThread()) writerThread?.interrupt()
            try {
                synchronized(callbackLock) {
                    if (!explicitlyClosed && error != null) runCatching { onError(error) }
                    if (!explicitlyClosed) runCatching { onExit(exitCode) }
                }
            } finally {
                // CLSE may wait on the shared transport lock; never do this on the caller/UI.
                runCatching { owned?.close() }
            }
            Unit
        }
        if (asynchronous) {
            Thread(cleanup, "adb-pty-close").apply { isDaemon = true; start() }
        } else {
            cleanup()
        }
    }
}
