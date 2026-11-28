package tech.devline.scropy_ui

import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.util.Rational
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup.LayoutParams
import android.view.WindowInsetsController
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import tech.devline.scropy_ui.adb.AdbConnection
import tech.devline.scropy_ui.scrcpy.AudioPlayer
import tech.devline.scropy_ui.scrcpy.ControlSender
import tech.devline.scropy_ui.scrcpy.ScrcpySession
import tech.devline.scropy_ui.scrcpy.VideoDecoder
import tech.devline.scropy_ui.ui.theme.ScropyTheme
import tech.devline.scropy_ui.ui.components.ConsoleEmptyState
import tech.devline.scropy_ui.ui.components.ConsoleNotice
import tech.devline.scropy_ui.ui.components.ConsoleSectionLabel
import tech.devline.scropy_ui.ui.components.SvgIcon
import androidx.compose.ui.text.style.TextOverflow
import kotlin.math.roundToInt

class StreamActivity : ComponentActivity() {

    companion object {
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_USB_DEVICE = "usb_device"
    }

    // ─── Session state ────────────────────────────────────────────────────────
    private var adbConn:     AdbConnection? = null
    private var session:     ScrcpySession? = null
    private var videoDecoder: VideoDecoder? = null
    private var audioPlayer:  AudioPlayer?  = null
    private var controlSender: ControlSender? = null
    private var connectionJob: Job? = null
    private var decodeJob: Job? = null
    private var audioJob:  Job? = null
    private var streamVisible = false
    private var videoBounds: Rect? = null

    private var surface: Surface? = null

