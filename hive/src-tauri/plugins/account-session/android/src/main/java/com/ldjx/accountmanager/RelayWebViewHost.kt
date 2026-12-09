package com.ldjx.accountmanager

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.tauri.plugin.Channel
import app.tauri.plugin.JSObject
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** One relay turn request, built by Rust and delivered via the plugin. */
class RelayTurnRequest(
    val jobId: String,
    val providerId: String,
    val uuid: String,
    val startUrl: String,
    val allowedHosts: List<String>,
    val proxyUrl: String?,
    val timezoneInitScript: String?,
    val netHookJs: String,
    val sendJs: String,
    val pollJs: String,
    val timeoutMs: Long,
    val channel: Channel,
)

/**
 * Headless per-profile WebView host for group-chat web relay (gen-7).
 *
 * The desktop app runs group turns for web accounts in warm Tauri webviews;
 * on Android there is no second window, so this host drives a windowless
 * WebView bound to the account's AndroidX profile instead: it loads the
 * bound thread page, injects the net hook, runs the shared group send JS,
 * then polls with the shared group poll JS and streams progress back over
 * the turn channel. Exactly one relay runs at a time; Rust additionally
 * serializes and defers while the same profile is open in the foreground.
 *
 * Everything here runs on the main thread.
 */
object RelayWebViewHost {
    private const val TAG = "RelayWebViewHost"
    private const val POLL_INTERVAL_MS = 450L
    private const val SEND_RETRY_INTERVAL_MS = 700L
    private const val MAX_SEND_ATTEMPTS = 30
    private const val MAX_POLL_MISSES = 12

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var active: RelaySession? = null

    fun isBusy(): Boolean = active != null

