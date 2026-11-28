package tech.devline.scropy_ui.adb

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Metadata for one entry returned by the ADB SYNC LIST command. */
data class DirEntry(
    val name: String,
    val mode: Int,      // Unix file mode (type bits + permissions)
    val size: Long,
    val mtime: Long,    // seconds since Unix epoch
) {
    val isDirectory: Boolean get() = (mode and 0xF000) == 0x4000  // S_IFDIR
    val isSymlink: Boolean   get() = (mode and 0xF000) == 0xA000  // S_IFLNK
}

/**
 * ADB SYNC protocol client.
 *
 * Open a stream to "sync:", wrap it in this class, then call the desired
 * operation. The SYNC stream is stateful — one operation at a time per instance.
 * Call [quit] before closing the stream.
 */
class AdbSync(private val inp: InputStream, private val out: OutputStream) {

    companion object {
        private const val CHUNK = 64 * 1024   // max DATA chunk
    }

    // ─── Push ────────────────────────────────────────────────────────────────

    /**
     * Push [data] bytes to [remotePath] on the device.
     * [mode] is the Unix file permission (e.g. 0o644).
     * [onProgress] receives cumulative payload bytes written, on the calling thread.
     */
    fun pushFile(
        data: ByteArray,
        remotePath: String,
        mode: Int = 0x1A4 /* 0644 */,
        onProgress: (Long) -> Unit = {},
    ) {
        writePathRequest("SEND", "$remotePath,$mode")

        var offset = 0
        onProgress(0L)
        while (offset < data.size) {
            val end  = minOf(offset + CHUNK, data.size)
            val size = end - offset
            writeId("DATA", size)
            out.write(data, offset, size)
            offset = end
            onProgress(offset.toLong())
        }

        writeId("DONE", (System.currentTimeMillis() / 1000).toInt())
        out.flush()

        val resp = readResponse()
        if (resp.id != "OKAY")
            throw IOException("SYNC push failed: ${resp.message}")
    }

    /**
     * Stream [src] to [remotePath] on the device without loading the whole
     * file into memory. Suitable for large files.
     * [onProgress] receives cumulative payload bytes written, on the calling thread.
     */
    fun pushFileFrom(
        src: InputStream,
        remotePath: String,
        mode: Int = 0x1A4,
        onProgress: (Long) -> Unit = {},
    ) {
        writePathRequest("SEND", "$remotePath,$mode")

        val buf = ByteArray(CHUNK)
        var transferred = 0L
        onProgress(transferred)
        while (true) {
            val n = src.read(buf)
            if (n < 0) break
            if (n == 0) continue
            writeId("DATA", n)
            out.write(buf, 0, n)
            transferred += n
            onProgress(transferred)
        }

        writeId("DONE", (System.currentTimeMillis() / 1000).toInt())
        out.flush()

        val resp = readResponse()
        if (resp.id != "OKAY")
            throw IOException("SYNC push failed: ${resp.message}")
    }

    // ─── Pull ────────────────────────────────────────────────────────────────

    /**
     * Stream [remotePath] from the device into [dest] without buffering the
     * whole file in memory.
     * [onProgress] receives cumulative bytes written to [dest], on the calling thread.
     */
    fun pullFileTo(remotePath: String, dest: OutputStream, onProgress: (Long) -> Unit = {}) {
        writePathRequest("RECV", remotePath)
        out.flush()

        var transferred = 0L
        onProgress(transferred)
        while (true) {
            val id  = String(readN(4), Charsets.UTF_8)
            val len = ByteBuffer.wrap(readN(4)).order(ByteOrder.LITTLE_ENDIAN).int
            when (id) {
                "DATA" -> {
                    dest.write(readN(len))
                    transferred += len
                    onProgress(transferred)
                }
                "DONE" -> break   // len = mtime — ignored
                "FAIL" -> {
                    val msg = if (len > 0) String(readN(len), Charsets.UTF_8) else "unknown"
                    throw IOException("SYNC pull failed: $msg")
                }
                else   -> throw IOException("Unexpected SYNC id during RECV: $id")
            }
        }
    }

    // ─── List ────────────────────────────────────────────────────────────────

    /**
     * List the contents of [remotePath] on the device using the SYNC LIST
     * command.  Returns one [DirEntry] per file/directory (excluding "." and
     * "..").
     */
    fun listDir(remotePath: String): List<DirEntry> {
        writePathRequest("LIST", remotePath)
        out.flush()

        val entries = mutableListOf<DirEntry>()
        while (true) {
            val id = String(readN(4), Charsets.UTF_8)
            when (id) {
                "DENT" -> {
                    // mode(4) + size(4) + mtime(4) + namelen(4)
                    val meta    = ByteBuffer.wrap(readN(16)).order(ByteOrder.LITTLE_ENDIAN)
                    val mode    = meta.int
                    val size    = meta.int.toLong() and 0xFFFFFFFFL
                    val mtime   = meta.int.toLong() and 0xFFFFFFFFL
                    val nameLen = meta.int
                    val name    = String(readN(nameLen), Charsets.UTF_8)
                    if (name != "." && name != "..")
                        entries.add(DirEntry(name, mode, size, mtime))
                }
                "DONE" -> { readN(4); break }   // skip 4-byte pad
                "FAIL" -> {
                    val len = ByteBuffer.wrap(readN(4)).order(ByteOrder.LITTLE_ENDIAN).int
                    val msg = if (len > 0) String(readN(len), Charsets.UTF_8) else "unknown"
                    throw IOException("SYNC list failed: $msg")
                }
                else -> throw IOException("Unexpected SYNC id during LIST: $id")
            }
        }
        return entries
    }

    // ─── Quit ────────────────────────────────────────────────────────────────

    /** Send QUIT to gracefully close the sync session. */
    fun quit() {
        runCatching { writeId("QUIT", 0); out.flush() }
    }

    // ─── Helpers ────────────────────────────────────────────────────────────

    private fun writePathRequest(id: String, path: String) {
        val bytes = path.toByteArray(Charsets.UTF_8)
        writeId(id, bytes.size)
        out.write(bytes)
    }

    private fun writeId(id: String, value: Int) {
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(id.toByteArray(Charsets.UTF_8))
        buf.putInt(value)
        out.write(buf.array())
    }

    private data class SyncResp(val id: String, val message: String = "")

    private fun readResponse(): SyncResp {
        val hdr = readN(8)
        val id  = String(hdr, 0, 4, Charsets.UTF_8)
        val len = ByteBuffer.wrap(hdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
        return if (id == "FAIL" && len > 0) {
            SyncResp(id, String(readN(len), Charsets.UTF_8))
        } else {
            SyncResp(id)
        }
    }

    private fun readN(n: Int): ByteArray {
        val buf = ByteArray(n); var off = 0
        while (off < n) {
            val r = inp.read(buf, off, n - off)
            if (r < 0) throw IOException("SYNC stream closed")
            off += r
        }
        return buf
    }
}
