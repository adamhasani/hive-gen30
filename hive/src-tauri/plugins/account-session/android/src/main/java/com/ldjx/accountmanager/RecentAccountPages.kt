package com.ldjx.accountmanager

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat

/**
 * Parked account pages.
 *
 * Gen-7 anti-reload foundation: the cache is deliberately generous (up to
 * [MAX_ACCOUNT_PAGES] pages, [IDLE_TIMEOUT_MS] idle) and memory pressure trims
 * it gradually instead of nuking everything — a parked page that gets evicted
 * is the main reason a web session "reloads from zero" for the user. Every
 * eviction is logged with a reason so on-device tests can attribute reloads.
 */
internal object RecentAccountPages : ComponentCallbacks2 {
    private const val TAG = "RecentAccountPages"
    private const val MAX_ACCOUNT_PAGES = 4
    private const val LOW_RAM_ACCOUNT_PAGES = 2
    private const val IDLE_TIMEOUT_MS = 12 * 60_000L
    private data class Entry(val view: WebView, val expiresAt: Long)

    private val pages = linkedMapOf<Pair<String, String>, Entry>()
    private val handler = Handler(Looper.getMainLooper())
    private val expire = Runnable { trim(pageLimit(), "idle-expired") }
    private var memoryManager: ActivityManager? = null

    private val parkedClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
            request.isForMainFrame

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) =
            discardView(view, "parked-page-navigated")

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            discardView(view, "renderer-gone")
            return true
        }
    }

    private fun memoryManager(context: Context): ActivityManager? {
        val app = context.applicationContext
        return memoryManager ?: app.getSystemService(ActivityManager::class.java).also {
            memoryManager = it
            app.registerComponentCallbacks(this)
        }
    }

    private fun isLowRam(context: Context): Boolean =
        memoryManager(context)?.isLowRamDevice == true

    /** True only while the system is actively signalling low memory right now. */
    private fun isMemoryCritical(context: Context): Boolean {
        val manager = memoryManager(context) ?: return false
        return ActivityManager.MemoryInfo().also(manager::getMemoryInfo).lowMemory
    }

    private fun pageLimit(context: Context? = null): Int {
        val ctx = context ?: return MAX_ACCOUNT_PAGES
        return if (isLowRam(ctx)) LOW_RAM_ACCOUNT_PAGES else MAX_ACCOUNT_PAGES
    }

    private fun isReusable(view: WebView, spec: AndroidAccountSessionSpec): Boolean {
        val uri = view.url?.let(Uri::parse) ?: return false
        val entryHost = Uri.parse(spec.entryUrl).host ?: return false
        return AccountSessionCoordinator.hostMatchesAllowed(uri, listOf(entryHost)) &&
            AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts) &&
            runCatching { WebViewCompat.getProfile(view).name == spec.uuid }.getOrDefault(false)
    }

    fun take(context: Context, spec: AndroidAccountSessionSpec): WebView? {
        // Reusing an already-parked page costs no extra memory, so a momentary
        // low-memory signal must not throw the cache away (the old trim(0)
        // here forced a cold loadUrl even when the page was sitting parked).
        trim(pageLimit(context), "take-overflow")
        val key = spec.providerId to spec.uuid
        val view = pages.remove(key)?.view
        trim(pageLimit(context) - 1, "take-overflow")
        if (view == null) {
            Log.i(TAG, "take miss ${spec.providerId}/${spec.uuid}")
            return null
        }
        if (spec.isColdStart) {
            Log.i(TAG, "evict $key reason=cold-start")
            view.destroy()
            return null
        }
        if (!isReusable(view, spec)) {
            Log.i(TAG, "evict $key reason=not-reusable url=${view.url}")
            view.destroy()
            return null
        }
        Log.i(TAG, "take hit $key url=${view.url}")
        return view
    }

    fun park(view: WebView, spec: AndroidAccountSessionSpec) {
        val key = spec.providerId to spec.uuid
        if (isMemoryCritical(view.context)) {
            // Genuinely no headroom: keep at most one other page, drop this one.
            trim(1, "memory-critical")
            Log.i(TAG, "evict $key reason=memory-critical-park")
            view.destroy()
            return
        }
        if (!isReusable(view, spec)) {
            Log.i(TAG, "evict $key reason=not-reusable-park url=${view.url}")
            view.destroy()
            return
        }
        view.webViewClient = parkedClient
        view.onPause()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            view.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
        }
        val context = view.context as MutableContextWrapper
        context.baseContext = context.applicationContext
        pages.remove(key)?.view?.let {
            Log.i(TAG, "evict $key reason=replaced")
            it.destroy()
        }
        pages[key] = Entry(view, SystemClock.elapsedRealtime() + IDLE_TIMEOUT_MS)
        Log.i(TAG, "park $key url=${view.url} size=${pages.size}")
        trim(pageLimit(view.context), "lru-overflow")
    }

    fun discardProfile(uuid: String) {
        pages.keys.filter { it.second == uuid }.forEach {
            Log.i(TAG, "evict $it reason=profile-deleted")
            pages.remove(it)?.view?.destroy()
        }
    }

    private fun discardView(view: WebView, reason: String) {
        val key = pages.entries.firstOrNull { it.value.view === view }?.key ?: return
        Log.i(TAG, "evict $key reason=$reason")
        pages.remove(key)
        view.destroy()
    }

    private fun trim(limit: Int, reason: String) {
        handler.removeCallbacks(expire)
        while (pages.isNotEmpty()) {
            val first = pages.entries.first()
            val remaining = first.value.expiresAt - SystemClock.elapsedRealtime()
            if (pages.size <= limit && remaining > 0) {
                handler.postDelayed(expire, remaining)
                return
            }
            val why = if (remaining <= 0) "idle-expired" else reason
            Log.i(TAG, "evict ${first.key} reason=$why size=${pages.size} limit=$limit")
            pages.remove(first.key)
            first.value.view.destroy()
        }
    }

    override fun onTrimMemory(level: Int) {
        // Gradual pressure response: never drop the whole cache for the mild
        // RUNNING_LOW signal (the old trim(0) here was a top reload cause).
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> trim(1, "trim-memory-complete")
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ->
                trim(2, "trim-memory-running-critical")
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ->
                trim(pageLimit(), "trim-memory-running-low")
        }
    }

    override fun onLowMemory() = trim(1, "low-memory")

    override fun onConfigurationChanged(newConfig: Configuration) {
        // A configuration change (rotation, theme, font scale, locale…) does
        // not invalidate parked pages. Only expired entries are collected.
        trim(pageLimit(), "config-change")
    }
}