    // ─── UI state ─────────────────────────────────────────────────────────────
    private var statusText  = mutableStateOf("Connecting…")
    private var errorText   = mutableStateOf<String?>(null)
    private var isConnected = mutableStateOf(false)
    private var videoAspectRatio = mutableFloatStateOf(9f / 16f)
    private var pictureInPicture = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Go fully immersive — hide status bar and navigation bar
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        // Determine connection mode: USB or TCP
        val usbDevice: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_USB_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_USB_DEVICE)
        }

        val host = intent.getStringExtra(EXTRA_HOST)
        val port = intent.getIntExtra(EXTRA_PORT, 5555)

        if (usbDevice == null && host == null) { finish(); return }

        setContent {
            ScropyTheme {
                StreamScreen(
                    statusText  = statusText.value,
                    errorText   = errorText.value,
                    isConnected = isConnected.value,
                    videoAspectRatio = videoAspectRatio.floatValue,
                    pictureInPicture = pictureInPicture.value,
                    onVideoBoundsChanged = { bounds ->
                        if (!pictureInPicture.value && bounds != videoBounds) {
                            videoBounds = bounds
                            updatePictureInPictureParams()
                        }
                    },
                    onSurfaceReady      = { s ->
                        surface = s
                        if (isConnected.value) {
                            restoreVideoIfReady()
                        } else {
                            if (usbDevice != null) {
                                connectUsbIfReady(usbDevice)
                            } else {
                                connectIfReady(host!!, port)
                            }
                        }
                    },
                    onSurfaceDestroyed  = {
                        surface = null
                        videoDecoder?.releaseCodec()
                        updatePictureInPictureParams()
                    },
                    onTouchEvent        = { ev, w, h ->
                        if (!isInPictureInPictureMode) controlSender?.sendTouchEvent(ev, w, h)
                    },
                    onScrollEvent       = { ev, w, h ->
                        if (!isInPictureInPictureMode) controlSender?.sendScrollEvent(ev, w, h)
                    },
                    onDisconnect        = { disconnectAll(); finish() },
                )
            }
        }
    }

    // ─── Connection lifecycle ─────────────────────────────────────────────────

    private fun connectIfReady(host: String, port: Int) {
        if (surface == null || isConnected.value || connectionJob?.isActive == true) return
        connectionJob = lifecycleScope.launch {
            try {
                statusText.value  = "Connecting to $host:$port …"
                adbConn = AdbConnection.connectTcp(this@StreamActivity, host, port)

                statusText.value  = "Starting server…"
                session = ScrcpySession.start(
                    context    = this@StreamActivity,
                    adb        = adbConn!!,
                    enableAudio = true,
                )

                val sess = session!!
                val info = sess.deviceInfo

                controlSender = ControlSender(sess.controlStream).also {
                    it.deviceWidth  = info.width
                    it.deviceHeight = info.height
                }

                videoDecoder = VideoDecoder(
                    stream  = sess.videoStream,
                    codecId = info.videoCodec,
                    width   = info.width,
                    height  = info.height,
                )

                videoAspectRatio.floatValue = info.width.toFloat().coerceAtLeast(1f) / info.height.coerceAtLeast(1)
                statusText.value  = "Streaming ${info.name}"
                isConnected.value = true

                val decoder = checkNotNull(videoDecoder)
                decodeJob = launch(Dispatchers.IO) { decoder.start() }
                restoreVideoIfReady()
                if (!isConnected.value) return@launch

                if (sess.audioStream != null && info.audioCodec != 0) {
                    android.util.Log.i("StreamActivity", "Starting audio: codec=0x${info.audioCodec.toString(16)}")
                    val player = AudioPlayer(sess.audioStream, info.audioCodec).also { it.paused = !streamVisible }
                    audioPlayer = player
                    audioJob = launch(Dispatchers.IO) { player.start() }
                } else {
                    android.util.Log.w("StreamActivity", "Audio skipped: stream=${sess.audioStream != null} codec=0x${info.audioCodec.toString(16)}")
                }

            } catch (e: Exception) {
                if (e is CancellationException) throw e
                android.util.Log.e("StreamActivity", "TCP connection failed", e)
                errorText.value   = e.message ?: "Unknown error"
                statusText.value  = "Failed"
                isConnected.value = false
                updatePictureInPictureParams()
            }
        }
    }

    private fun connectUsbIfReady(device: UsbDevice) {
        if (surface == null || isConnected.value || connectionJob?.isActive == true) return
        connectionJob = lifecycleScope.launch {
            try {
                statusText.value = "Connecting via USB…"
                val usbManager = getSystemService(USB_SERVICE) as UsbManager
                adbConn = AdbConnection.connectUsb(this@StreamActivity, device, usbManager)

                statusText.value = "Starting server…"
                session = ScrcpySession.start(
                    context     = this@StreamActivity,
                    adb         = adbConn!!,
                    enableAudio = true,
                )

                val sess = session!!
                val info = sess.deviceInfo

                controlSender = ControlSender(sess.controlStream).also {
                    it.deviceWidth  = info.width
                    it.deviceHeight = info.height
                }

                videoDecoder = VideoDecoder(
                    stream  = sess.videoStream,
                    codecId = info.videoCodec,
                    width   = info.width,
                    height  = info.height,
                )

                videoAspectRatio.floatValue = info.width.toFloat().coerceAtLeast(1f) / info.height.coerceAtLeast(1)
                statusText.value  = "Streaming ${info.name} (USB)"
                isConnected.value = true

                val decoder = checkNotNull(videoDecoder)
                decodeJob = launch(Dispatchers.IO) { decoder.start() }
                restoreVideoIfReady()
                if (!isConnected.value) return@launch

                if (sess.audioStream != null && info.audioCodec != 0) {
                    android.util.Log.i("StreamActivity", "Starting audio (USB): codec=0x${info.audioCodec.toString(16)}")
                    val player = AudioPlayer(sess.audioStream, info.audioCodec).also { it.paused = !streamVisible }
                    audioPlayer = player
                    audioJob = launch(Dispatchers.IO) { player.start() }
                } else {
                    android.util.Log.w("StreamActivity", "Audio skipped: stream=${sess.audioStream != null} codec=0x${info.audioCodec.toString(16)}")
                }

            } catch (e: Exception) {
                if (e is CancellationException) throw e
                android.util.Log.e("StreamActivity", "USB connection failed", e)
                errorText.value   = e.message ?: "USB connection error"
                statusText.value  = "Failed"
                isConnected.value = false
                updatePictureInPictureParams()
            }
        }
    }

    private fun restoreVideoIfReady() {
        if (!streamVisible || !isConnected.value) return
        val target = surface?.takeIf { it.isValid } ?: return
        val decoder = videoDecoder ?: return
        try {
            if (decoder.restartCodec(target)) {
                val sender = controlSender
                lifecycleScope.launch(Dispatchers.IO) { sender?.sendResetVideo() }
            }
            updatePictureInPictureParams()
        } catch (e: Exception) {
            android.util.Log.e("StreamActivity", "Unable to restore video", e)
            errorText.value = "Unable to restore video: ${e.message ?: "decoder error"}"
            statusText.value = "Failed"
            isConnected.value = false
            disconnectAll()
        }
    }

    private fun disconnectAll() {
        isConnected.value = false
        updatePictureInPictureParams()
        connectionJob?.cancel()
        connectionJob = null
        decodeJob?.cancel()
        audioJob?.cancel()
        videoDecoder?.stop()
        audioPlayer?.stop()
        session?.close()
        adbConn?.close()
        adbConn    = null
        session    = null
        videoDecoder  = null
        audioPlayer   = null
        controlSender = null
    }

    private fun supportsPictureInPicture() =
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun canEnterPictureInPicture() =
        streamVisible && isConnected.value && surface?.isValid == true && !isFinishing && !isDestroyed

    private fun pictureInPictureParams(): PictureInPictureParams {
        val ratio = Rational((videoAspectRatio.floatValue * 10_000).roundToInt(), 10_000)
            .coerceIn(Rational(100, 239), Rational(239, 100))
        return PictureInPictureParams.Builder().apply {
            setAspectRatio(ratio)
            videoBounds?.takeUnless { it.isEmpty }?.let { setSourceRectHint(it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setAutoEnterEnabled(canEnterPictureInPicture())
                setSeamlessResizeEnabled(true)
            }
        }.build()
    }

    private fun updatePictureInPictureParams() {
        if (!supportsPictureInPicture() || isFinishing || isDestroyed) return
        runCatching { setPictureInPictureParams(pictureInPictureParams()) }
            .onFailure { android.util.Log.w("StreamActivity", "Unable to update picture-in-picture", it) }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Android 12+ handles Home gestures via auto-enter; older versions need an explicit request.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && supportsPictureInPicture() &&
            canEnterPictureInPicture() && !isInPictureInPictureMode) {
            runCatching { enterPictureInPictureMode(pictureInPictureParams()) }
                .onFailure { android.util.Log.w("StreamActivity", "Picture-in-picture is unavailable", it) }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pictureInPicture.value = isInPictureInPictureMode
        if (streamVisible) {
            restoreVideoIfReady()
            audioPlayer?.resumeAudio()
        }
    }

    override fun onStart() {
        super.onStart()
        streamVisible = true
        restoreVideoIfReady()
        audioPlayer?.resumeAudio()
    }

    override fun onStop() {
        // PiP pauses the activity but leaves it visible, so playback must stop here, not in onPause.
        streamVisible = false
        videoDecoder?.releaseCodec()
        audioPlayer?.pauseAudio()
        updatePictureInPictureParams()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // Android may retain the surface across a pause, so surfaceCreated is not sufficient.
        restoreVideoIfReady()
        audioPlayer?.resumeAudio()
    }

    override fun onDestroy() {
        super.onDestroy()
        disconnectAll()
    }
}

