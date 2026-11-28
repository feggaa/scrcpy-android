package tech.devline.scropy_ui.terminal

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import org.json.JSONTokener
import tech.devline.scropy_ui.adb.AdbConnection
import tech.devline.scropy_ui.adb.AdbPtySession
import java.io.ByteArrayInputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class TerminalWorkspace(private val context: Context, connection: AdbConnection) {
    companion object {
        private const val ORIGIN = "https://appassets.androidplatform.net"
        private const val PAGE = "$ORIGIN/assets/terminal/index.html"
        private const val MAX_PASTE_CHARS = 16_384
        private const val STARTUP_TIMEOUT_MS = 30_000L
        private val ASSETS = setOf(
            "/assets/terminal/index.html", "/assets/terminal/terminal.css", "/assets/terminal/terminal.js",
            "/assets/terminal/vendor/xterm.js", "/assets/terminal/vendor/xterm.css",
            "/assets/terminal/vendor/addon-fit.js",
        )
    }

    var status by mutableStateOf("Starting interactive shell…")
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var running by mutableStateOf(false)
        private set
    var columns by mutableIntStateOf(80)
        private set
    var rows by mutableIntStateOf(24)
        private set
    var fontSize by mutableIntStateOf(14)
        private set
    var pendingPaste by mutableStateOf<String?>(null)
        private set
    var rendererAvailable by mutableStateOf(true)
        private set

    private val handler = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private val outputStopped = AtomicBoolean(false)
    private val drainScheduled = AtomicBoolean(false)
    private val output = ArrayBlockingQueue<ByteArray>(64)
    private var pageLoaded = false
    private var pageReady = false
    private var outputId = 0
    private var awaitingAck: Int? = null
    private var viewDestroyed = false
    private val startupTimeout = Runnable {
        if (!closed.get() && !running && error == null) {
            fail(if (pageReady) {
                "The remote shell did not become ready. Reconnect the workspace to try again."
            } else {
                "The terminal page did not become ready. Reconnect the workspace to try again."
            })
        }
    }
    private val shell = AdbPtySession(
        connection = connection,
        onOutput = ::enqueueOutput,
        onExit = { code -> handler.post {
            handler.removeCallbacks(startupTimeout)
            if (!closed.get() && error == null) {
                running = false
                status = if (code == null) "Shell closed" else "Shell exited ($code)"
                javascript("setInputEnabled(false)")
            }
        } },
        onError = ::fail,
        onReady = { handler.post {
            handler.removeCallbacks(startupTimeout)
            if (!closed.get() && error == null) {
                running = true
                status = "Interactive PTY"
                javascript("setInputEnabled(true)")
            }
        } },
    )
    val view: WebView? = try {
        createWebView()
    } catch (exception: Exception) {
        error = "Android System WebView is unavailable. Enable or update it to use the terminal."
        rendererAvailable = false
        null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView? {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            error = "Update Android System WebView to use the interactive terminal."
            rendererAvailable = false
            return null
        }
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
            .build()
        return WebView(context).apply {
            // WRAP_CONTENT makes WebView resolve the terminal's percentage height to zero.
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(Color.rgb(11, 17, 24))
            isFocusableInTouchMode = true
            settings.apply {
                javaScriptEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true
                domStorageEnabled = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                setSupportMultipleWindows(false)
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    val uri = request.url
                    if (request.method == "GET" && uri.scheme == "https" &&
                        uri.host == "appassets.androidplatform.net" && uri.port == -1 && uri.path in ASSETS) {
                        loader.shouldInterceptRequest(uri)?.let { return it }
                    }
                    return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                        emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame || request.url.path in ASSETS) {
                        fail("The offline terminal page could not load. Reopen the workspace to try again.")
                    }
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                    if (request.isForMainFrame || request.url.path in ASSETS) {
                        fail("An offline terminal resource failed to load (${response.statusCode}). Reopen the workspace to try again.")
                    }
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    rendererAvailable = false
                    fail("The terminal renderer stopped. Reconnect the workspace to start a new shell.")
                    destroyView(view)
                    return true
                }
            }
            WebViewCompat.addWebMessageListener(this, "ScropyTerminal", setOf(ORIGIN)) { _, message, origin, mainFrame, _ ->
                if (mainFrame && origin.toString().trimEnd('/') == ORIGIN && !closed.get()) {
                    val data = message.data
                    if (data != null && data.length <= 262_144) {
                        handler.post { receiveMessage(data) }
                    }
                }
            }
        }
    }

    fun attach(): WebView? = view?.takeIf { rendererAvailable && !closed.get() }?.also { webView ->
        (webView.parent as? ViewGroup)?.removeView(webView)
        if (!pageLoaded) {
            pageLoaded = true
            handler.postDelayed(startupTimeout, STARTUP_TIMEOUT_MS)
            webView.loadUrl(PAGE)
        } else {
            javascript("fit()")
        }
    }

    fun detach() {
        if (closed.get() || !rendererAvailable) return
        javascript("blur()")
        view?.let {
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(it.windowToken, 0)
            it.clearFocus()
        }
    }

    private fun receiveMessage(raw: String) {
        if (closed.get() || error != null) return
        val message = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (message.optString("type")) {
            "ready", "resize" -> {
                val cols = message.optInt("columns")
                val lines = message.optInt("rows")
                if (cols !in 2..1000 || lines !in 1..500) return
                columns = cols
                rows = lines
                if (!pageReady && message.optString("type") == "ready") {
                    pageReady = true
                    status = "Opening remote shell…"
                    shell.start(cols, lines)
                    javascript("fontSize($fontSize)")
                } else if (pageReady) {
                    shell.resize(cols, lines)
                }
            }
            "input", "binary" -> if (running) {
                val data = message.optString("data")
                if (data.length > 32_768) return
                shell.write(if (message.optString("type") == "binary") {
                    ByteArray(data.length) { data[it].code.toByte() }
                } else data.toByteArray(Charsets.UTF_8))
            }
            "ack" -> if (message.optInt("id", -1) == awaitingAck) {
                awaitingAck = null
                drainOutput()
            }
            "copy" -> copySelection()
            "paste" -> requestPaste()
            "error" -> fail("The terminal renderer could not initialize. Update Android System WebView and reconnect.")
        }
    }

    // One acknowledged xterm write at a time bounds both native and JavaScript output buffering.
    private fun enqueueOutput(bytes: ByteArray) {
        try {
            val owned = bytes.copyOf()
            while (!closed.get() && !outputStopped.get()) {
                if (output.offer(owned, 100, TimeUnit.MILLISECONDS)) {
                    scheduleDrain()
                    return
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun scheduleDrain() {
        if (!closed.get() && drainScheduled.compareAndSet(false, true)) {
            handler.post {
                drainScheduled.set(false)
                drainOutput()
            }
        }
    }

    private fun drainOutput() {
        if (closed.get() || !rendererAvailable || !pageReady || awaitingAck != null) return
        val bytes = output.poll() ?: return
        val id = ++outputId
        awaitingAck = id
        val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
        javascript("write(${JSONObject.quote(encoded)}, $id)")
    }

    private fun javascript(call: String) {
        if (!closed.get() && rendererAvailable && pageReady) {
            runCatching {
                view?.evaluateJavascript("window.scropyTerminal && window.scropyTerminal.$call;", null)
            }.onFailure {
                fail("The terminal renderer is unavailable. Reconnect the workspace to try again.")
            }
        }
    }

    private fun fail(message: String) {
        handler.post {
            if (!closed.get() && error == null) {
                handler.removeCallbacks(startupTimeout)
                error = message
                running = false
                status = "Session unavailable"
                outputStopped.set(true)
                shell.close()
                javascript("setInputEnabled(false)")
            }
        }
    }

    fun key(sequence: String) {
        if (running) javascript("key(${JSONObject.quote(sequence)})")
    }

    fun arrow(direction: String) {
        if (running && direction in setOf("A", "B", "C", "D", "H", "F")) javascript("arrow(${JSONObject.quote(direction)})")
    }

    fun selectAll() = javascript("selectAll()")

    fun clearScrollback() = javascript("clear()")

    fun changeFontSize(delta: Int) {
        fontSize = (fontSize + delta).coerceIn(10, 26)
        javascript("fontSize($fontSize)")
    }

    fun showKeyboard() {
        if (closed.get() || !rendererAvailable || !running) return
        view?.requestFocus()
        javascript("focus()")
        view?.postDelayed({
            if (!closed.get() && rendererAvailable) {
                (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
            }
        }, 100)
    }

    fun copySelection() {
        if (!pageReady || closed.get() || !rendererAvailable) return
        view?.evaluateJavascript("window.scropyTerminal.selection()") { result ->
            if (closed.get()) return@evaluateJavascript
            val text = runCatching { JSONTokener(result).nextValue() as? String }.getOrNull().orEmpty()
            if (text.isEmpty()) {
                Toast.makeText(context, "Select terminal text to copy", Toast.LENGTH_SHORT).show()
            } else {
                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("Terminal selection", text))
            }
        }
    }

    fun requestPaste() {
        if (!running) return
        val text = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        when {
            text.isEmpty() -> Toast.makeText(context, "Clipboard has no text", Toast.LENGTH_SHORT).show()
            text.length > MAX_PASTE_CHARS -> Toast.makeText(context, "Paste up to $MAX_PASTE_CHARS characters at a time", Toast.LENGTH_LONG).show()
            else -> pendingPaste = text
        }
    }

    fun confirmPaste() {
        pendingPaste?.let { if (running) javascript("paste(${JSONObject.quote(it)})") }
        pendingPaste = null
    }

    fun cancelPaste() { pendingPaste = null }

    private fun destroyView(webView: WebView) {
        if (viewDestroyed) return
        viewDestroyed = true
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.stopLoading()
        WebViewCompat.removeWebMessageListener(webView, "ScropyTerminal")
        webView.destroy()
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        shell.close()
        output.clear()
        handler.removeCallbacksAndMessages(null)
        view?.let(::destroyView)
    }
}