    fun start(context: Context, request: RelayTurnRequest) {
        mainHandler.post {
            if (active != null) {
                sendFailed(request, "relay_busy")
                return@post
            }
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                sendFailed(request, "multi_profile_unsupported")
                return@post
            }
            if (AccountSessionCoordinator.isUuidActive(request.uuid) &&
                AccountSessionCoordinator.activityIfAlive() != null
            ) {
                // Same profile is on screen in the foreground activity; two
                // views on one profile/thread would corrupt each other.
                sendFailed(request, "profile_foreground")
                return@post
            }
            val session = RelaySession(context.applicationContext, request) {
                if (active === it) active = null
            }
            active = session
            session.begin()
        }
    }

    fun cancel(jobId: String) {
        mainHandler.post {
            val session = active ?: return@post
            if (session.request.jobId == jobId) {
                session.finish("error", "", "cancelled")
            }
        }
    }

    private fun sendFailed(request: RelayTurnRequest, error: String) {
        Log.i(TAG, "relay ${request.jobId} failed before start: $error")
        request.channel.send(JSObject().apply {
            put("kind", "failed")
            put("error", error)
        })
    }

    /** evaluateJavascript wraps string results in JSON quotes; unwrap them. */
    private fun unwrapEvalString(raw: String?): String? {
        if (raw.isNullOrEmpty() || raw == "null") return null
        if (!raw.startsWith("\"")) return raw
        return runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
    }

    private class RelaySession(
        private val appContext: Context,
        val request: RelayTurnRequest,
        private val onFinished: (RelaySession) -> Unit,
    ) {
        private var webView: WebView? = null
        private var finished = false
        private var pageFinished = false
        private var sendAttempts = 0
        private var pollMisses = 0
        private var lastProgressText = ""
        private var lastChoices: JSONArray? = null
        private var proxyApplied = false
        private val startedAt = SystemClock.elapsedRealtime()

        private val tick = object : Runnable {
            override fun run() {
                if (finished) return
                if (SystemClock.elapsedRealtime() - startedAt > request.timeoutMs) {
                    finish("error", lastProgressText, "relay_timeout")
                    return
                }
                pollOnce()
            }
        }

        @SuppressLint("SetJavaScriptEnabled")
        fun begin() {
            val wv = try {
                WebView(MutableContextWrapper(appContext))
            } catch (t: Throwable) {
                finish("error", "", "webview_create_failed: ${t.message}")
                return
            }
            webView = wv
            try {
                WebViewCompat.setProfile(wv, request.uuid)
                val actual = WebViewCompat.getProfile(wv).name
                if (actual != request.uuid) {
                    finish("error", "", "profile_mismatch")
                    return
                }
            } catch (t: Throwable) {
                finish("error", "", "profile_failed: ${t.message}")
                return
            }

            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = false
                useWideViewPort = true
                loadWithOverviewMode = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                val cleanUa = userAgentString
                    .replace("; wv)", ")")
                    .replace(Regex("""Version/\d+(?:\.\d+)*\s+"""), "")
                if (cleanUa != userAgentString) userAgentString = cleanUa
            }
            runCatching {
                WebViewCompat.getProfile(wv).cookieManager.setAcceptCookie(true)
                WebViewCompat.getProfile(wv).cookieManager.setAcceptThirdPartyCookies(wv, true)
            }

            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                // Net hook first so it wraps fetch/XHR before page scripts.
                for (script in listOf(request.netHookJs, request.timezoneInitScript, VISIBILITY_SHIM_JS)) {
                    if (!script.isNullOrBlank()) {
                        runCatching {
                            WebViewCompat.addDocumentStartJavaScript(wv, script, setOf("*"))
                        }
                    }
                }
            }

            wv.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    if (!request.isForMainFrame) return false
                    val uri = request.url ?: return true
                    if (uri.scheme == "about") return false
                    return !AccountSessionCoordinator.hostMatchesAllowed(uri, this@RelaySession.request.allowedHosts)
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                        view.evaluateJavascript(VISIBILITY_SHIM_JS, null)
                        request.timezoneInitScript?.takeIf { it.isNotBlank() }?.let {
                            view.evaluateJavascript(it, null)
                        }
                        if (request.netHookJs.isNotBlank()) {
                            view.evaluateJavascript(request.netHookJs, null)
                        }
                    }
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (finished || pageFinished) return
                    val uri = url?.let(Uri::parse)
                    if (!AccountSessionCoordinator.hostMatchesAllowed(uri, request.allowedHosts)) {
                        return
                    }
                    pageFinished = true
                    mainHandler.postDelayed({ trySend() }, 800L)
                }

                override fun onReceivedError(
                    view: WebView,
                    req: WebResourceRequest,
                    error: WebResourceError,
                ) {
                    if (req.isForMainFrame && !finished) {
                        finish("error", "", "page_error: ${error.description}")
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView,
                    detail: RenderProcessGoneDetail,
                ): Boolean {
                    finish("error", lastProgressText, "renderer_gone")
                    return true
                }
            }

            // A zero-sized WebView fails the send JS visibility heuristics
            // (getBoundingClientRect) and many SPAs never render their
            // message list; give it a real virtual viewport instead.
            val metrics = appContext.resources.displayMetrics
            val width = if (metrics.widthPixels > 0) metrics.widthPixels else 1080
            val height = if (metrics.heightPixels > 0) metrics.heightPixels else 1920
            wv.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.EXACTLY),
            )
            wv.layout(0, 0, width, height)
            wv.onResume()

            applyProxyIfNeeded {
                if (finished) return@applyProxyIfNeeded
                Log.i(TAG, "relay ${request.jobId} loading ${request.startUrl}")
                wv.loadUrl(request.startUrl)
                // Watchdog in case onPageFinished never arrives.
                mainHandler.postDelayed({
                    if (!finished && !pageFinished) {
                        finish("error", "", "page_load_timeout")
                    }
                }, 45_000L)
            }
        }

        private fun applyProxyIfNeeded(onReady: () -> Unit) {
            val cleaned = request.proxyUrl?.trim()?.trimEnd('/').orEmpty()
            if (cleaned.isEmpty() || !WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                onReady()
                return
            }
            val lower = cleaned.lowercase()
            val supported = lower.startsWith("http://") || lower.startsWith("https://") ||
                lower.startsWith("socks://") || lower.startsWith("socks4://") ||
                lower.startsWith("socks5://")
            if (!supported) {
                onReady()
                return
            }
            try {
                val cfg = ProxyConfig.Builder()
                    .addProxyRule(cleaned)
                    .addBypassRule("localhost")
                    .addBypassRule("127.0.0.1")
                    .addBypassRule("[::1]")
                    .build()
                proxyApplied = true
                ProxyController.getInstance().setProxyOverride(
                    cfg,
                    { r -> mainHandler.post(r) },
                    { onReady() },
                )
            } catch (_: Throwable) {
                proxyApplied = false
                onReady()
            }
        }

        private fun clearProxyIfApplied() {
            if (!proxyApplied || !WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                return
            }
            // The proxy override is process-wide: if a foreground account
            // session is open it may be relying on the same override — leave
            // it in place; that session manages the override lifecycle.
            if (AccountSessionCoordinator.currentActiveSpec() != null) {
                proxyApplied = false
                return
            }
            proxyApplied = false
            runCatching {
                ProxyController.getInstance().clearProxyOverride(
                    { r -> mainHandler.post(r) },
                    {},
                )
            }
        }

        private fun trySend() {
            if (finished) return
            val wv = webView ?: return finish("error", "", "webview_lost")
            sendAttempts += 1
            wv.evaluateJavascript(request.sendJs) { raw ->
                if (finished) return@evaluateJavascript
                val text = unwrapEvalString(raw)
                val obj = text?.let { runCatching { JSONObject(it) }.getOrNull() }
                if (obj == null) {
                    if (sendAttempts >= MAX_SEND_ATTEMPTS) {
                        finish("error", "", "send_script_no_result")
                    } else {
                        mainHandler.postDelayed({ trySend() }, SEND_RETRY_INTERVAL_MS)
                    }
                    return@evaluateJavascript
                }
                val ok = obj.optBoolean("ok", false)
                val status = obj.optString("status", "error")
                val error = obj.optString("error", "")
                when {
                    ok -> {
                        Log.i(TAG, "relay ${request.jobId} sent; polling")
                        mainHandler.postDelayed(tick, POLL_INTERVAL_MS)
                    }
                    status == "no_composer" && sendAttempts < MAX_SEND_ATTEMPTS -> {
                        mainHandler.postDelayed({ trySend() }, SEND_RETRY_INTERVAL_MS)
                    }
                    status == "logged_out" || status == "needs_auth" -> {
                        finish("needs_auth", "", error.ifEmpty { status })
                    }
                    status == "page_error" -> {
                        finish("error", "", error.ifEmpty { "page_error" })
                    }
                    else -> {
                        finish("error", "", error.ifEmpty { status })
                    }
                }
            }
        }

        private fun pollOnce() {
            if (finished) return
            val wv = webView ?: return finish("error", lastProgressText, "webview_lost")
            wv.evaluateJavascript(request.pollJs) { raw ->
                if (finished) return@evaluateJavascript
                val text = unwrapEvalString(raw)
                val obj = text?.let { runCatching { JSONObject(it) }.getOrNull() }
                if (obj == null) {
                    pollMisses += 1
                    if (pollMisses >= MAX_POLL_MISSES) {
                        finish("error", lastProgressText, "page_lost")
                        return@evaluateJavascript
                    }
                    mainHandler.postDelayed(tick, POLL_INTERVAL_MS)
                    return@evaluateJavascript
                }
                pollMisses = 0
                val state = obj.optString("state", "streaming")
                val isTransient = obj.optBoolean("transient", false)
                val replyText = obj.optString("text", "")
                val error = obj.optString("error", "")
                val choices = obj.optJSONArray("choices")
                if (choices != null) lastChoices = choices
                when (state) {
                    "done" -> finish("done", replyText.ifEmpty { lastProgressText }, "", lastChoices)
                    "needs_auth" -> finish(
                        "needs_auth",
                        replyText.ifEmpty { lastProgressText },
                        error.ifEmpty { "needs_auth" },
                    )
                    "error" -> finish("error", replyText.ifEmpty { lastProgressText }, error.ifEmpty { "poll_error" })
                    "stalled_retry" -> finish("stalled_retry", lastProgressText, error.ifEmpty { "stalled" })
                    "challenge" -> finish(
                        "challenge",
                        replyText.ifEmpty { lastProgressText },
                        error.ifEmpty { "challenge" },
                    )
                    else -> {
                        if (!isTransient && replyText.isNotEmpty() && replyText != lastProgressText) {
                            lastProgressText = replyText
                            request.channel.send(JSObject().apply {
                                put("kind", "progress")
                                put("state", "streaming")
                                put("text", replyText)
                                put("transient", false)
                                if (choices != null) put("choices", choices)
                            })
                        }
                        mainHandler.postDelayed(tick, POLL_INTERVAL_MS)
                    }
                }
            }
        }

        /** Terminal transition: emits exactly one final event, then cleans up. */
        fun finish(state: String, text: String, error: String, choices: JSONArray? = null) {
            if (finished) return
            finished = true
            mainHandler.removeCallbacks(tick)
            Log.i(TAG, "relay ${request.jobId} final state=$state textLen=${text.length} error=$error")
            request.channel.send(JSObject().apply {
                put("kind", "final")
                put("state", state)
                if (text.isNotEmpty()) put("text", text)
                if (choices != null) put("choices", choices)
                webView?.url?.takeIf { it.isNotEmpty() }?.let { put("finalUrl", it) }
                if (error.isNotEmpty()) put("error", error)
            })
            clearProxyIfApplied()
            val wv = webView
            webView = null
            if (wv != null) {
                runCatching { wv.stopLoading() }
                runCatching { wv.destroy() }
            }
            onFinished(this)
        }
        companion object {
            /**
             * Some chat SPAs gate rendering/timers on document visibility; a
             * windowless WebView reports "hidden". Present as visible/focused.
             */
            private const val VISIBILITY_SHIM_JS = """
                (() => {
                  try {
                    Object.defineProperty(document, 'visibilityState', { get: () => 'visible', configurable: true });
                    Object.defineProperty(document, 'hidden', { get: () => false, configurable: true });
                    if (document.hasFocus && !document.hasFocus()) {
                      document.hasFocus = () => true;
                    }
                  } catch (_) {}
                })();
            """
        }
    }
}
