package mod.ldjx.accountmanager

import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

class MainActivity : TauriActivity() {

  // GEN-30: safe-area ground truth. The window is edge-to-edge and the
  // frontend compensates with --hive-safe-* CSS variables. CSS env()
  // alone is not a reliable source in Android WebView (it can report 0
  // even with a visible nav bar, which is how the account page's
  // Batal/Simpan footer ended up UNDER the phone's navigation bar and
  // its title under the status bar). So the native side measures the
  // real WindowInsets and publishes them to the page:
  //  - a tiny JS interface returns the current insets (dp) as JSON;
  //  - a document-start script (androidx.webkit) copies them into
  //    --hive-safe-top/right/bottom/left on <html> before first paint,
  //    on every load;
  //  - an insets listener pushes live updates (rotation, bar changes)
  //    into the already-loaded page via evaluateJavascript.
  // The CSS variables fall back to env(safe-area-inset-*) when no
  // native value has been set (desktop, older WebView).
  @Volatile
  private var hiveInsetDp = floatArrayOf(0f, 0f, 0f, 0f) // top, right, bottom, left

  private var hiveWebView: WebView? = null

  inner class HiveInsetsBridge {
    @JavascriptInterface
    fun getInsets(): String {
      val v = hiveInsetDp
      return "{\"t\":${v[0]},\"r\":${v[1]},\"b\":${v[2]},\"l\":${v[3]}}"
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
      updateHiveInsets(insets)
      // Not consumed: the WebView keeps its own inset handling; we only
      // observe and republish the values to the page.
      insets
    }
  }

  override fun onWebViewCreate(webView: WebView) {
    super.onWebViewCreate(webView)
    hiveWebView = webView
    webView.addJavascriptInterface(HiveInsetsBridge(), "HiveInsetsNative")
    if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
      WebViewCompat.addDocumentStartJavaScript(webView, HIVE_DOC_START_JS, setOf("*"))
    }
    window.decorView.requestApplyInsets()
    pushHiveInsets()
  }

  override fun onResume() {
    super.onResume()
    pushHiveInsets()
  }

  private fun updateHiveInsets(insets: WindowInsetsCompat) {
    val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
    val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
    val d = resources.displayMetrics.density
    if (d <= 0f) return
    val next = floatArrayOf(
      maxOf(bars.top, cut.top) / d,
      maxOf(bars.right, cut.right) / d,
      maxOf(bars.bottom, cut.bottom) / d,
      maxOf(bars.left, cut.left) / d
    )
    val changed = !next.contentEquals(hiveInsetDp)
    hiveInsetDp = next
    if (changed) pushHiveInsets()
  }

  private fun pushHiveInsets() {
    val webView = hiveWebView ?: return
    val v = hiveInsetDp
    if (v.all { it == 0f }) return
    val js = "(function(s){" +
      "s.setProperty('--hive-safe-top','${v[0]}px');" +
      "s.setProperty('--hive-safe-right','${v[1]}px');" +
      "s.setProperty('--hive-safe-bottom','${v[2]}px');" +
      "s.setProperty('--hive-safe-left','${v[3]}px');" +
      "})(document.documentElement.style)"
    webView.post { webView.evaluateJavascript(js, null) }
  }

  // gen-24.2: Tauri v2/Wry Android lifecycle fix. Exiting via Back destroys this
  // activity -> Rust.onWebviewDestroy() deletes the RustWebView, but the Linux
  // process stays alive; WryLifecycleObserver.onCreate (setup + "manager"
  // window) fires only once per process, so a relaunch in the zombie process
  // gets an activity with NO WebView -> permanent black screen. Killing the
  // process on a real destroy makes every relaunch start fresh.
  override fun onDestroy() {
    super.onDestroy()
    if (!isChangingConfigurations) {
      kotlin.system.exitProcess(0)
    }
  }

  companion object {
    // Runs before any page script on every load (top frame only): pull
    // the native insets into the CSS variables the whole UI consumes.
    // <html> may not exist yet at document start, so a failed first
    // attempt watches for it and retries on DOMContentLoaded; live
    // inset changes are covered separately by pushHiveInsets().
    private const val HIVE_DOC_START_JS: String =
      "(function(){" +
        "if (window !== window.top) return;" +
        "function apply(){" +
        "try {" +
        "if (!document.documentElement) return false;" +
        "var raw = window.HiveInsetsNative && window.HiveInsetsNative.getInsets();" +
        "if (!raw) return false;" +
        "var v = JSON.parse(raw);" +
        "var s = document.documentElement.style;" +
        "s.setProperty('--hive-safe-top', v.t + 'px');" +
        "s.setProperty('--hive-safe-right', v.r + 'px');" +
        "s.setProperty('--hive-safe-bottom', v.b + 'px');" +
        "s.setProperty('--hive-safe-left', v.l + 'px');" +
        "return true;" +
        "} catch (e) { return false; }" +
        "}" +
        "if (!apply()) {" +
        "var mo = new MutationObserver(function(){ if (apply()) mo.disconnect(); });" +
        "mo.observe(document, { childList: true });" +
        "document.addEventListener('DOMContentLoaded', apply);" +
        "}" +
        "})();"
  }
}
