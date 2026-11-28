package tech.devline.scropy_ui.scrcpy

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tech.devline.scropy_ui.adb.AdbStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer

private const val TAG = "VideoDecoder"

/**
 * Reads the scrcpy video stream from an [AdbStream] and decodes it
 * with [MediaCodec], rendering output to a [Surface].
 *
 * The raw stream format (after the session handshake) is:
 *   [pts_flags: int64 BE] [size: int32 BE] [data: <size> bytes]   (repeated)
 *
 * Bit 63 of pts_flags = CONFIG packet, bit 62 = KEY_FRAME.
 */
class VideoDecoder(
    private val stream: AdbStream,
    private val codecId: Int,
    private val width: Int,
    private val height: Int,
) {
    @Volatile var isRunning = false
        private set

    @Volatile var framesDecoded = 0L
        private set

    private var codec: MediaCodec? = null
    private val codecLock = Object()
    private var codecSurface: Surface? = null
    private var stopped = false
    private val mimeType = when (codecId) {
        ScrcpyProtocol.CODEC_H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
        ScrcpyProtocol.CODEC_H265 -> MediaFormat.MIMETYPE_VIDEO_HEVC
        ScrcpyProtocol.CODEC_AV1 -> "video/av01"
        else -> null
    }

    /** Cached config packet (SPS/PPS) to re-feed after codec restart. */
    private var lastConfigData: ByteArray? = null

    /**
     * Read the stream until it closes or [stop] is called. [restartCodec] attaches
     * rendering independently; while detached, keep draining and caching config.
     */
    suspend fun start() = withContext(Dispatchers.IO) {
        if (mimeType == null) {
            Log.e(TAG, "Unsupported video codec 0x${codecId.toString(16)}")
            return@withContext
        }
        synchronized(codecLock) {
            if (stopped || isRunning) return@withContext
            isRunning = true
        }
        val dis = DataInputStream(stream.inputStream)

        try {
            while (isRunning && !stream.isClosed()) {
                val ptsFlags = dis.readLong()
                val dataSize = dis.readInt()

                if (dataSize <= 0 || dataSize > 4 * 1024 * 1024) {
                    Log.w(TAG, "Invalid packet size $dataSize, skipping")
                    continue
                }

                val isConfig = (ptsFlags and ScrcpyProtocol.FLAG_CONFIG) != 0L
                val pts      = if (isConfig) 0L else (ptsFlags and ScrcpyProtocol.PTS_MASK)
                val data     = ByteArray(dataSize)
                dis.readFully(data)

                synchronized(codecLock) {
                    if (isConfig) lastConfigData = data.clone()
                    val mc = codec ?: return@synchronized // no codec → discard
                    try {
                        feedToCodec(mc, data, pts, isConfig)
                        drainCodec(mc)
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "Codec error (surface destroyed?), releasing codec", e)
                        releaseCodec()
                    }
                }
            }
        } catch (_: IOException) {
            // Stream closed normally
        } catch (e: Exception) {
            Log.e(TAG, "Video decode error", e)
        } finally {
            synchronized(codecLock) {
                isRunning = false
                stopped = true
                releaseCodec()
            }
        }
    }

    /** Release the codec (call before the surface is destroyed). */
    fun releaseCodec() {
        synchronized(codecLock) {
            codec?.let { mc ->
                Log.d(TAG, "Releasing codec")
                runCatching { mc.stop() }
                runCatching { mc.release() }
            }
            codec = null
            codecSurface = null
        }
    }

    /** Attach rendering, returning true only when a codec was created. */
    fun restartCodec(surface: Surface): Boolean = synchronized(codecLock) {
        if (stopped || !surface.isValid) return@synchronized false
        if (codec != null && codecSurface === surface) return@synchronized false
        releaseCodec()
        try {
            configureCodec(surface)
            // Re-feed cached config (SPS/PPS) so decoder is ready for the next keyframe.
            lastConfigData?.let { cfg ->
                feedToCodec(checkNotNull(codec), cfg, 0L, isConfig = true)
                Log.d(TAG, "Re-fed config packet (${cfg.size} bytes)")
            }
            codecSurface = surface
            Log.d(TAG, "Codec attached to surface")
            true
        } catch (e: Exception) {
            releaseCodec()
            throw e
        }
    }

    fun stop() {
        synchronized(codecLock) {
            stopped = true
            isRunning = false
            releaseCodec()
        }
        runCatching { stream.close() }
    }

    // ─── Private helpers ─────────────────────────────────────────────────────

    private fun configureCodec(surface: Surface) {
        val mime = mimeType ?: throw IOException("Unsupported video codec 0x${codecId.toString(16)}")
        val format = MediaFormat.createVideoFormat(mime, width, height)
        val mc = MediaCodec.createDecoderByType(mime)
        codec = mc
        mc.configure(format, surface, null, 0)
        mc.start()
    }

    private fun feedToCodec(mc: MediaCodec, data: ByteArray, pts: Long, isConfig: Boolean) {
        val timeout = 5_000L   // µs
        val idx     = mc.dequeueInputBuffer(timeout)
        if (idx < 0) { Log.w(TAG, "No input buffer available"); return }

        val buf = mc.getInputBuffer(idx) ?: return
        buf.clear()
        buf.put(data)

        val flags = if (isConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
        mc.queueInputBuffer(idx, 0, data.size, pts, flags)
    }

    private fun drainCodec(mc: MediaCodec) {
        val info    = MediaCodec.BufferInfo()
        val timeout = 0L   // non-blocking
        while (true) {
            val idx = mc.dequeueOutputBuffer(info, timeout)
            when {
                idx >= 0 -> {
                    val render = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    mc.releaseOutputBuffer(idx, render)
                    if (render) framesDecoded++
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    Log.d(TAG, "Output format: ${mc.outputFormat}")
                }
                else -> break
            }
        }
    }
}