// ─── Composable UI ─────────────────────────────────────────────────────────────

@Composable
private fun StreamScreen(
    statusText: String,
    errorText: String?,
    isConnected: Boolean,
    videoAspectRatio: Float,
    pictureInPicture: Boolean,
    onVideoBoundsChanged: (Rect) -> Unit,
    onSurfaceReady:     (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onTouchEvent:  (MotionEvent, Int, Int) -> Unit,
    onScrollEvent: (MotionEvent, Int, Int) -> Unit,
    onDisconnect: () -> Unit,
) {
    var controlsVisible by remember { mutableStateOf(false) }
    // Relative coordinates keep the button within bounds after rotation or window resizing.
    var controlsButtonPosition by remember { mutableStateOf(Offset(1f, 0f)) }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val compactControls = maxWidth < 480.dp
        val videoModifier = if (maxWidth / maxHeight > videoAspectRatio) {
            Modifier.fillMaxHeight().aspectRatio(videoAspectRatio)
        } else {
            Modifier.fillMaxWidth().aspectRatio(videoAspectRatio)
        }
        AndroidView(
            modifier = videoModifier.align(Alignment.Center).onGloballyPositioned { coordinates ->
                val bounds = coordinates.boundsInWindow()
                onVideoBoundsChanged(Rect(
                    bounds.left.roundToInt(), bounds.top.roundToInt(),
                    bounds.right.roundToInt(), bounds.bottom.roundToInt(),
                ))
            },
            factory  = { ctx ->
                SurfaceView(ctx).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)

                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(h: SurfaceHolder) =
                            onSurfaceReady(h.surface)
                        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) = Unit
                        override fun surfaceDestroyed(h: SurfaceHolder) =
                            onSurfaceDestroyed()
                    })

                    setOnTouchListener { v, ev ->
                        when (ev.action) {
                            MotionEvent.ACTION_SCROLL -> onScrollEvent(ev, v.width, v.height)
                            else                     -> onTouchEvent(ev,  v.width, v.height)
                        }
                        true
                    }
                }
            },
        )

        if (!isConnected) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
                    Column(
                        modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth()
                            .verticalScroll(rememberScrollState()).padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        ConsoleSectionLabel("REMOTE DISPLAY / SESSION")
                        if (errorText != null) {
                            ConsoleEmptyState("disconnect", "Unable to start stream",
                                "Check the device connection and try again.")
                            ConsoleNotice(errorText, isError = true)
                        } else {
                            ConsoleEmptyState("screen", "Preparing your display",
                                "Video, audio and touch controls will be available once the session connects.")
                            CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
                            Text(statusText, style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        OutlinedButton(onClick = onDisconnect) {
                            SvgIcon("arrow-left", null)
                            Spacer(Modifier.width(8.dp))
                            Text(if (errorText != null) "Back to devices" else "Cancel connection")
                        }
                    }
                }
            }
        }

        if (isConnected && !pictureInPicture) {
            if (controlsVisible) {
                Surface(
                    modifier = Modifier.align(Alignment.TopCenter).safeDrawingPadding()
                        .padding(12.dp).widthIn(max = 800.dp).fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Row(
                        Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SvgIcon("screen", null, tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            ConsoleSectionLabel("LIVE SESSION")
                            Text(statusText, style = MaterialTheme.typography.bodySmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (compactControls) {
                            IconButton(onClick = onDisconnect) {
                                SvgIcon("disconnect", "Disconnect stream", tint = MaterialTheme.colorScheme.error)
                            }
                        } else {
                            TextButton(onClick = onDisconnect) {
                                SvgIcon("disconnect", null)
                                Spacer(Modifier.width(8.dp))
                                Text("Disconnect")
                            }
                        }
                        IconButton(onClick = { controlsVisible = false }) {
                            SvgIcon("close", "Hide stream controls")
                        }
                    }
                }
            } else {
                BoxWithConstraints(
                    modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp),
                    contentAlignment = AbsoluteAlignment.TopLeft,
                ) {
                    val density = LocalDensity.current
                    val buttonSize = 48.dp
                    val maxDragX = with(density) { (maxWidth - buttonSize).coerceAtLeast(0.dp).toPx() }
                    val maxDragY = with(density) { (maxHeight - buttonSize).coerceAtLeast(0.dp).toPx() }
                    FilledIconButton(
                        onClick = { controlsVisible = true },
                        modifier = Modifier
                            .absoluteOffset {
                                IntOffset(
                                    (controlsButtonPosition.x * maxDragX).roundToInt(),
                                    (controlsButtonPosition.y * maxDragY).roundToInt(),
                                )
                            }
                            .size(buttonSize)
                            .pointerInput(maxDragX, maxDragY) {
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    controlsButtonPosition = Offset(
                                        if (maxDragX > 0f) {
                                            (controlsButtonPosition.x + dragAmount.x / maxDragX).coerceIn(0f, 1f)
                                        } else controlsButtonPosition.x,
                                        if (maxDragY > 0f) {
                                            (controlsButtonPosition.y + dragAmount.y / maxDragY).coerceIn(0f, 1f)
                                        } else controlsButtonPosition.y,
                                    )
                                }
                            },
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                            contentColor = MaterialTheme.colorScheme.primary,
                        ),
                    ) {
                        SvgIcon("settings", "Show stream controls; drag to move")
                    }
                }
            }
        }
    }
}
