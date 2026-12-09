package com.ldjx.accountmanager

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.provider.MediaStore
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.ContextMenu
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.webkit.ProxyConfig
import androidx.webkit.WebSettingsCompat
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class AccountWebActivity : AppCompatActivity() {

    private lateinit var headerTitleView: TextView
    private lateinit var headerSubView: TextView
    private lateinit var backBtn: Button
    private lateinit var refreshBtn: Button
    // gen18: Telegram-style ⋮ overflow buttons — one in the main web
    // stage bar, one in the bound (OAuth) popup header.
    private lateinit var overflowBtn: Button
    private lateinit var popupOverflowBtn: Button
    // gen12: native voice-input button in the web stage top bar.
    private lateinit var voiceBtn: Button
    private var webRecognizer: SpeechRecognizer? = null
    private var webVoiceDialog: AlertDialog? = null
    private lateinit var closePopupBtn: Button
    private lateinit var mainWebContainer: FrameLayout
    private lateinit var loadingView: ProgressBar
    private lateinit var popupOverlayRoot: LinearLayout
    private lateinit var popupDomainLabel: TextView
    private lateinit var popupWebContainer: FrameLayout
    private lateinit var downloadBannerRoot: LinearLayout
    private lateinit var downloadBannerText: TextView
    private lateinit var downloadOpenBtn: Button
    private lateinit var downloadDirBtn: Button
    private lateinit var fullscreenContainer: FrameLayout
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var currentSpec: AndroidAccountSessionSpec? = null
    private var mainWebView: WebView? = null
    private var committedAuthority: String? = null
    private var popupWebView: WebView? = null
    private var mainInputEnabled: Boolean = false
    private var popupInputEnabled: Boolean = false
    // gen8.1: true while the popup is running an OAuth round-trip — the
    // flow leaves the account site (github.com etc.) and comes back, so
    // off-host popup navigations must be allowed while it is set.
    private var popupOAuthFlow: Boolean = false
    // gen8.1: long-press context-menu target captured at menu creation.
    private var contextMenuTargetUrl: String? = null
    private var contextMenuFromPopup: Boolean = false
    private var closingFromManager: Boolean = false
    private var capturedIdentityHint: String? = null
    private var pendingFilePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var pendingWebPermissionAllowedResources: Array<String>? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private var identityProbeRunnable: Runnable? = null
    private var probeAwaitingConfirm: Boolean = false
    // gen11: web watcher state (see WEB_WATCH_INIT_SCRIPT). Phase:
    // 0 = idle, 1 = generating, 2 = settling (stop control gone, waiting
    // for the assistant text to stay stable before firing "finished").
    private var webWatchRunnable: Runnable? = null
    private var webWatchPhase: Int = 0
    private var webWatchSettleLen: Int = -1
    private var webWatchSettleSinceMs: Long = 0L
    private var webWatchGenStartMs: Long = 0L
    // gen20 approval-signal state (see handleWebWatchRead): the signal
    // must be present with the SAME fingerprint for
    // WEB_WATCH_APPROVAL_STREAK consecutive polls before it is emitted
    // (once per fingerprint — no periodic re-notify), and absent for
    // the same streak before a "cleared" event is emitted.
    private var webWatchApprovalPresentSig: String? = null
    private var webWatchApprovalPresentStreak: Int = 0
    private var webWatchApprovalAbsentStreak: Int = 0
    private var webWatchApprovalEmittedSig: String? = null
    // gen27: while a prompt persists, its event is re-emitted every
    // WEB_WATCH_APPROVAL_RECONFIRM_MS with reconfirm=true — the
    // frontend's live registry entry carries a freshness TTL, so a
    // prompt that is genuinely still up stays confirmed, and one
    // whose watcher died (page parked / activity destroyed) expires
    // on its own instead of haunting the room.
    private var webWatchApprovalLastEmitMs: Long = 0L
    private var webWatchApprovalClearSent: Boolean = false
    private var webWatchKeepAlivePaused: Boolean = false
    private val downloadExecutor = Executors.newSingleThreadExecutor()
    private val activeSessionGeneration = AtomicLong(1L)
    private val blobLock = Any()
    private val pendingBlobTokens = HashMap<String, BlobInitMeta>()
    private val activeBlobSessions = HashMap<String, BlobTransferSession>()
    private val blobBridge = AndroidBlobDownloadBridge()
    // gen28: in-frame auto capture state, keyed by blob URL.
    // status: 0 = streaming, 1 = saved, 2 = failed.
    private data class BlobAutoState(
        val token: String,
        val startedAtMs: Long,
        var status: Int,
    )

    private val blobAutoTransfers = HashMap<String, BlobAutoState>()
    // gen28: the last failed download, re-runnable from the banner's
    // retry button. Captured by handleDownloadRequest (and by the blob
    // bridge for frame-captured transfers).
    private data class PendingDownloadRequest(
        val spec: AndroidAccountSessionSpec,
        val url: String,
        val userAgent: String?,
        val contentDisposition: String?,
        val mimeType: String?,
        val isPopup: Boolean,
    )

    @Volatile
    private var lastFailedDownload: PendingDownloadRequest? = null
    private lateinit var downloadRetryBtn: Button
    private var downloadBannerHideRunnable: Runnable? = null
    private var lastDownloadedUri: Uri? = null
    private var lastDownloadedMime: String = "*/*"
    private var lastDownloadedFallbackDir: File? = null
    private var proxyOverrideApplied: Boolean = false

    private data class BlobInitMeta(
        val generation: Long,
        val defaultName: String,
        val fallbackMime: String,
    )

    private data class BlobTransferSession(
        val token: String,
        val generation: Long,
        val defaultName: String,
        val tempFile: File,
        val stream: FileOutputStream,
        var mimeType: String,
        var hintName: String,
        var totalBytes: Long = 0L,
        val sourceUrl: String = "",
    )

    private data class SavedDownloadResult(
        val filename: String,
        val mimeType: String,
        val openUri: Uri?,
        val publicDownloads: Boolean,
        val fallbackDir: File?,
    )

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingFilePathCallback ?: return@registerForActivityResult
        pendingFilePathCallback = null
        if (result.resultCode != RESULT_OK) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }
        val data = result.data
        val clip = data?.clipData
        val uris = if (clip != null && clip.itemCount > 0) {
            Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
        } else {
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, data)
        }
        callback.onReceiveValue(uris)
    }

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val req = pendingWebPermissionRequest ?: return@registerForActivityResult
        val targetResources = pendingWebPermissionAllowedResources ?: emptyArray()
        pendingWebPermissionRequest = null
        pendingWebPermissionAllowedResources = null
        val granted = targetResources.filter { res ->
            when (res) {
                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> true
                PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                else -> false
            }
        }.toTypedArray()
        if (granted.isNotEmpty()) {
            runCatching { req.grant(granted) }.onFailure { runCatching { req.deny() } }
        } else {
            runCatching { req.deny() }
        }
    }

    // gen12: RECORD_AUDIO gate for the native voice-input button.
    private val voicePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startWebDictation()
        } else {
            Toast.makeText(
                this,
                AccountSessionLanguage.text("需要麦克风权限才能语音输入", "Microphone permission is needed for voice input"),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    companion object {
        // gen8.1: long-press context-menu item ids.
        private const val CTX_MENU_OPEN_EXTERNAL = 0x6d01
        private const val CTX_MENU_COPY_LINK = 0x6d02
        private const val CTX_MENU_SAVE_IMAGE = 0x6d03
        // gen18: web-stage ⋮ overflow-menu item ids.
        private const val OVERFLOW_MENU_COPY_LINK = 0x6d11
        private const val OVERFLOW_MENU_OPEN_BROWSER = 0x6d12
        // gen8-A1: keep a registry of every Blob minted via
        // URL.createObjectURL so the native blob-download script can read
        // the bytes directly. The old path re-fetched the blob: URL from
        // page JS, which fails ("Failed to fetch") for blobs created in
        // another frame or an opaque context. Also captures the file name
        // of <a download> clicks (same flag the quota hook uses).
        private const val DOWNLOAD_HOOK_INIT_SCRIPT = """
            (() => {
              try {
                if (!window.__maamBlobRegistryHooked) {
                  window.__maamBlobRegistryHooked = true;
                  window.__maamBlobRegistry = window.__maamBlobRegistry || {};
                  window.__maamBlobDelayedRevoke = window.__maamBlobDelayedRevoke || {};
                  const origCreate = URL.createObjectURL.bind(URL);
                  const origRevoke = URL.revokeObjectURL.bind(URL);
                  URL.createObjectURL = function (obj) {
                    const url = origCreate(obj);
                    try { if (obj instanceof Blob) window.__maamBlobRegistry[url] = obj; } catch (e) {}
                    return url;
                  };
                  // gen28: download helpers routinely revoke the blob
                  // URL the instant the click lands; the native side
                  // reads the registry a beat later and found neither
                  // the entry nor a live URL left ("Failed to fetch").
                  // Hold the Blob object and postpone the real revoke.
                  URL.revokeObjectURL = function (url) {
                    try {
                      const held = window.__maamBlobDelayedRevoke;
                      if (held[url]) return;
                      held[url] = setTimeout(function () {
                        try { delete window.__maamBlobRegistry[url]; } catch (e) {}
                        try { delete held[url]; } catch (e) {}
                        try { origRevoke(url); } catch (e) {}
                      }, 60000);
                      return;
                    } catch (e) {}
                    return origRevoke(url);
                  };
                }
                if (!window.__maamDownloadNameHooked) {
                  window.__maamDownloadNameHooked = true;
                  document.addEventListener('click', function (ev) {
                    try {
                      let el = ev.target;
                      while (el && !(el.tagName === 'A' && el.getAttribute('download') !== null)) el = el.parentElement;
                      if (el) {
                        const name = el.getAttribute('download') || '';
                        const href = el.href || '';
                        if (name || href) window.__maamLastDownload = { name: name, url: href, ts: Date.now() };
                      }
                    } catch (e) {}
                  }, true);
                }
                // gen28: in-frame auto capture. The blob registry is
                // per-frame: a blob minted inside a sandboxed
                // (opaque-origin) iframe is invisible to the main frame,
                // and fetching its blob:null URL from the main frame
                // rejects with "Failed to fetch" — the exact failure
                // Adam kept hitting on muse.ai images (fixture-proven,
                // preview/gen28/download_fixtures.js). The frame that
                // OWNS the blob can read it, so the capture starts
                // here, in this frame, at click time — before the page
                // can revoke — and streams the bytes over the native
                // bridge. The native side dedupes against the
                // DownloadListener firing for the same click.
                if (!window.__maamDownloadAutoHooked) {
                  window.__maamDownloadAutoHooked = true;
                  window.__maamAutoDl = window.__maamAutoDl || {};
                  document.addEventListener('click', function (ev) {
                    try {
                      let el = ev.target;
                      while (el && el.tagName !== 'A') el = el.parentElement;
                      if (!el) return;
                      const href = el.href || '';
                      if (!href || href.indexOf('blob:') !== 0) return;
                      const bridge = window.__maamAndroidDownload;
                      if (!bridge) return;
                      const now = Date.now();
                      if (window.__maamAutoDl[href] && now - window.__maamAutoDl[href] < 20000) return;
                      window.__maamAutoDl[href] = now;
                      const dlName = (el.getAttribute('download') || '').trim();
                      const token = 'auto-' + now.toString(36) + '-' + Math.floor(Math.random() * 1e9).toString(36);
                      // Synchronous mark BEFORE the browser hands the
                      // same URL to the native DownloadListener.
                      try { bridge.markBlobAutoTransfer(href, token); } catch (e) { return; }
                      (async () => {
                        try {
                          let blob = null;
                          try {
                            const reg = window.__maamBlobRegistry;
                            if (reg && reg[href] instanceof Blob) blob = reg[href];
                          } catch (_) {}
                          if (!blob) {
                            const res = await fetch(href);
                            if (!res.ok) throw new Error('http');
                            blob = await res.blob();
                          }
                          bridge.beginBlobDownload(token, dlName, blob.type || '', href);
                          const chunkSize = 384 * 1024;
                          let offset = 0;
                          while (offset < blob.size) {
                            const slice = blob.slice(offset, offset + chunkSize);
                            const buf = await slice.arrayBuffer();
                            const bytes = new Uint8Array(buf);
                            let binary = '';
                            const step = 0x8000;
                            for (let i = 0; i < bytes.length; i += step) {
                              binary += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
                            }
                            bridge.appendBlobChunk(token, btoa(binary));
                            offset += chunkSize;
                          }
                          bridge.finishBlobDownload(token, false);
                        } catch (e) {
                          try { bridge.failBlobDownload(token, 'blob_read_failed', false); } catch (_) {}
                        }
                      })();
                    } catch (e) {}
                  }, true);
                }
              } catch (e) {}
            })();
        """

        // gen8-A6: in chat composers on the known chat sites, Enter inserts
        // a newline instead of sending (WhatsApp behaviour — sending stays
        // on the site's own send button). Shift+Enter, IME composition and
        // autocomplete/menu navigation are left untouched.
        private const val ENTER_NEWLINE_INIT_SCRIPT = """
            (() => {
              try {
                const hosts = ['muse.ai', 'chat.deepseek.com', 'chatgpt.com', 'www.doubao.com', 'doubao.com', 'cue.im', 'www.cue.im', 'manus.im', 'app.hark.com'];
                const host = location.hostname || '';
                if (!hosts.some(h => host === h || host.endsWith('.' + h))) return;
                if (window.__maamEnterNewlineHooked) return;
                window.__maamEnterNewlineHooked = true;
                document.addEventListener('keydown', function (ev) {
                  try {
                    if (ev.key !== 'Enter' || ev.shiftKey || ev.ctrlKey || ev.metaKey || ev.altKey) return;
                    if (ev.isComposing || ev.keyCode === 229) return;
                    if (document.querySelector('[role="listbox"], [role="menu"]')) return;
                    const el = ev.target;
                    if (!el || typeof el !== 'object') return;
                    const isTa = el.tagName === 'TEXTAREA';
                    const isCe = !!el.isContentEditable;
                    if (!isTa && !isCe) return;
                    ev.preventDefault();
                    ev.stopPropagation();
                    if (isTa) {
                      const start = el.selectionStart, end = el.selectionEnd;
                      el.setRangeText('\n', start, end, 'end');
                      el.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertLineBreak' }));
                    } else {
                      document.execCommand('insertLineBreak');
                      el.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertLineBreak' }));
                    }
                  } catch (e) {}
                }, true);
              } catch (e) {}
            })();
        """

        // gen11: web-watch observer for muse.ai pages. Android WebView has
        // no Web Notifications API, so the app watches the page itself:
        // a MutationObserver maintains window.__maamWebWatch with the
        // generation state (stop control visible / assistant text still
        // growing) and an approval signal. The native watcher loop polls
        // this state (WEB_WATCH_READ_SCRIPT) and applies the settle rule
        // in Kotlin.
        // Selector confidence: the stop selectors are the same ones the
        // group-relay poll JS uses (site_adapters "muse" + relay base
        // selector, widened with the Indonesian "Berhenti").
        // gen20 approval rule (the gen11 rule — an Allow-word button and
        // a Deny-word button ANYWHERE on the page, or any modal dialog
        // merely MENTIONING permission — false-flagged every Muse
        // session, because muse.ai page chrome persistently contains
        // such words): an approval now requires the allow AND deny
        // actions to live in ONE shared, bounded container —
        //   tier A: a visible role=dialog/alertdialog (aria-modal)
        //     element holding both actions;
        //   tier B: a shared ancestor (<=6 levels up from the allow
        //     action, <=1600 chars of text, never body/main) that also
        //     talks about permission — Muse's in-chat tool-permission
        //     card shape.
        // The match is fingerprinted (container-text hash) so the
        // native side can emit once per distinct prompt and honour
        // dismissals. Residual risk, honestly: a muse.ai redesign
        // whose prompt splits the two actions across unrelated
        // containers would be missed (a missed prompt only loses the
        // notification — the prompt itself still waits on the page).
        // gen27 detector v3 (gen-20 still false-flagged on device,
        // 2026-12-09 04:13): prefix matching was the hole — a consent
        // dialog ("Allow all cookies" / "Reject optional cookies",
        // tier A needed no permission text at all) and a choice widget
        // whose options read "Izinkan akses" / "Tolak akses" (tier B)
        // both tripped it; both shapes reproduced on fixtures against
        // the gen-26 script (preview/gen27). V3 rules, all required:
        //   - button labels match a canonical approval label EXACTLY
        //     ("Allow", "Deny", "Allow once", "Izinkan", "Tolak", …) —
        //     no prefix matching, ever;
        //   - tier A dialogs must ALSO talk about permission;
        //   - consent/privacy surfaces never qualify;
        //   - choice widgets never qualify: a container with >3
        //     visible buttons, or radiogroup/listbox/radio semantics,
        //     is an options surface, not an approval pair.
        private const val WEB_WATCH_INIT_SCRIPT = """
            (() => {
              try {
                const host = location.hostname || '';
                if (!(host === 'muse.ai' || host.endsWith('.muse.ai'))) return;
                if (window.__maamWebWatch) return;
                const S = { v: 3, streaming: false, lastLen: -1, lastChange: Date.now(), approval: null, growthStreak: 0 };
                window.__maamWebWatch = S;
                const vis = (el) => {
                  if (!el) return false;
                  const r = el.getBoundingClientRect();
                  if (r.width < 4 || r.height < 4) return false;
                  const cs = getComputedStyle(el);
                  return cs.display !== 'none' && cs.visibility !== 'hidden' && cs.opacity !== '0';
                };
                const STOP_SEL = 'button[aria-label*="Stop" i], button[aria-label*="Berhenti" i], button[aria-label*="\u505c\u6b62"], button[data-testid*="stop" i]';
                const ASST_SEL = '[data-message-author-role="assistant"], [data-testid*="assistant" i]';
                // gen27 detector v3. Gen-20's prefix matching is dead:
                // "Allow all cookies" and a choice option like "Izinkan
                // akses" both prefix-matched and false-flagged (proven
                // on fixtures, see preview/gen27). A real approval
                // action carries a CANONICAL short label — match the
                // full label, exactly, nothing else.
                const ALLOW_EXACT = ['allow', 'approve', 'authorize', 'grant', 'allow once', 'always allow', 'approve once', 'izinkan', 'setujui', 'izinkan sekali', 'selalu izinkan', '\u5141\u8bb8', '\u6279\u51c6', '\u540c\u610f', '\u786e\u8ba4\u6388\u6743', '\u786e\u8ba4\u5141\u8bb8'];
                const DENY_EXACT = ['deny', 'reject', 'decline', 'deny once', 'always deny', 'tolak', 'tolak sekali', 'selalu tolak', '\u62d2\u7edd', '\u4e0d\u5141\u8bb8'];
                const ASK = /(allow|approve|approval|permission|authorize|izinkan|setujui|persetujuan|izin|\u6388\u6743|\u8bb8\u53ef|\u5141\u8bb8|\u6279\u51c6|\u6743\u9650)/;
                // Consent/privacy surfaces are never agent approvals.
                const CONSENT = /(cookie|kuki|privasi|privacy|tracking technolog|teknologi pelacak)/i;
                const btnLabel = (b) => ((b.getAttribute('aria-label') || b.textContent || '') + '').trim().toLowerCase().replace(/\s+/g, ' ').replace(/[.!?\u3002\uff01\uff1f]+$/, '');
                const btnExact = (b, set) => {
                  const t = btnLabel(b);
                  if (!t || t.length > 24) return false;
                  return set.indexOf(t) !== -1;
                };
                // A candidate container qualifies only as a bounded
                // approval pair: exactly the allow+deny actions (a
                // third "always" variant is tolerated), it talks about
                // permission, it is not a consent surface, and it is
                // not a choice widget (gen27: choice widgets can NEVER
                // flag — an options surface has >3 buttons or real
                // radio/listbox semantics).
                function evalContainer(root) {
                  const bs = root.querySelectorAll('button, [role="button"]');
                  let a = false, d = false, total = 0;
                  for (const b of bs) {
                    if (!vis(b)) continue;
                    total++;
                    if (!a && btnExact(b, ALLOW_EXACT)) a = true;
                    else if (!d && btnExact(b, DENY_EXACT)) d = true;
                  }
                  if (!a || !d) return false;
                  if (total > 3) return false;
                  if (root.querySelector('[role="radiogroup"], [role="listbox"], input[type="radio"]')) return false;
                  const txt = (root.innerText || root.textContent || '').trim();
                  if (txt.length > 1600) return false;
                  if (CONSENT.test(txt)) return false;
                  if (!ASK.test(txt.toLowerCase())) return false;
                  return true;
                }
                // Fingerprint of the prompt: djb2 over its normalized
                // text — stable while the same prompt is on screen,
                // different for a different prompt.
                function sigOf(el) {
                  const t = ((el.innerText || el.textContent || '') + '').toLowerCase().replace(/\s+/g, ' ').trim().slice(0, 240);
                  let h = 5381;
                  for (let i = 0; i < t.length; i++) h = ((h << 5) + h + t.charCodeAt(i)) >>> 0;
                  return 's' + h.toString(36) + ':' + t.length;
                }
                function scanApproval() {
                  try {
                    // Tier A: a real modal dialog holding the pair —
                    // gen27: the dialog must ALSO ask about a permission
                    // (gen-20's tier A needed no ask text at all, which
                    // is how consent dialogs slipped through).
                    const dlgs = document.querySelectorAll('[role="alertdialog"], [role="dialog"][aria-modal="true"]');
                    for (const dlg of dlgs) {
                      if (!vis(dlg)) continue;
                      if (evalContainer(dlg)) return { kind: 'approval', sig: sigOf(dlg) };
                    }
                    // Tier B: an in-flow prompt card — walk up from each
                    // exact allow action to a bounded shared ancestor
                    // that also holds the deny action.
                    const btns = document.querySelectorAll('button, [role="button"]');
                    for (const b of btns) {
                      if (!vis(b) || !btnExact(b, ALLOW_EXACT)) continue;
                      let node = b.parentElement;
                      for (let depth = 0; node && depth < 6; depth++, node = node.parentElement) {
                        if (node === document.body || node === document.documentElement) break;
                        const txt = node.innerText || '';
                        if (txt.length > 1600) break;
                        if (evalContainer(node)) return { kind: 'approval', sig: sigOf(node) };
                      }
                    }
                  } catch (e) {}
                  return null;
                }
                function scan() {
                  let stopVisible = false;
                  try {
                    const els = document.querySelectorAll(STOP_SEL);
                    for (const el of els) { if (vis(el)) { stopVisible = true; break; } }
                  } catch (e) {}
                  let len = -1;
                  try {
                    const as = document.querySelectorAll(ASST_SEL);
                    if (as.length) {
                      const last = as[as.length - 1];
                      len = ((last.innerText || last.textContent || '') + '').length;
                    }
                  } catch (e) {}
                  const grew = len >= 0 && S.lastLen >= 0 && len > S.lastLen;
                  S.growthStreak = grew ? (S.growthStreak || 0) + 1 : 0;
                  const streamingNow = stopVisible || S.growthStreak >= 2;
                  if (streamingNow !== S.streaming || len !== S.lastLen) {
                    S.lastChange = Date.now();
                  }
                  S.streaming = streamingNow;
                  if (len >= 0) S.lastLen = len;
                  S.approval = scanApproval();
                }
                let pending = false;
                const kick = () => {
                  if (pending) return;
                  pending = true;
                  setTimeout(() => { pending = false; scan(); }, 200);
                };
                try {
                  const mo = new MutationObserver(kick);
                  mo.observe(document.documentElement, {
                    subtree: true, childList: true, characterData: true,
                    attributes: true, attributeFilter: ['aria-label', 'data-testid', 'class', 'disabled', 'style'],
                  });
                } catch (e) {}
                setInterval(scan, 1500);
                scan();
              } catch (e) {}
            })();
        """

        // gen11: read side of the web watcher — returns the observer state
        // maintained by WEB_WATCH_INIT_SCRIPT (ok:false when the observer
        // is not installed on this page, e.g. non-Muse host).
        private const val WEB_WATCH_READ_SCRIPT = """
            (() => {
              try {
                const s = window.__maamWebWatch;
                if (!s) return JSON.stringify({ ok: false });
                return JSON.stringify({
                  ok: true,
                  streaming: !!s.streaming,
                  lastLen: typeof s.lastLen === 'number' ? s.lastLen : -1,
                  lastChange: typeof s.lastChange === 'number' ? s.lastChange : 0,
                  approval: s.approval ? s.approval.kind : null,
                  approvalSig: s.approval ? s.approval.sig : null,
                  url: location.href,
                });
              } catch (e) {
                return JSON.stringify({ ok: false });
              }
            })();
        """

        private const val QUOTA_HOOK_INIT_SCRIPT = """
            (() => {
              try {
                if (location.protocol !== 'https:') return;
                if (window !== window.top) return;
                if (window.__maamNetHooked) return;
                window.__maamNetHooked = true;
                const initHost = (location.hostname || '').toLowerCase();
                const isPrimaryHost = initHost === 'muse.ai' || initHost.endsWith('.muse.ai') || initHost === 'app.hark.com' || initHost.endsWith('.hark.com') || initHost === 'cue.im' || initHost.endsWith('.cue.im') || initHost === 'manus.im' || initHost.endsWith('.manus.im') || initHost === 'doubao.com' || initHost.endsWith('.doubao.com');
                const setQuota = (text, pct) => {
                  if (!text) return;
                  const cleanPct = typeof pct === 'number' && Number.isFinite(pct)
                    ? Math.max(0, Math.min(100, Math.round(pct)))
                    : null;
                  const obj = { text: String(text).slice(0, 48), pct: cleanPct };
                  window.__maamQuota = obj;
                  try { localStorage.setItem('__maam_cached_quota__', JSON.stringify(obj)); } catch (_) {}
                };
                const saveDetail = (detail) => {
                  if (!detail || !detail.planLabel) return;
                  window.__maamQuotaDetail = detail;
                  try { localStorage.setItem('__maam_cached_quota_detail_v2__', JSON.stringify(detail)); } catch (_) {}
                  const rem = typeof detail.planUsedPercent === 'number'
                    ? Math.max(0, Math.min(100, 100 - detail.planUsedPercent))
                    : null;
                  setQuota(detail.planValue || detail.planLabel, rem);
                };
                const formatHarkReset = (iso) => {
                  if (!iso || typeof iso !== 'string') return null;
                  const d = new Date(iso);
                  if (Number.isNaN(d.getTime())) return null;
                  const pad = (n) => String(n).padStart(2, '0');
                  const hhmm = pad(d.getHours()) + ':' + pad(d.getMinutes());
                  const now = new Date();
                  const todayStart = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
                  const targetStart = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
                  const diffDays = Math.round((targetStart - todayStart) / 86400000);
                  if (diffDays === 0) return '今天 ' + hhmm + ' 重置';
                  if (diffDays === 1) return '明天 ' + hhmm + ' 重置';
                  if (d.getFullYear() === now.getFullYear()) {
                    return (d.getMonth() + 1) + '月' + d.getDate() + '日 ' + hhmm + ' 重置';
                  }
                  return d.getFullYear() + '年' + (d.getMonth() + 1) + '月' + d.getDate() + '日 ' + hhmm + ' 重置';
                };
                const mapHarkSub = (node) => {
                  if (!(location.hostname || '').toLowerCase().endsWith('hark.com')) return null;
                  if (!node || typeof node !== 'object') return null;
                  const meters = (node.meters && typeof node.meters === 'object' ? (node.meters.harkTokens || node.meters) : null)
                    || (node.harkTokens && typeof node.harkTokens === 'object' ? node.harkTokens : null)
                    || (('dailyLimit' in node || 'poolLimit' in node) ? node : null);
                  if (meters && typeof meters === 'object' && (typeof meters.dailyLimit === 'number' || typeof meters.poolLimit === 'number')) {
                    const rawPlan = (node.plan && typeof node.plan === 'object' && typeof node.plan.name === 'string' && node.plan.name.trim())
                      || (typeof node.planName === 'string' && node.planName.trim())
                      || (typeof node.plan === 'string' && node.plan.trim())
                      || '';
                    const shortPlan = rawPlan.replace(/^hark\s+/i, '').trim();
                    const hasDaily = typeof meters.dailyLimit === 'number' && meters.dailyLimit > 0 && typeof meters.dailyUsed === 'number';
                    const hasMonthly = typeof meters.poolLimit === 'number' && meters.poolLimit > 0 && typeof meters.poolUsed === 'number';
                    if (hasDaily || hasMonthly) {
                      const dailyPct = hasDaily ? Math.max(0, Math.min(100, Math.round((meters.dailyUsed / meters.dailyLimit) * 100))) : null;
                      const monthlyPct = hasMonthly ? Math.max(0, Math.min(100, Math.round((meters.poolUsed / meters.poolLimit) * 100))) : null;
                      if (hasDaily) {
                        return {
                          planLabel: shortPlan ? (shortPlan + ' · 每日') : '每日上限',
                          planValue: '已使用 ' + dailyPct + '%',
                          planSubtext: formatHarkReset(meters.dailyResetsAt),
                          planUsedPercent: dailyPct,
                          extraLabel: hasMonthly ? '每月上限' : null,
                          extraValue: hasMonthly ? ('已使用 ' + monthlyPct + '%') : null,
                          extraSubtext: hasMonthly ? formatHarkReset(meters.poolResetsAt) : null,
                          extraUsedPercent: monthlyPct
                        };
                      }
                      return {
                        planLabel: shortPlan ? (shortPlan + ' · 每月') : '每月上限',
                        planValue: '已使用 ' + monthlyPct + '%',
                        planSubtext: formatHarkReset(meters.poolResetsAt),
                        planUsedPercent: monthlyPct,
                        extraLabel: null,
                        extraValue: null,
                        extraSubtext: null,
                        extraUsedPercent: null
                      };
                    }
                  }
                  const u = node.usage || node.billing || node.credits || node.subscription || node;
                  if (!u || typeof u !== 'object' || 'page' in u || 'items' in u || 'messages' in u) return null;
                  const rem = u.remaining ?? u.remaining_credits ?? u.remainingCredits ?? u.credits_remaining ?? u.creditsRemaining ?? u.balance ?? u.creditBalance ?? u.left;
                  const tot = u.total ?? u.limit ?? u.total_credits ?? u.totalCredits ?? u.max ?? u.allowance;
                  const used = u.used ?? u.used_credits ?? u.usedCredits ?? u.consumed;
                  const planName = u.plan_name || u.planName || u.plan || node.plan_name || node.planName || node.plan || (typeof node.tier === 'string' ? node.tier : null) || (typeof u.name === 'string' ? u.name : null) || 'Hark 额度';
                  if (typeof rem === 'number' || typeof used === 'number') {
                    let usedPct = null;
                    let planVal = '';
                    if (typeof tot === 'number' && tot > 0) {
                      const actualUsed = typeof used === 'number' ? used : (tot - (typeof rem === 'number' ? rem : 0));
                      usedPct = Math.max(0, Math.min(100, Math.round((actualUsed / tot) * 100)));
                      planVal = '已使用 ' + usedPct + '%';
                    } else if (typeof rem === 'number') {
                      planVal = '剩余 ' + rem;
                    }
                    const resetsAt = u.resets_at ?? u.resetsAt;
                    return {
                      planLabel: String(planName),
                      planValue: planVal,
                      planSubtext: resetsAt ? ('将在 ' + new Date(resetsAt).toLocaleDateString() + ' 重置') : (u.period ? ('周期: ' + u.period) : null),
                      planUsedPercent: usedPct,
                      extraLabel: null,
                      extraValue: null,
                      extraSubtext: null,
                      extraUsedPercent: null
                    };
                  }
                  return null;
                };
                const mapSub = (node) => {
                  if (!node || typeof node !== 'object') return null;
                  const harkRes = mapHarkSub(node);
                  if (harkRes) return harkRes;
                  const s = (node.subscription && typeof node.subscription === 'object' && node.subscription.usage)
                    ? node.subscription
                    : node;
                  const u = s.usage;
                  if (!u || typeof u !== 'object') return null;
                  if (!('state' in u) && !('percentUsed' in u) && !('percent_used' in u) && !('quotaStatus' in u) && !('quota_status' in u)) {
                    return null;
                  }
                  const subType = s.subscriptionType || s.subscription_type || '';
                  const tierName = (s.tier && typeof s.tier.name === 'string' && s.tier.name.trim()) || '';
                  const planLabel = (typeof s.usageRowLabel === 'string' && s.usageRowLabel.trim())
                    || (typeof s.usage_row_label === 'string' && s.usage_row_label.trim())
                    || tierName
                    || (subType === 'PAID' ? '订阅版' : subType === 'COMPLIMENTARY' ? '赠送版' : subType === 'FREE' ? '免费版' : '基础额度');
                  const rawPct = typeof u.percentUsed === 'number' ? u.percentUsed : u.percent_used;
                  const qStatus = u.quotaStatus || u.quota_status || '';
                  let planUsedPercent = null;
                  if (u.state !== 'UNLIMITED' && typeof rawPct === 'number' && Number.isFinite(rawPct)) {
                    planUsedPercent = Math.max(0, Math.min(100, Math.round(rawPct)));
                  } else if (qStatus === 'DEPLETED') {
                    planUsedPercent = 100;
                  }
                  const rawVal = (typeof s.usageRowValueLabel === 'string' && s.usageRowValueLabel.trim())
                    || (typeof s.usage_row_value_label === 'string' && s.usage_row_value_label.trim())
                    || '';
                  const planValue = rawVal
                    || (u.state === 'UNLIMITED' ? '无限额度'
                      : planUsedPercent !== null ? ('已使用 ' + planUsedPercent + '%')
                      : qStatus === 'DEPLETED' ? '已用尽'
                      : qStatus === 'LOW' ? '额度偏低'
                      : '额度充足');
                  let planSubtext = (typeof s.statusSubtitle === 'string' && s.statusSubtitle.trim())
                    || (typeof s.status_subtitle === 'string' && s.status_subtitle.trim())
                    || (typeof s.usageRowFooter === 'string' && s.usageRowFooter.trim())
                    || (typeof s.usage_row_footer === 'string' && s.usage_row_footer.trim())
                    || null;
                  if (!planSubtext) {
                    const rawReset = u.resetsAt ?? u.resets_at;
                    if (typeof rawReset === 'number' && rawReset > 1000000000) {
                      const ms = rawReset > 100000000000 ? rawReset : rawReset * 1000;
                      const d = new Date(ms);
                      if (!Number.isNaN(d.getTime())) {
                        planSubtext = '将在 ' + (d.getMonth() + 1) + '月' + d.getDate() + '日重置';
                      }
                    }
                  }
                  const topupVal = (typeof s.topupRowValueLabel === 'string' && s.topupRowValueLabel.trim())
                    || (typeof s.topup_row_value_label === 'string' && s.topup_row_value_label.trim())
                    || '';
                  const topupBal = typeof s.topupBalance === 'number' ? s.topupBalance : s.topup_balance;
                  const topupTot = typeof s.topupTotal === 'number' ? s.topupTotal : s.topup_total;
                  let extraLabel = null;
                  let extraValue = null;
                  let extraSubtext = null;
                  let extraUsedPercent = null;
                  if (topupVal || (typeof topupTot === 'number' && topupTot > 0)) {
                    extraLabel = (typeof s.topupRowLabel === 'string' && s.topupRowLabel.trim())
                      || (typeof s.topup_row_label === 'string' && s.topup_row_label.trim())
                      || '额外的使用额度';
                    if (typeof topupTot === 'number' && topupTot > 0 && typeof topupBal === 'number') {
                      extraUsedPercent = Math.max(0, Math.min(100, Math.round(((topupTot - topupBal) / topupTot) * 100)));
                    }
                    extraValue = topupVal || (extraUsedPercent !== null ? ('已使用 ' + extraUsedPercent + '%') : null);
                    extraSubtext = '从不过期';
                  }
                  return {
                    planLabel,
                    planValue,
                    planSubtext,
                    planUsedPercent,
                    extraLabel,
                    extraValue,
                    extraSubtext,
                    extraUsedPercent
                  };
                };
                window.__maamMapSub = mapSub;
                window.__maamSaveDetail = saveDetail;
                window.__maamRefreshHarkQuota = async (force) => {
                  if (window.__maamQuotaInflight) return;
                  const now = Date.now();
                  if (!force && window.__maamQuotaFetchedAt && now - window.__maamQuotaFetchedAt < 90000) return;
                  const curHost = (location.hostname || '').toLowerCase();
                  if (curHost !== 'app.hark.com' && !curHost.endsWith('.hark.com')) return;
                  window.__maamQuotaInflight = true;
                  try {
                    const fetchFn = window.__maamOrigFetch || window.fetch;
                    const res = await fetchFn.call(window, '/api/billing/summary', {
                      credentials: 'include',
                      headers: { Accept: 'application/json' }
                    });
                    if (res && res.ok) {
                      const data = await res.json();
                      const mapped = mapHarkSub(data);
                      if (mapped) {
                        window.__maamQuotaFetchedAt = Date.now();
                        saveDetail(mapped);
                      }
                    }
                    if (!window.__maamApiEmail) {
                      try {
                        const profRes = await fetchFn.call(window, '/api/profile', {
                          credentials: 'include',
                          headers: { Accept: 'application/json' }
                        });
                        if (profRes && profRes.ok) {
                          const prof = await profRes.json();
                          if (prof && typeof prof.email === 'string' && prof.email.includes('@')) {
                            window.__maamApiEmail = prof.email.trim().toLowerCase();
                          }
                        }
                      } catch (_) {}
                    }
                  } catch (_) {
                  } finally {
                    window.__maamQuotaInflight = false;
                  }
                };
                const inspectNode = (node, depth, skipSub) => {
                  if (!node || typeof node !== 'object' || depth > 6) return;
                  if (Array.isArray(node)) {
                    for (let i = 0; i < node.length && i < 15; i++) inspectNode(node[i], depth + 1, skipSub);
                    return;
                  }
                  if (typeof node.email === 'string' && /^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}$/.test(node.email.trim())) {
                    window.__maamApiEmail = node.email.trim().toLowerCase();
                  }
                  let nextSkipSub = Boolean(skipSub);
                  if (!nextSkipSub) {
                    const mapped = mapSub(node);
                    if (mapped) {
                      saveDetail(mapped);
                      nextSkipSub = true;
                    }
                  }
                  const remCredits = node.remaining_credits ?? node.credits_remaining ?? node.credit_balance ?? node.quota_remaining;
                  if (typeof remCredits === 'number' && Number.isFinite(remCredits)) {
                    const total = node.total_credits ?? node.monthly_limit ?? node.quota_limit;
                    if (typeof total === 'number' && total > 0) {
                      const pct = Math.max(0, Math.min(100, Math.round((remCredits / total) * 100)));
                      setQuota('剩余 ' + remCredits + '/' + total, pct);
                    } else {
                      setQuota('剩余额度 ' + remCredits, null);
                    }
                  }
                  if (node.code === 'out_of_credits' || node.error === 'rate_limit_exceeded') {
                    setQuota('额度已用尽', 0);
                  }
                  const keys = Object.keys(node);
                  for (let i = 0; i < keys.length && i < 24; i++) {
                    const v = node[keys[i]];
                    if (v && typeof v === 'object') inspectNode(v, depth + 1, nextSkipSub);
                  }
                };
                const inspectText = (txt) => {
                  if (typeof txt !== 'string' || txt.length < 2 || txt.length > 600000) return;
                  if (!/percent_used|percentUsed|quota_status|quotaStatus|usage_row_value_label|usageRowValueLabel|topup_balance|topupBalance|remaining_credits|credit_balance|out_of_credits|UNLIMITED|email|credits|allowance|balance|usage|tokens|billing|subscription|harkTokens|dailyLimit|dailyUsed|poolLimit|poolUsed|dailyResetsAt|poolResetsAt|meters/i.test(txt)) return;
                  try {
                    inspectNode(JSON.parse(txt), 0, false);
                    return;
                  } catch (_) {}
                  const lines = txt.split('\n');
                  for (let i = 0; i < lines.length && i < 80; i++) {
                    const idx = lines[i].indexOf(':');
                    if (idx > 0 && idx < 12) {
                      const rest = lines[i].slice(idx + 1).trim();
                      if (rest.startsWith('{') || rest.startsWith('[')) {
                        try { inspectNode(JSON.parse(rest), 0, false); } catch (_) {}
                      }
                    }
                  }
                };
                if (isPrimaryHost) {
                  const origFetch = window.fetch;
                  if (typeof origFetch === 'function') {
                    window.__maamOrigFetch = origFetch;
                    window.fetch = function(...args) {
                      const reqUrl = typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url) || '';
                      const p = origFetch.apply(this, args);
                      p.then((res) => {
                        try {
                          const ct = (res.headers && res.headers.get('content-type')) || '';
                          if (!ct.includes('event-stream') && !ct.includes('ndjson') && !ct.includes('stream') && (ct.includes('json') || ct.includes('text'))) {
                            res.clone().text().then(inspectText).catch(() => {});
                          }
                          if (reqUrl.includes('/api/messages') && initHost.endsWith('hark.com')) {
                            clearTimeout(window.__maamPostHarkChatTimer);
                            window.__maamPostHarkChatTimer = setTimeout(() => {
                              if (typeof window.__maamRefreshHarkQuota === 'function') {
                                window.__maamRefreshHarkQuota(true);
                              }
                            }, 6000);
                          }
                        } catch (_) {}
                      }).catch(() => {});
                      return p;
                    };
                  }
                  const OrigWS = window.WebSocket;
                  const skipWsHook = initHost === 'muse.ai' || initHost.endsWith('.muse.ai');
                  if (!skipWsHook && typeof OrigWS === 'function') {
                    window.WebSocket = new Proxy(OrigWS, {
                      construct(target, args, newTarget) {
                        const ws = Reflect.construct(target, args, newTarget);
                        ws.addEventListener('message', (ev) => {
                          if (typeof ev.data === 'string') inspectText(ev.data);
                        });
                        return ws;
                      }
                    });
                  }
                }
                if (!window.__maamDownloadNameHooked) {
                  window.__maamDownloadNameHooked = true;
                  document.addEventListener('click', (ev) => {
                    try {
                      const a = ev.target && ev.target.closest ? ev.target.closest('a[href]') : null;
                      if (!a) return;
                      const dl = a.getAttribute('download');
                      const href = a.href || a.getAttribute('href') || '';
                      if (dl !== null || href.startsWith('blob:') || href.startsWith('data:')) {
                        window.__maamLastDownload = { url: href, name: (dl || '').trim(), ts: Date.now() };
                      }
                    } catch (_) {}
                  }, true);
                }
              } catch (_) {}
            })();
        """

        private const val ANDROID_DOWNLOAD_BRIDGE_NAME = "__maamAndroidDownload"
        private const val MAX_BLOB_DOWNLOAD_BYTES = 256L * 1024L * 1024L
        // gen11: web watcher cadence/settle/keep-alive budget.
        // gen20: the 60s approval re-notify is gone (it re-flagged the
        // same page state forever); approval edges are debounced by
        // WEB_WATCH_APPROVAL_STREAK consecutive polls instead.
        private const val WEB_WATCH_POLL_MS = 2000L
        private const val WEB_WATCH_SETTLE_MS = 5000L
        private const val WEB_WATCH_KEEPALIVE_MS = 10 * 60_000L
        private const val WEB_WATCH_APPROVAL_STREAK = 2
        // gen27: liveness re-confirmation cadence for a persisting
        // approval prompt (frontend live-entry TTL is 150s — see
        // HIVE_WEB_WATCH_LIVE_TTL_MS in main.ts).
        private const val WEB_WATCH_APPROVAL_RECONFIRM_MS = 60_000L

        private val DOWNLOAD_HINT_EXTENSIONS = setOf(
            "pdf", "zip", "rar", "7z", "tar", "gz", "tgz",
            "png", "jpg", "jpeg", "gif", "webp", "svg", "bmp", "ico",
            "mp4", "mov", "webm", "mkv", "avi", "mp3", "wav", "m4a", "ogg", "flac",
            "csv", "tsv", "json", "txt", "md", "xml", "yaml", "yml",
            "doc", "docx", "xls", "xlsx", "ppt", "pptx", "apk",
        )

        private fun sanitizeAndroidUserAgent(raw: String): String {
            return raw
                .replace("; wv)", ")")
                .replace(Regex("""Version/\d+(?:\.\d+)*\s+"""), "")
        }

        private fun parseContentDispositionFilename(header: String?): String? {
            if (header.isNullOrBlank()) return null
            val extMatch = Regex("""filename\*\s*=\s*(?:UTF-8|utf-8)''([^;\r\n]+)""").find(header)
            if (extMatch != null) {
                val decoded = runCatching {
                    URLDecoder.decode(extMatch.groupValues[1].trim().trim('"', '\''), "UTF-8")
                }.getOrNull()?.trim()
                if (!decoded.isNullOrEmpty()) return decoded
            }
            val plainMatch = Regex("""filename\s*=\s*(?:"([^"\r\n]+)"|([^;\r\n]+))""", RegexOption.IGNORE_CASE).find(header)
            val raw = plainMatch?.groupValues?.get(1)?.ifEmpty { plainMatch.groupValues[2] }?.trim()
            return raw?.trim('"', '\'')?.takeIf { it.isNotEmpty() }
        }

        private fun sanitizeDownloadFilename(rawName: String?, mimeType: String?): String {
            val cleaned = (rawName ?: "")
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace(Regex("""[\r\n\t\u0000-\u001F]"""), "")
                .replace(Regex("""[:*?"<>|]"""), "_")
                .trim()
                .trimStart('.')
            val base = if (cleaned.isEmpty()) "download_${System.currentTimeMillis()}" else cleaned
            val cleanMime = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            val hasExt = base.contains('.') && base.substringAfterLast('.').length in 1..8
            if (!hasExt && cleanMime.isNotEmpty() && cleanMime != "application/octet-stream") {
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(cleanMime)
                if (!ext.isNullOrEmpty()) {
                    return "$base.$ext"
                }
            }
            return base
        }

        private fun resolveMimeType(filename: String, declaredMime: String?): String {
            val trimmed = declaredMime?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            if (trimmed.isNotEmpty() && trimmed != "application/octet-stream") {
                return trimmed
            }
            val ext = filename.substringAfterLast('.', "").lowercase()
            if (ext.isNotEmpty()) {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
            }
            return trimmed.ifEmpty { "application/octet-stream" }
        }

        private fun shouldInterceptUrlAsDownload(uri: Uri?, isRedirect: Boolean): Boolean {
            if (uri == null) return false
            val scheme = uri.scheme?.lowercase().orEmpty()
            if (scheme == "data") return true
            if (scheme != "https" && scheme != "http") return false
            val queryNames = runCatching { uri.queryParameterNames }.getOrDefault(emptySet())
            if (queryNames.any {
                    it.equals("response-content-disposition", ignoreCase = true) ||
                        it.equals("rscd", ignoreCase = true) ||
                        it.equals("download", ignoreCase = true)
                }
            ) {
                return true
            }
            val disp = runCatching { uri.getQueryParameter("response-content-disposition") }.getOrNull().orEmpty()
            if (disp.contains("attachment", ignoreCase = true)) {
                return true
            }
            if (isRedirect) {
                val lastSeg = uri.lastPathSegment.orEmpty().lowercase()
                val ext = lastSeg.substringAfterLast('.', "")
                if (ext in DOWNLOAD_HINT_EXTENSIONS) {
                    return true
                }
            }
            return false
        }

        private fun isSameSiteOrAllowedHost(initialHost: String?, targetHost: String?, allowedHosts: List<String>): Boolean {
            if (initialHost.isNullOrBlank() || targetHost.isNullOrBlank()) return false
            val a = initialHost.lowercase()
            val b = targetHost.lowercase()
            if (a == b) return true
            for (allowed in allowedHosts) {
                if (allowed == "*") continue
                val clean = allowed.lowercase()
                val aMatch = a == clean || a.endsWith(".$clean")
                val bMatch = b == clean || b.endsWith(".$clean")
                if (aMatch && bMatch) return true
            }
            return false
        }

        private const val IDENTITY_PROBE_SCRIPT = QUOTA_HOOK_INIT_SCRIPT + """
            (() => {
              try {
                if (!window.__maamHooked) {
                  window.__maamHooked = true;
                  const saveVal = (el) => {
                    if (!el || typeof el.value !== 'string') return;
                    const v = el.value.trim();
                    if (/^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}$/.test(v)) {
                      window.__maamTyped = v.toLowerCase();
                      try { sessionStorage.setItem('__maam_typed_identity__', window.__maamTyped); } catch (_) {}
                    }
                  };
                  document.addEventListener('input', (e) => saveVal(e.target), true);
                  document.addEventListener('change', (e) => saveVal(e.target), true);
                }
                document.querySelectorAll('input').forEach((el) => {
                  const v = (el.value || '').trim();
                  if (/^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}$/.test(v)) {
                    window.__maamTyped = v.toLowerCase();
                    try { sessionStorage.setItem('__maam_typed_identity__', window.__maamTyped); } catch (_) {}
                  }
                });
                let typed = window.__maamTyped || '';
                try { typed = typed || sessionStorage.getItem('__maam_typed_identity__') || ''; } catch (_) {}
                const host = (location.hostname || '').toLowerCase();
                const path = (location.pathname || '').toLowerCase();
                const isCustom = Boolean(window.__maamIsCustom);
                const customHost = (window.__maamCustomHost || '').toLowerCase();
                const matchesDomain = (h, d) => Boolean(d) && (h === d || h.endsWith('.' + d));
                const baseDomain = (h) => {
                  const parts = (h || '').split('.').filter(Boolean);
                  return parts.length >= 2 ? parts.slice(-2).join('.') : h;
                };
                const customBase = isCustom ? baseDomain(customHost) : '';
                const isPrimary = isCustom
                  ? (matchesDomain(host, customHost) || matchesDomain(host, customBase))
                  : (host === 'muse.ai' || host.endsWith('.muse.ai') || host === 'app.hark.com' || host.endsWith('.hark.com') || host === 'cue.im' || host.endsWith('.cue.im') || host === 'manus.im' || host.endsWith('.manus.im') || host === 'doubao.com' || host.endsWith('.doubao.com'));
                const isExternalLoginHost =
                  host === 'meta.com' || host.endsWith('.meta.com') ||
                  host === 'facebook.com' || host.endsWith('.facebook.com') ||
                  host === 'appleid.apple.com' ||
                  (isCustom && (
                    matchesDomain(host, 'auth.openai.com') ||
                    matchesDomain(host, 'auth0.openai.com') ||
                    matchesDomain(host, 'accounts.anthropic.com') ||
                    matchesDomain(host, 'accounts.x.ai') ||
                    matchesDomain(host, 'login.microsoftonline.com') ||
                    matchesDomain(host, 'login.live.com') ||
                    matchesDomain(host, 'accounts.google.com')
                  ));
                const makeLoggedOut = () => {
                  window.__maamQuota = null;
                  window.__maamQuotaDetail = null;
                  try {
                    localStorage.removeItem('__maam_cached_quota__');
                    localStorage.removeItem('__maam_cached_quota_detail_v2__');
                  } catch (_) {}
                  return JSON.stringify({ auth: false, loggedOut: true, typed, email: '' });
                };
                const makeLoading = () => JSON.stringify({ auth: false, loggedOut: false, typed, email: '' });
                if (document.readyState === 'loading') {
                  return makeLoading();
                }
                const loginInputs = document.querySelectorAll('input[type="email"], input[type="password"], input[autocomplete="one-time-code"], input[placeholder*="邮箱"], input[placeholder*="手机"], input[placeholder*="email" i], input[placeholder*="phone" i]');
                const hasVisibleLoginInput = () => {
                  for (const inp of loginInputs) {
                    if (inp.disabled || inp.readOnly) continue;
                    const r = inp.getBoundingClientRect();
                    if (r.width > 20 && r.height > 15) return true;
                  }
                  return false;
                };
                const hasChatComposer = Array.from(document.querySelectorAll('textarea, [contenteditable="true"]')).some((el) => {
                  if (el.disabled || el.readOnly) return false;
                  const r = el.getBoundingClientRect();
                  return r.width > 120 && r.height > 20;
                });
                if (isExternalLoginHost) {
                  if (/^\/(login|signin|signup|auth)\b/.test(path) || hasVisibleLoginInput()) {
                    return makeLoggedOut();
                  }
                  return makeLoading();
                }
                if (!isPrimary) {
                  return makeLoading();
                }
                if (host === 'cue.im' || host.endsWith('.cue.im')) {
                  const hasCueTok = /(?:^|;\s*)(?:cue_session_id|session_id)=[^;]+/.test(document.cookie || '');
                  if (path === '/' || path === '') {
                    if (!hasCueTok) {
                      location.replace('/login?from=desktop&type=signIn&desktopAgents=1&redirectUrl=' + encodeURIComponent('https://cue.im/login-success?desktopAgents=1&agentsScheme=cue'));
                      return makeLoggedOut();
                    }
                    location.replace('/login-success?desktopAgents=1&agentsScheme=cue');
                    return makeLoading();
                  }
                }
                if (/^\/(login|signin|signup|auth|sso|verify-phone)(?:\/|$)/.test(path)) {
                  return makeLoggedOut();
                }
                const bodyText = (document.body && document.body.innerText) || '';
                const isDomLoginSuspected =
                  (!hasChatComposer && !/^\/(settings|profile|account)\b/.test(path) && hasVisibleLoginInput()) ||
                  (!hasChatComposer && /登录或创建账户|Log in or sign up|Sign in to|登录以继续|通过 Google 继续|Continue with Google|通过 Apple 继续|Continue with Apple/i.test(bodyText));
                if (isDomLoginSuspected) {
                  if (host.endsWith('muse.ai')) {
                    const mState = window.__maamMuseAuth || (window.__maamMuseAuth = { status: 'unknown', checkedAt: 0, inflight: false });
                    const nowMuseTs = Date.now();
                    if (!mState.inflight && (!mState.checkedAt || nowMuseTs - mState.checkedAt > 8000)) {
                      mState.inflight = true;
                      const fetchFn = window.__maamOrigFetch || window.fetch;
                      fetchFn.call(window, '/api/auth/check', {
                        method: 'POST',
                        credentials: 'include',
                        cache: 'no-store'
                      }).then(r => {
                        mState.checkedAt = Date.now();
                        if (r && (r.status === 401 || r.status === 403)) {
                          mState.status = 'invalid';
                        } else if (r && r.ok) {
                          mState.status = 'ok';
                        }
                      }).catch(() => {
                        mState.checkedAt = Date.now();
                      }).finally(() => {
                        mState.inflight = false;
                      });
                    }
                    if (mState.status === 'invalid') {
                      return makeLoggedOut();
                    }
                    if (mState.status !== 'ok') {
                      return makeLoading();
                    }
                  } else {
                    return makeLoggedOut();
                  }
                }
                if (document.readyState !== 'complete') {
                  return makeLoading();
                }
                if (host === 'doubao.com' || host.endsWith('.doubao.com')) {
                  const dbState = window.__maamDoubaoAuth || (window.__maamDoubaoAuth = { status: 'unknown', checkedAt: 0, inflight: false, name: '', avatar: '' });
                  const nowTs = Date.now();
                  if (!dbState.inflight && (!dbState.checkedAt || nowTs - dbState.checkedAt > 8000)) {
                    dbState.inflight = true;
                    const fetchFn = window.__maamOrigFetch || window.fetch;
                    fetchFn.call(window, 'https://www.doubao.com/passport/account/info/v2/?aid=1068172', {
                      credentials: 'include',
                      cache: 'no-store'
                    }).then(r => (r && r.ok ? r.json() : null)).then(j => {
                      dbState.checkedAt = Date.now();
                      const uid = j && j.data && j.data.user_id_str ? String(j.data.user_id_str).trim() : '';
                      if (j && j.message === 'success' && uid) {
                        dbState.status = 'ok';
                        dbState.name = String(j.data.screen_name || j.data.name || j.data.mobile || '').trim();
                        dbState.avatar = String(j.data.avatar_url || '').trim();
                      } else {
                        dbState.status = 'invalid';
                      }
                    }).catch(() => {
                      dbState.checkedAt = Date.now();
                    }).finally(() => {
                      dbState.inflight = false;
                    });
                  }
                  if (dbState.status === 'invalid') {
                    return makeLoggedOut();
                  }
                  if (dbState.status !== 'ok') {
                    return makeLoading();
                  }
                  return JSON.stringify({ auth: true, loggedOut: false, typed: dbState.name || typed, email: '', avatar: dbState.avatar || '', quotaText: '', quotaPct: null, quotaDetail: '' });
                }
                const bad = /^(support|privacy|help|legal|press|noreply|no-reply|info|security|contact|abuse|feedback|sales|terms)@/i;
                const re = /[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}/g;
                const candidates = [];
                if (window.__maamApiEmail) candidates.push(window.__maamApiEmail);
                document.querySelectorAll('[data-email],[aria-label*="@"],[title*="@"],a[href^="mailto:"]').forEach((el) => {
                  const raw = (el.getAttribute('data-email') || el.getAttribute('aria-label') || el.getAttribute('title') || el.getAttribute('href') || '').replace(/^mailto:/i, '');
                  const m = raw.match(re);
                  if (m) candidates.push(...m);
                });
                try {
                  for (let i = 0; i < localStorage.length; i++) {
                    const k = localStorage.key(i);
                    const val = k ? localStorage.getItem(k) : '';
                    if (val && val.includes('@') && val.length < 4000) {
                      const m = val.match(re);
                      if (m) candidates.push(...m);
                    }
                  }
                } catch (_) {}
                const textMatches = bodyText.match(re);
                if (textMatches) candidates.push(...textMatches);
                // gen14: persona colour helpers. parseCssColor normalises a CSS
                // colour (hex / rgb() / rgba()) to '#rrggbb' or ''.
                const parseCssColor = (raw) => {
                  if (typeof raw !== 'string') return '';
                  const s = raw.trim().toLowerCase();
                  if (!s || s === 'transparent') return '';
                  let m = s.match(/^#([0-9a-f]{3}|[0-9a-f]{6})$/);
                  if (m) {
                    let h = m[1];
                    if (h.length === 3) h = h.split('').map((c) => c + c).join('');
                    return '#' + h;
                  }
                  m = s.match(/^rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)(?:\s*,\s*([\d.]+))?\s*\)$/);
                  if (m) {
                    const a = m[4] === undefined ? 1 : parseFloat(m[4]);
                    if (a < 0.35) return '';
                    const h2 = (n) => Math.max(0, Math.min(255, parseInt(n, 10))).toString(16).padStart(2, '0');
                    return '#' + h2(m[1]) + h2(m[2]) + h2(m[3]);
                  }
                  return '';
                };
                const hexToHsl = (hex) => {
                  const r = parseInt(hex.slice(1, 3), 16) / 255;
                  const g = parseInt(hex.slice(3, 5), 16) / 255;
                  const b = parseInt(hex.slice(5, 7), 16) / 255;
                  const mx = Math.max(r, g, b);
                  const mn = Math.min(r, g, b);
                  const l = (mx + mn) / 2;
                  if (mx === mn) return { h: 0, s: 0, l };
                  const d = mx - mn;
                  const s = l > 0.5 ? d / (2 - mx - mn) : d / (mx + mn);
                  let h = 0;
                  if (mx === r) h = (g - b) / d + (g < b ? 6 : 0);
                  else if (mx === g) h = (b - r) / d + 2;
                  else h = (r - g) / d + 4;
                  return { h: h / 6, s, l };
                };
                // A colour only counts as a persona colour when it is clearly a
                // chosen accent: saturated, and neither near-black nor near-white.
                const isVividPersonaColor = (hex) => {
                  if (!hex) return false;
                  const hsl = hexToHsl(hex);
                  return hsl.s >= 0.28 && hsl.l >= 0.16 && hsl.l <= 0.87;
                };
                // gen14: dominant colour of a rasterised avatar (canvas pixels):
                // saturation-weighted hue histogram over opaque, non-extreme pixels.
                const dominantColorFromPixels = (px) => {
                  const buckets = new Map();
                  for (let i = 0; i + 3 < px.length; i += 16) {
                    if (px[i + 3] < 200) continue;
                    const hex = '#' + [px[i], px[i + 1], px[i + 2]].map((n) => n.toString(16).padStart(2, '0')).join('');
                    const hsl = hexToHsl(hex);
                    if (hsl.s < 0.20 || hsl.l > 0.93 || hsl.l < 0.05) continue;
                    const bucket = Math.floor(hsl.h * 12) % 12;
                    const cur = buckets.get(bucket) || { w: 0, r: 0, g: 0, b: 0 };
                    const w = 0.35 + hsl.s;
                    cur.w += w;
                    cur.r += px[i] * w;
                    cur.g += px[i + 1] * w;
                    cur.b += px[i + 2] * w;
                    buckets.set(bucket, cur);
                  }
                  let best = null;
                  for (const cur of buckets.values()) {
                    if (!best || cur.w > best.w) best = cur;
                  }
                  if (!best || best.w <= 0) return '';
                  const hex = '#' + [best.r, best.g, best.b].map((v) => Math.round(v / best.w).toString(16).padStart(2, '0')).join('');
                  return isVividPersonaColor(hex) ? hex : '';
                };
                // gen14: the active persona's own colour on muse.ai. Signals, in
                // confidence order: the page theme-color meta, persona/accent CSS
                // variables, computed accent styles around the persona avatar,
                // and finally the avatar's dominant colour (computed during
                // extractAvatar's canvas pass). Returns '' when nothing readable
                // exists — the app then silently keeps its hash identity colour.
                const extractPersonaColor = () => {
                  if (!host.endsWith('muse.ai')) return '';
                  try {
                    const meta = document.querySelector('meta[name="theme-color"]');
                    const fromMeta = parseCssColor(meta ? (meta.getAttribute('content') || '') : '');
                    if (isVividPersonaColor(fromMeta)) return fromMeta;
                  } catch (_) {}
                  try {
                    const varNames = ['--persona-color', '--persona-accent', '--muse-persona-color', '--muse-color', '--muse-accent', '--accent-color', '--color-accent', '--theme-accent', '--primary-color', '--color-primary', '--brand-color', '--agent-color'];
                    for (const name of varNames) {
                      for (const el of [document.documentElement, document.body]) {
                        if (!el) continue;
                        const v = parseCssColor(getComputedStyle(el).getPropertyValue(name));
                        if (isVividPersonaColor(v)) return v;
                      }
                    }
                  } catch (_) {}
                  try {
                    let node = document.querySelector('[data-hatch-media-owner="avatar-layer"], [data-hatch-avatar-host] img, [data-hatch-avatar-host] video, [class*="hatch-avatar"] img, [class*="avatar" i] img');
                    for (let depth = 0; node && depth < 6; depth++) {
                      const st = getComputedStyle(node);
                      const cands = [st.backgroundColor, st.borderTopColor, st.borderColor, st.color];
                      for (const raw of cands) {
                        const v = parseCssColor(raw);
                        if (isVividPersonaColor(v)) return v;
                      }
                      node = node.parentElement;
                    }
                  } catch (_) {}
                  return window.__maamAvatarColor || '';
                };
                const drawAvatarImg = (el) => {
                  try {
                    const sw = el.tagName === 'VIDEO' ? el.videoWidth : el.naturalWidth;
                    const sh = el.tagName === 'VIDEO' ? el.videoHeight : el.naturalHeight;
                    if (!sw || !sh) return '';
                    const c = document.createElement('canvas');
                    c.width = 72; c.height = 72;
                    const ctx = c.getContext('2d');
                    if (!ctx) return '';
                    const side = Math.min(sw, sh);
                    ctx.drawImage(el, (sw - side) / 2, (sh - side) / 2, side, side, 0, 0, 72, 72);
                    const px = ctx.getImageData(0, 0, 72, 72).data;
                    let vis = 0;
                    for (let i = 3; i < px.length; i += 64) { if (px[i] > 12 && ++vis >= 4) break; }
                    if (vis < 4) return '';
                    if (!window.__maamAvatarColor) {
                      window.__maamAvatarColor = dominantColorFromPixels(px);
                    }
                    const d = c.toDataURL('image/webp', 0.85);
                    if (d && d.startsWith('data:image/')) return d;
                  } catch (_) {}
                  return '';
                };
                // GEN-27 (fold-in #3): for CUSTOM SITES the generic
                // capture below is far too aggressive — a photo the
                // user SENT into a Gemini chat became the account
                // avatar, because the combined selector walks the
                // whole document in DOM order and the first
                // canvas-readable "avatar-ish" image wins: the
                // site's real profile photo is cross-origin (canvas
                // tainted, silently skipped) while a same-origin /
                // blob: conversation image is readable. Restricted
                // rule for custom sites: the avatar may ONLY come
                // from (a) the page header's account/profile control
                // (header/nav/banner zone, small, never inside the
                // conversation area), or (b) the site's own declared
                // icon (favicon / apple-touch-icon) rasterised to a
                // data URL — the default the user expects (a Gemini
                // account shows the Gemini logo). Nothing found ->
                // '' and the app falls back to its identity bee.
                const avatarInThread = (el) => {
                  try {
                    return !!el.closest('main, article, [role="main"], [data-message-author-role], [class*="message" i], [class*="conversation" i], [class*="thread" i], [class*="history" i]');
                  } catch (_) { return false; }
                };
                const kickSiteIcon = () => {
                  if (window.__maamSiteIconData !== undefined || window.__maamSiteIconBusy) return;
                  window.__maamSiteIconBusy = true;
                  try {
                    const links = Array.from(document.querySelectorAll('link[rel~="icon"], link[rel="apple-touch-icon"], link[rel="apple-touch-icon-precomposed"]'));
                    let href = '';
                    let bestSize = -1;
                    for (const l of links) {
                      const sizes = (l.getAttribute('sizes') || '').toLowerCase();
                      let s = 32;
                      if (l.rel && l.rel.indexOf('apple') >= 0) s = 180;
                      const xi = sizes.indexOf('x');
                      if (xi > 0) { const n = parseInt(sizes.slice(0, xi), 10); if (n > 0) s = n; }
                      if (l.href && s >= bestSize) { bestSize = s; href = l.href; }
                    }
                    if (!href) href = location.origin + '/favicon.ico';
                    const done = (d) => { window.__maamSiteIconData = d || ''; window.__maamSiteIconBusy = false; };
                    const drawIcon = (src) => {
                      const img = new Image();
                      img.onload = () => {
                        try {
                          const sw = img.naturalWidth, sh = img.naturalHeight;
                          if (!sw || !sh) { done(''); return; }
                          const c = document.createElement('canvas');
                          c.width = 72; c.height = 72;
                          const ctx = c.getContext('2d');
                          if (!ctx) { done(''); return; }
                          ctx.drawImage(img, 0, 0, 72, 72);
                          const d = c.toDataURL('image/png');
                          done(d && d.startsWith('data:image/') && d.length > 32 ? d : '');
                        } catch (_) { done(''); }
                      };
                      img.onerror = () => done('');
                      img.src = src;
                    };
                    const fetchFn = window.__maamOrigFetch || window.fetch;
                    if (typeof fetchFn === 'function') {
                      fetchFn.call(window, href, { credentials: 'omit', cache: 'force-cache' })
                        .then((r) => (r && r.ok ? r.blob() : null))
                        .then((b) => { if (b && b.size > 0) drawIcon(URL.createObjectURL(b)); else drawIcon(href); })
                        .catch(() => drawIcon(href));
                    } else {
                      drawIcon(href);
                    }
                  } catch (_) {
                    window.__maamSiteIconData = '';
                    window.__maamSiteIconBusy = false;
                  }
                };
                const extractAvatarCustomSite = () => {
                  const sels = [
                    'header [class*="avatar" i] img',
                    'nav [class*="avatar" i] img',
                    '[role="banner"] [class*="avatar" i] img',
                    'header [data-testid*="avatar" i] img',
                    'header button[aria-label*="account" i] img',
                    'header button[aria-label*="profile" i] img',
                    'header button[aria-label*="akun" i] img',
                    'header a[aria-label*="account" i] img',
                    'header a[aria-label*="profile" i] img'
                  ];
                  for (const sel of sels) {
                    const list = document.querySelectorAll(sel);
                    for (const el of list) {
                      if (avatarInThread(el)) continue;
                      const r = el.getBoundingClientRect();
                      if (r.width < 16 || r.height < 16 || r.width > 160 || r.height > 160) continue;
                      if (r.top > Math.max(120, window.innerHeight * 0.35)) continue;
                      const d = drawAvatarImg(el);
                      if (d) return d;
                    }
                  }
                  kickSiteIcon();
                  return window.__maamSiteIconData || '';
                };
                const extractAvatar = () => {
                  if (window.__maamCustomSite === true) return extractAvatarCustomSite();
                  const list = document.querySelectorAll('[data-hatch-media-owner="avatar-layer"], [data-hatch-avatar-host] img, [data-hatch-avatar-host] video, [class*="hatch-avatar"] img, [class*="avatar" i] img');
                  for (const el of list) {
                    if (el.closest && el.closest('.landing-rebus-avatar-slot')) continue;
                    const r = el.getBoundingClientRect();
                    if (r.width < 16 || r.height < 16 || r.width > 520) continue;
                    const d = drawAvatarImg(el);
                    if (d) return d;
                  }
                  return '';
                };
                if ((host === 'cue.im' || host.endsWith('.cue.im') || host === 'manus.im' || host.endsWith('.manus.im')) && !window.__maamApiEmail && !window.__maamCueIdInflight) {
                  window.__maamCueIdInflight = true;
                  const fetchFn = window.__maamOrigFetch || window.fetch;
                  const mTok = (document.cookie || '').match(/(?:^|;\s*)(?:cue_session_id|session_id)=([^;]+)/);
                  const tok = mTok ? decodeURIComponent(mTok[1]).trim() : '';
                  Promise.resolve(tok ? fetchFn.call(window, 'https://api.manus.im/user.v1.UserService/UserInfo', {
                    method: 'POST',
                    credentials: 'include',
                    cache: 'no-store',
                    headers: {
                      'Content-Type': 'application/json',
                      'Connect-Protocol-Version': '1',
                      'x-product-name': 'manus-agents',
                      'x-client-type': 'web',
                      authorization: 'Bearer ' + tok
                    },
                    body: '{}'
                  }) : null).then(r => (r && r.ok ? r.json() : null)).then(j => {
                    if (j && typeof j.email === 'string' && j.email.includes('@')) {
                      window.__maamApiEmail = j.email.trim().toLowerCase();
                    }
                  }).catch(() => {}).finally(() => {
                    window.__maamCueIdInflight = false;
                  });
                }
                if ((host === 'muse.ai' || host.endsWith('.muse.ai')) && !window.__maamQuotaInflight && (!window.__maamQuotaFetchedAt || Date.now() - window.__maamQuotaFetchedAt > 90000)) {
                  const tpGlobal = globalThis.TURBOPACK;
                  if (tpGlobal && !Array.isArray(tpGlobal) && typeof tpGlobal.push === 'function') {
                    window.__maamQuotaInflight = true;
                    (async () => {
                      try {
                        if (!window.__maamTp) {
                          tpGlobal.push(['__maam_init__', 999999991, (ctx) => { window.__maamTp = ctx; }]);
                          tpGlobal.push(['__maam_run__', { otherChunks: [], runtimeModuleIds: [999999991] }]);
                        }
                        const tp = window.__maamTp;
                        if (!tp) return;
                        if (!window.__maamSubActionId && !window.__maamScriptsScanned) {
                          window.__maamScriptsScanned = true;
                          const fetchFn = window.__maamOrigFetch || window.fetch;
                          for (const sc of document.querySelectorAll('script[src*="/_next/static/"]')) {
                            if (!sc.src) continue;
                            try {
                              const txt = await fetchFn.call(window, sc.src, { cache: 'force-cache' }).then((r) => r.text());
                              const mPre = txt.match(/\.A\((\d+)\)\.then\(\(\{preloadHatchSettingsData\b/);
                              if (mPre) window.__maamPreloadModId = parseInt(mPre[1], 10);
                              const mAct = txt.match(/createServerReference\)\("([0-9a-f]{32,64})"[^)]*"fetchSubscriptionAction"\)/);
                              if (mAct) window.__maamSubActionId = mAct[1];
                            } catch (_) {}
                          }
                        }
                        if (window.__maamPreloadModId && !window.__maamSubActionId && typeof tp.A === 'function') {
                          const origPush = tpGlobal.push.bind(tpGlobal);
                          tpGlobal.push = (...items) => {
                            for (const ch of items) {
                              if (!Array.isArray(ch)) continue;
                              for (let i = 0; i < ch.length; i++) {
                                if (typeof ch[i] === 'function') {
                                  const src = String(ch[i]);
                                  const m = src.match(/createServerReference\)\("([0-9a-f]{32,64})"[^)]*"fetchSubscriptionAction"\)/);
                                  if (m) window.__maamSubActionId = m[1];
                                }
                              }
                            }
                            return origPush(...items);
                          };
                          await tp.A(window.__maamPreloadModId).catch(() => {});
                        }
                        let callServerFn = null;
                        if (tp.c && typeof tp.c.values === 'function') {
                          for (const m of tp.c.values()) {
                            if (m && m.exports && typeof m.exports.callServer === 'function') {
                              callServerFn = m.exports.callServer;
                              break;
                            }
                          }
                        }
                        const aid = window.__maamSubActionId || '40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63';
                        if (callServerFn && aid && typeof window.__maamMapSub === 'function') {
                          const res = await callServerFn(aid, [{ includeAgreement: true }]);
                          const mapped = window.__maamMapSub(res);
                          if (mapped) {
                            window.__maamQuotaFetchedAt = Date.now();
                            if (typeof window.__maamSaveDetail === 'function') {
                              window.__maamSaveDetail(mapped);
                            } else {
                              window.__maamQuotaDetail = mapped;
                              try { localStorage.setItem('__maam_cached_quota_detail_v2__', JSON.stringify(mapped)); } catch (_) {}
                            }
                          }
                        }
                      } catch (_) {
                      } finally {
                        window.__maamQuotaInflight = false;
                      }
                    })();
                  }
                }
                if ((host === 'app.hark.com' || host.endsWith('.hark.com')) && typeof window.__maamRefreshHarkQuota === 'function') {
                  window.__maamRefreshHarkQuota(false);
                }
                let qText = isCustom ? '' : '正在同步额度…';
                let qPct = -1;
                let qDetailStr = '';
                let dObj = isCustom ? null : (window.__maamQuotaDetail || null);
                if (!isCustom && !dObj) {
                  try {
                    const cached = localStorage.getItem('__maam_cached_quota_detail_v2__');
                    if (cached) dObj = JSON.parse(cached);
                  } catch (_) {}
                }
                if ((!dObj || !dObj.planLabel) && host.endsWith('hark.com')) {
                  const mDaily = bodyText.match(/(?:已使用每日上限的\s*(\d+(?:\.\d+)?)\s*%|(\d+(?:\.\d+)?)\s*%\s*of\s*daily\s*limit\s*used)/i);
                  const mMonthly = bodyText.match(/(?:已使用每月上限的\s*(\d+(?:\.\d+)?)\s*%|(\d+(?:\.\d+)?)\s*%\s*of\s*monthly\s*limit\s*used)/i);
                  if (mDaily || mMonthly) {
                    const dPct = mDaily ? Math.max(0, Math.min(100, Math.round(parseFloat(mDaily[1] || mDaily[2])))) : null;
                    const mPct = mMonthly ? Math.max(0, Math.min(100, Math.round(parseFloat(mMonthly[1] || mMonthly[2])))) : null;
                    const mDailyReset = bodyText.match(/(?:每日重置|Daily reset)[\s:：·]*([^\n\r]{2,28})/i);
                    const mMonthlyReset = bodyText.match(/(?:每月重置|Monthly reset)[\s:：·]*([^\n\r]{2,28})/i);
                    const fmtDomReset = (m) => {
                      if (!m || !m[1]) return null;
                      const s = m[1].trim();
                      return s ? (s.endsWith('重置') ? s : (s + ' 重置')) : null;
                    };
                    dObj = dPct !== null
                      ? {
                          planLabel: '每日上限',
                          planValue: '已使用 ' + dPct + '%',
                          planSubtext: fmtDomReset(mDailyReset),
                          planUsedPercent: dPct,
                          extraLabel: mPct !== null ? '每月上限' : null,
                          extraValue: mPct !== null ? ('已使用 ' + mPct + '%') : null,
                          extraSubtext: mPct !== null ? fmtDomReset(mMonthlyReset) : null,
                          extraUsedPercent: mPct
                        }
                      : {
                          planLabel: '每月上限',
                          planValue: '已使用 ' + mPct + '%',
                          planSubtext: fmtDomReset(mMonthlyReset),
                          planUsedPercent: mPct,
                          extraLabel: null,
                          extraValue: null,
                          extraSubtext: null,
                          extraUsedPercent: null
                        };
                    if (typeof window.__maamSaveDetail === 'function') window.__maamSaveDetail(dObj);
                  }
                }
                if ((!dObj || !dObj.planLabel) && host.endsWith('hark.com')) {
                  const creditEls = document.querySelectorAll('[class*="credit" i], [class*="usage" i], [data-testid*="credit"], [data-testid*="usage"]');
                  for (const el of creditEls) {
                    const txt = (el.innerText || '').trim();
                    const m = txt.match(/(\d+(?:\.\d+)?)\s*\/\s*(\d+(?:\.\d+)?)/);
                    if (m) {
                      const cur = parseFloat(m[1]);
                      const max = parseFloat(m[2]);
                      if (max > 0) {
                        const pct = Math.max(0, Math.min(100, Math.round((cur / max) * 100)));
                        dObj = {
                          planLabel: 'Hark 用量',
                          planValue: '已使用 ' + pct + '%',
                          planSubtext: '当前 ' + cur + ' / ' + max,
                          planUsedPercent: pct,
                          extraLabel: null,
                          extraValue: null,
                          extraSubtext: null,
                          extraUsedPercent: null
                        };
                        if (typeof window.__maamSaveDetail === 'function') window.__maamSaveDetail(dObj);
                        break;
                      }
                    }
                  }
                }
                if (!isCustom && dObj && dObj.planLabel) {
                  window.__maamQuotaDetail = dObj;
                  qText = dObj.planValue || dObj.planLabel;
                  if (typeof dObj.planUsedPercent === 'number') qPct = Math.max(0, 100 - dObj.planUsedPercent);
                  qDetailStr = JSON.stringify(dObj);
                } else if (!isCustom) {
                  let qObj = window.__maamQuota || null;
                  if (!qObj) {
                    try {
                      const cachedQ = localStorage.getItem('__maam_cached_quota__');
                      if (cachedQ) qObj = JSON.parse(cachedQ);
                    } catch (_) {}
                  }
                  if (qObj && qObj.text) {
                    window.__maamQuota = qObj;
                    qText = qObj.text;
                    if (typeof qObj.pct === 'number') qPct = qObj.pct;
                  }
                }
                const av = extractAvatar();
                for (const c of candidates) {
                  const clean = c.toLowerCase();
                  if (!bad.test(clean) && !clean.endsWith('@example.com') && !clean.endsWith('@sentry.io')) {
                    return JSON.stringify({ auth: true, loggedOut: false, typed, email: clean, avatar: av, quotaText: qText, quotaPct: qPct, quotaDetail: qDetailStr, personaColor: extractPersonaColor() });
                  }
                }
                return JSON.stringify({ auth: true, loggedOut: false, typed, email: '', avatar: av, quotaText: qText, quotaPct: qPct, quotaDetail: qDetailStr, personaColor: extractPersonaColor() });
              } catch (_) {
                return JSON.stringify({ auth: false, loggedOut: false, typed: '', email: '' });
              }
            })()
        """
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AccountSessionLanguage.init(this)
        // gen8-A5: the account WebView must live in dark mode (Hive's design
        // is dark) regardless of the system theme, so the DayNight theme
        // resolves to night and the page reports a dark colour scheme.
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
            androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES,
        )
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        AccountSessionCoordinator.attachActivity(this)
        buildNativeHierarchy()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            // Dark chrome now: light (white) system-bar icons.
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (customView != null) {
                        hideFullscreenCustomView()
                        return
                    }
                    // gen8.1 (audit #3): Back walks history first — the
                    // popup's own pages (multi-step auth forms), then the
                    // main page history — and only leaves the session at
                    // the start of the history. Previously there was no
                    // goBack at all, so Back exited to the account list.
                    val popup = popupWebView
                    if (popup != null) {
                        if (popup.canGoBack()) {
                            popup.goBack()
                        } else {
                            destroyPopupWebView()
                        }
                        return
                    }
                    val wv = mainWebView
                    if (wv != null && wv.canGoBack()) {
                        wv.goBack()
                        return
                    }
                    returnToAccountList()
                }
            },
        )

        val resolvedSpec = if (savedInstanceState != null) {
            AccountSessionCoordinator.recoverSpecOnActivityRecreate()
        } else {
            AccountSessionCoordinator.currentActiveSpec()
        }

        if (resolvedSpec == null) {
            closingFromManager = true
            finish()
            return
        }

        bindSessionSpec(resolvedSpec)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(Bundle())
    }

    override fun onResume() {
        super.onResume()
        val proxyRaw = currentSpec?.proxyUrl?.trim().orEmpty()
        if (proxyRaw.isNotEmpty() && !proxyOverrideApplied) {
            applyAndroidProxyIfNeeded(proxyRaw) {}
        }
        mainWebView?.onResume()
        popupWebView?.onResume()
        if (mainInputEnabled) currentSpec?.let(::startIdentityProbeLoop)
        if (mainInputEnabled && webWatchRunnable == null) {
            currentSpec?.let(::startWebWatchLoop)
        }
    }

    override fun onPause() {
        stopIdentityProbeLoop()
        // gen11: while a web generation is in flight the watcher keeps
        // the page alive — WebView.onPause() would suspend the page's JS
        // and the reply could never finish (or be seen finishing) while
        // Adam is elsewhere. The watcher caps this keep-alive itself.
        if (!webWatchKeepAliveActive()) {
            mainWebView?.onPause()
        }
        popupWebView?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        val spec = currentSpec
        stopWebDictation()
        cancelDownloadBannerTimer()
        cancelPendingWebPermissionRequest()
        // A system-initiated destroy (task reclaim, "don't keep activities",
        // memory pressure) must park the page like a normal close does;
        // only a real finish (user / manager) discards it.
        releaseSessionViews(keepPage = !isFinishing)
        clearAndroidProxyOverride()
        downloadExecutor.shutdownNow()
        AccountSessionCoordinator.detachActivity(this)
        if (!closingFromManager && isFinishing && spec != null) {
            AccountSessionCoordinator.emitActivityClosed(spec.switchSeq, spec.viewInstanceId)
        }
        super.onDestroy()
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()
    }

    private fun buildNativeHierarchy() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B0B0D")) // gen8-B8: dark canvas
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#131317")) // gen8-B8: dark header bar
            setPadding(dp(10), dp(6), dp(12), dp(6))
            minimumHeight = dp(52)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        backBtn = Button(this).apply {
            // gen8-B8: flat amber chevron on the dark bar.
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.parseColor("#F5A623"))
            textSize = 20f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setOnClickListener {
                if (popupWebView != null) {
                    destroyPopupWebView()
                } else {
                    returnToAccountList()
                }
            }
        }

        headerTitleView = TextView(this).apply {
            setTextColor(Color.parseColor("#F5F0E8"))
            textSize = 15f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        // gen8-B8: meta line under the account name (provider, Web mode, quota).
        headerSubView = TextView(this).apply {
            setTextColor(Color.parseColor("#9C968C"))
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
            addView(headerTitleView)
            addView(headerSubView)
        }

        refreshBtn = Button(this).apply {
            // gen8-B8: refresh as a flat amber icon.
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.parseColor("#F5A623"))
            textSize = 19f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setOnClickListener {
                val target = popupWebView ?: mainWebView
                if (target != null) {
                    if (target.url.isNullOrBlank()) {
                        currentSpec?.let { target.loadUrl(it.entryUrl) }
                    } else {
                        target.reload()
                    }
                }
            }
        }

        // gen12: native voice input — web SpeechRecognition is dead in
        // Android WebView (audit), so the bar carries a native mic that
        // runs SpeechRecognizer and inserts the result into the page
        // composer without sending.
        voiceBtn = Button(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            text = "\uD83C\uDFA4"
            textSize = 16f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            contentDescription = AccountSessionLanguage.text("语音输入", "Voice input")
            setOnClickListener { onVoiceButtonPressed() }
        }

        // gen18: ⋮ overflow (copy link / open in browser) beside refresh.
        overflowBtn = buildOverflowButton(fromPopup = false)

        topBar.addView(backBtn)
        topBar.addView(titleColumn)
        topBar.addView(voiceBtn)
        topBar.addView(refreshBtn)
        topBar.addView(overflowBtn)

        val contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        loadingView = ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#F5A623"))
            layoutParams = FrameLayout.LayoutParams(
                dp(36),
                dp(36),
                Gravity.CENTER,
            )
        }

        mainWebContainer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        contentFrame.addView(loadingView)
        contentFrame.addView(mainWebContainer)
        column.addView(topBar)
        column.addView(contentFrame)

        popupOverlayRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#0B0B0D"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val popupHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#131317"))
            setPadding(dp(12), dp(6), dp(10), dp(6))
            minimumHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        popupDomainLabel = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#F5F0E8"))
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        closePopupBtn = Button(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.parseColor("#F5A623"))
            textSize = 12f
            isAllCaps = false
            setOnClickListener {
                destroyPopupWebView()
            }
        }

        // gen18: the connector (OAuth) popup gets the same ⋮ overflow —
        // copy / open-externally are escape hatches; the bound popup
        // itself stays alive either way.
        popupOverflowBtn = buildOverflowButton(fromPopup = true)

        popupHeader.addView(popupDomainLabel)
        popupHeader.addView(popupOverflowBtn)
        popupHeader.addView(closePopupBtn)

        popupWebContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        popupOverlayRoot.addView(popupHeader)
        popupOverlayRoot.addView(popupWebContainer)

        downloadBannerRoot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(8), dp(8), dp(8))
            elevation = dp(6).toFloat()
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1C1C21"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#2E2E35"))
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply {
                setMargins(dp(10), 0, dp(10), dp(10))
            }
        }

        downloadBannerText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#F5F0E8"))
            textSize = 12.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        downloadOpenBtn = Button(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.parseColor("#F5A623"))
            textSize = 12f
            isAllCaps = false
            visibility = View.GONE
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { openLastDownloadedFile() }
        }

        downloadDirBtn = Button(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.parseColor("#F5A623"))
            textSize = 12f
            isAllCaps = false
            visibility = View.GONE
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { openDownloadsFolder() }
        }

        // gen28: retry action on download failures (the banner was a
        // dead end before — error text and a close button, no way back).
        downloadRetryBtn = Button(this).apply {
            text = AccountSessionLanguage.text3("重试", "Coba lagi", "Retry")
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.parseColor("#F5A623"))
            textSize = 12f
            isAllCaps = false
            visibility = View.GONE
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { retryLastDownload() }
        }

        val closeBannerBtn = Button(this).apply {
            text = "✕"
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.parseColor("#9C968C"))
            textSize = 12f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener { hideDownloadBanner() }
        }

        downloadBannerRoot.addView(downloadBannerText)
        downloadBannerRoot.addView(downloadOpenBtn)
        downloadBannerRoot.addView(downloadDirBtn)
        downloadBannerRoot.addView(downloadRetryBtn)
        downloadBannerRoot.addView(closeBannerBtn)

        fullscreenContainer = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        root.addView(column)
        root.addView(popupOverlayRoot)
        root.addView(downloadBannerRoot)
        root.addView(fullscreenContainer)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomInset = maxOf(sysBars.bottom, ime.bottom)
            topBar.minimumHeight = dp(52) + sysBars.top
            topBar.setPadding(
                dp(10) + sysBars.left,
                dp(6) + sysBars.top,
                dp(12) + sysBars.right,
                dp(6),
            )
            popupHeader.minimumHeight = dp(48) + sysBars.top
            popupHeader.setPadding(
                dp(12) + sysBars.left,
                dp(6) + sysBars.top,
                dp(10) + sysBars.right,
                dp(6),
            )
            contentFrame.setPadding(sysBars.left, 0, sysBars.right, bottomInset)
            popupWebContainer.setPadding(sysBars.left, 0, sysBars.right, bottomInset)
            val lp = downloadBannerRoot.layoutParams as FrameLayout.LayoutParams
            lp.setMargins(sysBars.left + dp(10), 0, sysBars.right + dp(10), bottomInset + dp(10))
            downloadBannerRoot.layoutParams = lp
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun bindSessionSpec(spec: AndroidAccountSessionSpec) {
        releaseSessionViews(keepPage = true)

        currentSpec = spec
        activeSessionGeneration.incrementAndGet()
        mainInputEnabled = false
        // gen8-B8: icon-only bar buttons (labels were "← Accounts"/"Refresh").
        backBtn.text = "\u2190"
        refreshBtn.text = "\u21bb"
        closePopupBtn.text = AccountSessionLanguage.text("关闭认证", "Close")
        downloadOpenBtn.text = AccountSessionLanguage.text("打开", "Open")
        downloadDirBtn.text = AccountSessionLanguage.text("下载目录", "Downloads")
        downloadRetryBtn.text = AccountSessionLanguage.text3("重试", "Coba lagi", "Retry")
        updateHeader(spec)
        headerSubView.text = AccountSessionLanguage.text("正在核验会话…", "Verifying session…")
        loadingView.visibility = View.VISIBLE

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            AccountSessionCoordinator.emitSessionFailed(
                spec.switchSeq,
                spec.viewInstanceId,
                AccountSessionLanguage.text(
                    "设备系统 WebView 不支持 MULTI_PROFILE",
                    "System WebView does not support MULTI_PROFILE",
                ),
            )
            closingFromManager = true
            finish()
            return
        }

        val cached = RecentAccountPages.take(this, spec)
        var wv: WebView? = cached
        try {
            val created = wv ?: WebView(MutableContextWrapper(applicationContext))
            wv = created
            if (cached == null) WebViewCompat.setProfile(created, spec.uuid)
            val actualProfile = WebViewCompat.getProfile(created).name
            if (actualProfile != spec.uuid) {
                created.destroy()
                AccountSessionCoordinator.emitSessionFailed(
                    spec.switchSeq,
                    spec.viewInstanceId,
                    AccountSessionLanguage.text(
                        "Android WebView Profile 核对不匹配，已阻止加载",
                        "Android WebView profile verification failed",
                    ),
                )
                closingFromManager = true
                finish()
                return
            }

            (created.context as MutableContextWrapper).baseContext = this
            created.visibility = View.INVISIBLE
            created.isFocusable = false
            created.isFocusableInTouchMode = false
            created.setOnTouchListener { _, _ -> !mainInputEnabled }

            configureAccountWebView(
                wv = created,
                spec = spec,
                supportMultipleWindows = true,
                applyInitialSettings = cached == null,
                isPopup = false,
            )

            var mainLoadFailed = false
            created.webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    if (view !== mainWebView || currentSpec !== spec) return
                    mainLoadFailed = false
                    committedAuthority = null
                    // gen8-A1/A6: document-start hooks for every origin — the blob
            // registry + download-name capture (fixes blob downloads whose
            // in-page fetch fails) and Enter-inserts-newline in chat
            // composers (the script self-limits to known chat hosts).
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(wv, DOWNLOAD_HOOK_INIT_SCRIPT, setOf("*"))
                }
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(wv, ENTER_NEWLINE_INIT_SCRIPT, setOf("*"))
                }
                // gen11: web-watch observer (self-limits to muse.ai hosts).
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(wv, WEB_WATCH_INIT_SCRIPT, setOf("*"))
                }
            }
            spec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                        view.evaluateJavascript(tzScript, null)
                    }
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (view === mainWebView && currentSpec === spec && request.isForMainFrame) {
                        mainLoadFailed = true
                        committedAuthority = null
                    }
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                    if (view === mainWebView && currentSpec === spec && request.isForMainFrame) {
                        mainLoadFailed = true
                        committedAuthority = null
                    }
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    val scheme = request.url?.scheme?.lowercase() ?: ""
                    val hasGesture = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) request.hasGesture() else false
                    if (scheme !in setOf("http", "https", "about", "blob", "data")) {
                        // gen8-A2: mailto:/tel:/intent: etc. from a real tap
                        // go to the system instead of dying silently.
                        if (hasGesture && scheme.isNotEmpty()) {
                            request.url?.toString()?.let { openExternalUrl(it) }
                        }
                        return true
                    }
                    if (!request.isForMainFrame) {
                        return false
                    }
                    if (!ownsMainView(view, spec)) return true
                    val isRedirect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) request.isRedirect else false
                    return decideMainFrameOverride(view, spec, request.url, isRedirect, isPopup = false, hasGesture = hasGesture)
                }

                override fun onPageCommitVisible(view: WebView, url: String) {
                    if (!ownsMainView(view, spec)) return
                    val boundName = try {
                        WebViewCompat.getProfile(view).name
                    } catch (ignored: Throwable) {
                        ""
                    }
                    val uri = Uri.parse(url)
                    if (boundName != spec.uuid ||
                        !AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)
                    ) {
                        AccountSessionCoordinator.emitSessionFailed(
                            spec.switchSeq,
                            spec.viewInstanceId,
                            AccountSessionLanguage.text(
                                "顶层页面来源或资料归属核验未通过，已回退管理页",
                                "Top-level page origin or profile ownership check failed",
                            ),
                        )
                        closeAndFinishFromManager()
                        return
                    }

                    committedAuthority = if (mainLoadFailed) null else uri.encodedAuthority
                    AccountSessionCoordinator.emitPageCommitVisible(spec, url)
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (!ownsMainView(view, spec)) return
                    // gen12: deliver any share text queued for this
                    // account while its page was not on screen.
                    AccountSessionCoordinator.takePendingComposerText(spec.uuid)?.let { pendingText ->
                        uiHandler.postDelayed({
                            if (currentSpec === spec) {
                                insertComposerText(pendingText)
                            }
                        }, 700)
                    }
                    val runnable = identityProbeRunnable
                    if (runnable != null && mainInputEnabled &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        !probeAwaitingConfirm
                    ) {
                        uiHandler.removeCallbacks(runnable)
                        uiHandler.post(runnable)
                    }
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (view === mainWebView && currentSpec === spec) {
                        AccountSessionCoordinator.emitSessionFailed(
                            spec.switchSeq,
                            spec.viewInstanceId,
                            AccountSessionLanguage.text(
                                "账号页面已被系统回收，请重新打开",
                                "Account page was reclaimed by the system. Please reopen.",
                            ),
                        )
                        closeAndFinishFromManager()
                    }
                    return true
                }
            }

            created.webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?,
                ): Boolean {
                    if (!isUserGesture || resultMsg == null || popupWebView != null) {
                        return false
                    }
                    if (!ownsMainView(view, spec)) return false
                    return createBoundAuthPopup(spec, resultMsg)
                }

                override fun onPermissionRequest(request: PermissionRequest) {
                    uiHandler.post { handleWebPermissionRequest(request) }
                }

                override fun onPermissionRequestCanceled(request: PermissionRequest) {
                    if (pendingWebPermissionRequest === request) {
                        pendingWebPermissionRequest = null
                        pendingWebPermissionAllowedResources = null
                    }
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    hideFullscreenCustomView()
                    customView = view
                    customViewCallback = callback
                    fullscreenContainer.removeAllViews()
                    fullscreenContainer.addView(
                        view,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                    fullscreenContainer.visibility = View.VISIBLE
                }

                override fun onHideCustomView() {
                    hideFullscreenCustomView()
                }

                override fun onShowFileChooser(
                    webView: WebView,
                    filePathCallback: ValueCallback<Array<Uri>>,
                    fileChooserParams: FileChooserParams?,
                ): Boolean = handleShowFileChooser(webView, filePathCallback, fileChooserParams)
            }

            mainWebView = created
            registerForContextMenu(created)
            mainWebContainer.addView(
                created,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            val restoredUrl = cached?.url
            applyAndroidProxyIfNeeded(spec.proxyUrl) {
                if (isDestroyed || isFinishing || currentSpec !== spec) return@applyAndroidProxyIfNeeded
                if (restoredUrl == null) {
                    created.loadUrl(spec.entryUrl)
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        created.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                    }
                    created.onResume()
                    committedAuthority = Uri.parse(restoredUrl).encodedAuthority
                    AccountSessionCoordinator.emitPageCommitVisible(spec, restoredUrl)
                }
            }
        } catch (t: Throwable) {
            mainWebView = null
            mainWebContainer.removeAllViews()
            runCatching { wv?.destroy() }
            val detail = t.message ?: t.javaClass.simpleName
            AccountSessionCoordinator.emitSessionFailed(
                spec.switchSeq,
                spec.viewInstanceId,
                AccountSessionLanguage.text(
                    "打开 Android WebView 会话失败: $detail",
                    "Failed to open Android WebView session: $detail",
                ),
            )
            closingFromManager = true
            finish()
            return
        }
    }


    // gen8-B8: header helpers — the meta line shows provider, mode and the
    // last known quota. Quota labels that arrive in Chinese from a site
    // probe are skipped here; the in-app UI translates them via tBackend.
    private fun containsCjk(value: String): Boolean = value.any { it.code in 0x4E00..0x9FFF }

    // gen8.1: the header quota must use the app's REMAINING framing. The
    // raw quota text is the site's own label, which is USED-framed in
    // whatever language the site serves ("3% digunakan", "已使用 3%") —
    // showing it next to the list's "97% tersisa" contradicted the app.
    // Whenever a remaining percent is known it wins; the raw text is
    // only a fallback for accounts with no percent yet.
    private fun remainingQuotaLabel(pct: Int): String =
        AccountSessionLanguage.text("$pct%剩余", "$pct% left")

    private fun updateHeaderMeta(
        spec: AndroidAccountSessionSpec,
        quotaOverride: String? = null,
        quotaPctOverride: Int? = null,
    ) {
        val parts = mutableListOf(spec.providerName, "Web")
        val pct = quotaPctOverride ?: spec.quotaPercent
        val quota = if (pct != null) {
            remainingQuotaLabel(pct)
        } else {
            (quotaOverride ?: spec.quotaText)?.takeIf { it.isNotBlank() && !containsCjk(it) }
        }
        if (quota != null) parts += quota
        headerSubView.text = parts.joinToString(" \u00b7 ")
    }

    private fun updateHeader(
        spec: AndroidAccountSessionSpec,
        nameOverride: String? = null,
        quotaOverride: String? = null,
        quotaPctOverride: Int? = null,
    ) {
        headerTitleView.text = nameOverride?.takeIf { it.isNotBlank() }
            ?: spec.alias.ifBlank { spec.providerName }
        updateHeaderMeta(spec, quotaOverride, quotaPctOverride)
    }

    private fun openExternalUrl(url: String) {
        // gen8-A2: hand a link to the system (browser / mail / dialer)
        // instead of letting it die inside the account WebView.
        // gen12: when the user enabled "open links in-app", http/https
        // links open in a Chrome Custom Tab instead (same engine as the
        // default browser, in-app feel); everything else is unchanged.
        try {
            if (url.startsWith("intent://")) {
                val intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                return
            }
            val uri = Uri.parse(url)
            val scheme = uri.scheme?.lowercase() ?: ""
            if ((scheme == "http" || scheme == "https") &&
                currentSpec?.openLinksCustomTab == true &&
                launchCustomTab(uri)
            ) {
                return
            }
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (ignored: Throwable) {
        }
    }

    // ---- gen18: Telegram-style ⋮ overflow for the web stage ----
    // Both web surfaces (main session bar and the bound OAuth popup
    // header) carry the same overflow: "Salin link" copies the CURRENT
    // page URL of the WebView the menu was opened from, "Buka di
    // browser" hands that URL to the system via openExternalUrl. A
    // native PopupMenu is used — it is the platform overflow pattern,
    // follows the activity's DayNight theme (forced dark in web
    // sessions since gen-8), and needs no custom dropdown plumbing.
    // Neither action navigates or destroys anything: in the popup the
    // OAuth flow stays bound and alive, these are escape hatches only.

    private fun buildOverflowButton(fromPopup: Boolean): Button {
        return Button(this).apply {
            // Flat amber glyph, same treatment as the refresh icon.
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.parseColor("#F5A623"))
            text = "\u22ee" // ⋮
            textSize = 20f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            contentDescription = AccountSessionLanguage.text3("更多", "Menu", "Menu")
            setOnClickListener { showWebOverflowMenu(this, fromPopup) }
        }
    }

    private fun showWebOverflowMenu(anchor: View, fromPopup: Boolean) {
        val target = if (fromPopup) popupWebView else mainWebView
        val url = target?.url?.takeIf { it.isNotBlank() }
        // Copying/opening only makes sense for real web pages; on
        // blob:, data:, about:blank or a not-yet-loaded view the items
        // stay visible but disabled instead of acting on a junk URL.
        val usable = url != null &&
            (url.startsWith("http://") || url.startsWith("https://"))
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, OVERFLOW_MENU_COPY_LINK, 0,
            AccountSessionLanguage.text3("复制链接", "Salin link", "Copy link")
        ).isEnabled = usable
        popup.menu.add(0, OVERFLOW_MENU_OPEN_BROWSER, 1,
            AccountSessionLanguage.text3("在浏览器打开", "Buka di browser", "Open in browser")
        ).isEnabled = usable
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                OVERFLOW_MENU_COPY_LINK -> {
                    if (url != null) copyCurrentPageLink(url)
                    true
                }
                OVERFLOW_MENU_OPEN_BROWSER -> {
                    if (url != null) openExternalUrl(url)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun copyCurrentPageLink(url: String) {
        val copied = runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("link", url))
        }.isSuccess
        if (copied) {
            Toast.makeText(
                this,
                AccountSessionLanguage.text3("链接已复制", "Link disalin", "Link copied"),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    /** gen12: Custom Tab with the same presentation as the OAuth tab. */
    private fun launchCustomTab(uri: Uri): Boolean {
        return try {
            val customTabPkg = runCatching {
                CustomTabsClient.getPackageName(this, null)
            }.getOrNull()
            val customTabsIntent = CustomTabsIntent.Builder()
                .setShowTitle(true)
                .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                .setInstantAppsEnabled(false)
                .build()
            if (!customTabPkg.isNullOrBlank()) {
                customTabsIntent.intent.`package` = customTabPkg
            }
            customTabsIntent.launchUrl(this, uri)
            true
        } catch (_: Throwable) {
            false
        }
    }

    // ---- gen12: native voice input + composer insertion ----

    private fun onVoiceButtonPressed() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startWebDictation()
        } else {
            voicePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /**
     * Runs the platform SpeechRecognizer with a small listening
     * dialog (live partial results). The final transcript is inserted
     * into the page composer via [insertComposerText] — never sent.
     * Recognition language follows the device locale (the native
     * layer's UI language only distinguishes en/zh; Adam's device
     * locale is his app language in practice).
     */
    private fun startWebDictation() {
        if (isFinishing || isDestroyed) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(
                this,
                AccountSessionLanguage.text("设备上没有可用的语音识别", "No speech recognizer is available on this device"),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        stopWebDictation()
        val statusView = TextView(this).apply {
            text = AccountSessionLanguage.text("正在聆听…", "Listening…")
            setPadding(dp(24), dp(16), dp(24), dp(8))
            textSize = 15f
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(AccountSessionLanguage.text("请说话", "Speak now"))
            .setView(statusView)
            .setNegativeButton(AccountSessionLanguage.text("取消", "Cancel")) { _, _ ->
                stopWebDictation()
            }
            .setOnCancelListener { stopWebDictation() }
            .create()
        webVoiceDialog = dialog
        val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        webRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                statusView.text = AccountSessionLanguage.text("正在聆听…", "Listening…")
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                val wasActive = webRecognizer === recognizer
                stopWebDictation()
                if (wasActive && error != SpeechRecognizer.ERROR_CLIENT) {
                    Toast.makeText(
                        this@AccountWebActivity,
                        AccountSessionLanguage.text("没有听清，请再试一次", "Didn't catch that — please try again"),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }

            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                stopWebDictation()
                if (text.isNotEmpty()) {
                    insertComposerText(text)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty()) {
                    statusView.text = partial
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        try {
            recognizer.startListening(intent)
            dialog.show()
        } catch (t: Throwable) {
            stopWebDictation()
            Toast.makeText(
                this,
                AccountSessionLanguage.text("无法启动语音识别", "Could not start voice recognition"),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun stopWebDictation() {
        try {
            webRecognizer?.destroy()
        } catch (_: Throwable) {
        }
        webRecognizer = null
        try {
            webVoiceDialog?.dismiss()
        } catch (_: Throwable) {
        }
        webVoiceDialog = null
    }

    /**
     * Insert text into the visible page's chat composer (popup first,
     * else the main view) WITHOUT sending. Called by the voice flow
     * and by the coordinator for queued share text. Safe to call from
     * any thread.
     */
    fun insertComposerText(text: String) {
        if (text.isBlank()) return
        runOnUiThread {
            val target = popupWebView ?: mainWebView ?: return@runOnUiThread
            try {
                target.evaluateJavascript(buildComposerInsertJs(text), null)
            } catch (_: Throwable) {
            }
        }
    }

    private fun buildComposerInsertJs(text: String): String {
        val quoted = JSONObject.quote(text)
        return """
            (() => {
              try {
                const text = $quoted;
                const isVis = (el) => {
                  if (!el) return false;
                  const r = el.getBoundingClientRect();
                  if (r.width < 40 || r.height < 8) return false;
                  const cs = getComputedStyle(el);
                  return cs.display !== 'none' && cs.visibility !== 'hidden';
                };
                const textareas = Array.from(document.querySelectorAll('textarea')).filter(isVis);
                const editables = Array.from(document.querySelectorAll('[contenteditable="true"], [contenteditable=""]')).filter(isVis);
                const el = textareas[textareas.length - 1] || editables[editables.length - 1];
                if (!el) return false;
                el.focus();
                if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') {
                  const start = typeof el.selectionStart === 'number' ? el.selectionStart : el.value.length;
                  const end = typeof el.selectionEnd === 'number' ? el.selectionEnd : el.value.length;
                  const glue = start > 0 && !/\s/.test(el.value.charAt(start - 1)) ? ' ' : '';
                  if (typeof el.setRangeText === 'function') {
                    el.setRangeText(glue + text, start, end, 'end');
                  } else {
                    el.value = el.value.slice(0, start) + glue + text + el.value.slice(end);
                  }
                  el.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: text }));
                } else {
                  const sel = window.getSelection();
                  let inserted = false;
                  try { inserted = document.execCommand('insertText', false, text); } catch (e) {}
                  if (!inserted && sel && sel.rangeCount) {
                    const range = sel.getRangeAt(0);
                    range.deleteContents();
                    range.insertNode(document.createTextNode(text));
                    range.collapse(false);
                    sel.removeAllRanges();
                    sel.addRange(range);
                  }
                  el.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: text }));
                }
                return true;
              } catch (e) { return false; }
            })();
        """.trimIndent()
    }

    private fun isSupportedAndroidProxyRule(rule: String): Boolean {
        if (rule.isEmpty() || rule.any { it.isWhitespace() } || rule.contains('@')) {
            return false
        }
        val lower = rule.lowercase()
        return lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("socks://") ||
            lower.startsWith("socks4://") ||
            lower.startsWith("socks5://")
    }

    private fun applyAndroidProxyIfNeeded(proxyUrl: String?, onReady: () -> Unit) {
        val cleaned = proxyUrl?.trim()?.trimEnd('/').orEmpty()
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            onReady()
            return
        }
        val executor = java.util.concurrent.Executor { r -> uiHandler.post(r) }
        try {
            if (isSupportedAndroidProxyRule(cleaned)) {
                val cfg = ProxyConfig.Builder()
                    .addProxyRule(cleaned)
                    .addBypassRule("localhost")
                    .addBypassRule("127.0.0.1")
                    .addBypassRule("[::1]")
                    .addBypassRule("tauri.localhost")
                    .addBypassRule("*.localhost")
                    .build()
                proxyOverrideApplied = true
                ProxyController.getInstance().setProxyOverride(cfg, executor) { onReady() }
            } else if (proxyOverrideApplied) {
                proxyOverrideApplied = false
                ProxyController.getInstance().clearProxyOverride(executor) { onReady() }
            } else {
                onReady()
            }
        } catch (_: Throwable) {
            proxyOverrideApplied = false
            onReady()
        }
    }

    private fun clearAndroidProxyOverride() {
        if (!proxyOverrideApplied || !WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            return
        }
        proxyOverrideApplied = false
        try {
            ProxyController.getInstance().clearProxyOverride({ it.run() }, {})
        } catch (_: Throwable) {
        }
    }

    // gen8.1 (audit #8): one file-chooser implementation shared by the
    // main WebView and the auth popup — popup pages (OAuth / verification
    // flows) previously had no picker at all, so their upload buttons
    // were dead.
    private fun handleShowFileChooser(
        webView: WebView,
        filePathCallback: ValueCallback<Array<Uri>>,
        fileChooserParams: WebChromeClient.FileChooserParams?,
    ): Boolean {
        val spec = currentSpec
        val owns = spec != null && AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId) &&
            ((webView === mainWebView && currentSpec === spec) || webView === popupWebView)
        if (!owns) {
            filePathCallback.onReceiveValue(null)
            return true
        }
        cancelPendingFileChooser()
        pendingFilePathCallback = filePathCallback
        val allowMultiple = fileChooserParams?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val primaryIntent = runCatching {
            fileChooserParams?.createIntent()?.apply {
                if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        }.getOrNull()
        if (primaryIntent != null && runCatching { fileChooserLauncher.launch(primaryIntent) }.isSuccess) {
            return true
        }
        val fallbackIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        if (runCatching { fileChooserLauncher.launch(fallbackIntent) }.isSuccess) {
            return true
        }
        cancelPendingFileChooser()
        return false
    }

    private fun ownsMainView(view: WebView, spec: AndroidAccountSessionSpec) =
        view === mainWebView && currentSpec === spec &&
            AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createBoundAuthPopup(
        spec: AndroidAccountSessionSpec,
        resultMsg: Message,
    ): Boolean {
        val popup = buildBoundPopup(spec) ?: return false
        val transport = resultMsg.obj as? WebView.WebViewTransport ?: run {
            destroyPopupWebView()
            return false
        }
        transport.webView = popup
        resultMsg.sendToTarget()
        return true
    }

    // gen8.1: a connector OAuth flow that the site launches as a plain
    // top-level navigation (no window.open) is run inside the bound popup
    // instead — the account session does not exist in the system browser,
    // and simply blocking the navigation made "Connect" buttons dead.
    private fun openOAuthPopup(spec: AndroidAccountSessionSpec, url: String) {
        val existing = popupWebView
        if (existing != null) {
            popupOAuthFlow = true
            existing.loadUrl(url)
            return
        }
        val popup = buildBoundPopup(spec) ?: return
        popupOAuthFlow = true
        popup.loadUrl(url)
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun buildBoundPopup(spec: AndroidAccountSessionSpec): WebView? {
        val popup = WebView(this)
        try {
            WebViewCompat.setProfile(popup, spec.uuid)
            if (WebViewCompat.getProfile(popup).name != spec.uuid) {
                popup.destroy()
                return null
            }
        } catch (ignored: Throwable) {
            popup.destroy()
            return null
        }

        popupInputEnabled = false
        popup.visibility = View.INVISIBLE
        popup.isFocusable = false
        popup.isFocusableInTouchMode = false
        popup.setOnTouchListener { _, _ -> !popupInputEnabled }

        configureAccountWebView(
            wv = popup,
            spec = spec,
            supportMultipleWindows = false,
            applyInitialSettings = true,
            isPopup = true,
        )

        popup.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                val scheme = request.url?.scheme?.lowercase() ?: ""
                val hasGesture = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) request.hasGesture() else false
                if (scheme !in setOf("http", "https", "about", "blob", "data")) {
                    if (hasGesture && scheme.isNotEmpty()) {
                        request.url?.toString()?.let { openExternalUrl(it) }
                    }
                    return true
                }
                if (!request.isForMainFrame) {
                    return false
                }
                if (view !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    return true
                }
                val isRedirect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) request.isRedirect else false
                return decideMainFrameOverride(view, spec, request.url, isRedirect, isPopup = true, hasGesture = hasGesture)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (view !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    return
                }
                // gen28: the popup never received the download hook, so
                // blobs minted in popup pages had no registry and no
                // in-frame capture at all. Same hook as the main view.
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runCatching {
                        WebViewCompat.addDocumentStartJavaScript(view, DOWNLOAD_HOOK_INIT_SCRIPT, setOf("*"))
                    }
                }
                spec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                    view.evaluateJavascript(tzScript, null)
                }
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                if (view !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    return
                }
                if (url == "about:blank") {
                    return
                }
                val boundName = try {
                    WebViewCompat.getProfile(view).name
                } catch (ignored: Throwable) {
                    ""
                }
                if (boundName != spec.uuid) {
                    destroyPopupWebView()
                    return
                }
                val uri = Uri.parse(url)
                if (!AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)) {
                    // gen8.1: off-host commits inside the popup are only
                    // legitimate while an OAuth round-trip is under way
                    // (recognised here as a second chance, in case the
                    // navigation decision ran before the flow was known).
                    if (!popupOAuthFlow && isOAuthAuthorizeUrl(uri)) {
                        popupOAuthFlow = true
                    }
                    if (!popupOAuthFlow) {
                        // Audit #1: a plain off-site target=_blank page —
                        // hand it to the system browser instead of
                        // letting it vanish with the popup.
                        destroyPopupWebView()
                        openExternalUrl(url)
                        return
                    }
                }
                val host = uri.host ?: ""
                popupDomainLabel.text = AccountSessionLanguage.text("认证域名 · $host", "Sign-in domain · $host")
                popupOverlayRoot.visibility = View.VISIBLE
                view.visibility = View.VISIBLE
                view.isFocusable = true
                view.isFocusableInTouchMode = true
                popupInputEnabled = true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (view !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    return
                }
                if (!popupOAuthFlow) return
                val uri = url?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return
                if (!AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)) return
                // gen8.1: the OAuth round-trip is back on the account
                // site. Callback-style pages close the popup (destroying
                // it reloads the opener, so the connector state shows);
                // other landing pages stay open for the user to read /
                // close — closing still refreshes the opener.
                val lower = url.lowercase()
                if (lower.contains("callback") || lower.contains("oauth") || lower.contains("connect")) {
                    uiHandler.postDelayed({
                        if (popupWebView === view) destroyPopupWebView()
                    }, 700)
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view === popupWebView) destroyPopupWebView()
                return true
            }
        }

        popup.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView?) {
                if (window === popupWebView) destroyPopupWebView()
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                uiHandler.post { handleWebPermissionRequest(request) }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingWebPermissionRequest === request) {
                    pendingWebPermissionRequest = null
                    pendingWebPermissionAllowedResources = null
                }
            }

            // gen8.1 (audit #8): uploads inside popup pages get the same
            // file picker as the main WebView.
            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams?,
            ): Boolean = handleShowFileChooser(webView, filePathCallback, fileChooserParams)
        }

        popupWebView = popup
        popupOAuthFlow = false
        popupDomainLabel.text = ""
        popupOverlayRoot.visibility = View.GONE
        popupWebContainer.removeAllViews()
        popupWebContainer.addView(
            popup,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        registerForContextMenu(popup)
        return popup
    }

    // gen8.1 (audit #9): basic long-press menu on images and links —
    // open externally / copy link / save image — which the account
    // WebView previously lacked entirely.
    override fun onCreateContextMenu(menu: ContextMenu, v: View, menuInfo: ContextMenu.ContextMenuInfo?) {
        super.onCreateContextMenu(menu, v, menuInfo)
        val wv = v as? WebView ?: return
        if (wv !== mainWebView && wv !== popupWebView) return
        val result = runCatching { wv.hitTestResult }.getOrNull() ?: return
        val extra = result.extra?.takeIf { it.isNotBlank() } ?: return
        contextMenuTargetUrl = extra
        contextMenuFromPopup = wv === popupWebView
        menu.setHeaderTitle(extra)
        when (result.type) {
            WebView.HitTestResult.IMAGE_TYPE, WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                menu.add(0, CTX_MENU_SAVE_IMAGE, 0, AccountSessionLanguage.text("保存图片", "Save image"))
                menu.add(0, CTX_MENU_OPEN_EXTERNAL, 1, AccountSessionLanguage.text("在浏览器打开", "Open externally"))
                menu.add(0, CTX_MENU_COPY_LINK, 2, AccountSessionLanguage.text("复制链接", "Copy link"))
            }
            WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                menu.add(0, CTX_MENU_OPEN_EXTERNAL, 0, AccountSessionLanguage.text("在浏览器打开", "Open externally"))
                menu.add(0, CTX_MENU_COPY_LINK, 1, AccountSessionLanguage.text("复制链接", "Copy link"))
            }
        }
    }

    override fun onContextItemSelected(item: MenuItem): Boolean {
        val url = contextMenuTargetUrl
        val spec = currentSpec
        when (item.itemId) {
            CTX_MENU_OPEN_EXTERNAL -> {
                if (url != null) openExternalUrl(url)
                return true
            }
            CTX_MENU_COPY_LINK -> {
                if (url != null) {
                    runCatching {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("link", url))
                    }
                }
                return true
            }
            CTX_MENU_SAVE_IMAGE -> {
                val view = if (contextMenuFromPopup) popupWebView else mainWebView
                if (url != null && view != null && spec != null) {
                    handleDownloadRequest(
                        view = view,
                        spec = spec,
                        url = url,
                        userAgent = view.settings.userAgentString,
                        contentDisposition = null,
                        mimeType = null,
                        isPopup = contextMenuFromPopup,
                    )
                }
                return true
            }
        }
        return super.onContextItemSelected(item)
    }

    fun revealCommittedSession(switchSeq: Long, viewInstanceId: Long, title: String) {
        val spec = currentSpec ?: return
        if (spec.switchSeq != switchSeq || spec.viewInstanceId != viewInstanceId) {
            return
        }
        val wv = mainWebView ?: return
        // gen8-B8: title arrives as "Provider · Name" — name goes on the
        // title line, the meta line keeps provider · Web · quota.
        updateHeader(spec, nameOverride = AccountSessionLanguage.localizeTitle(title).substringAfter(" \u00b7 ", AccountSessionLanguage.localizeTitle(title)))
        loadingView.visibility = View.GONE
        wv.visibility = View.VISIBLE
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        mainInputEnabled = true
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) startIdentityProbeLoop(spec)
        // gen11: the web watcher runs regardless of RESUMED — noticing a
        // finished reply while the activity is paused is its whole job.
        startWebWatchLoop(spec)
    }

    private fun stopIdentityProbeLoop() {
        identityProbeRunnable?.let { uiHandler.removeCallbacks(it) }
        identityProbeRunnable = null
        probeAwaitingConfirm = false
    }

    // gen11: web watcher. Unlike the identity probe this loop is NOT
    // stopped by onPause — its whole point is to notice a finished reply
    // while Adam is looking elsewhere. While a generation is in flight
    // the loop also keeps the WebView un-paused (see onPause), because
    // WebView.onPause() suspends the page's own JS and the answer would
    // never finish rendering. Keep-alive is capped (WEB_WATCH_KEEPALIVE_MS)
    // so an abandoned page cannot keep the renderer alive forever.
    // Detection only lives while this activity exists: once the session
    // views are released (page parked / activity destroyed) the loop
    // stops — a parked page runs no JS, so nothing can be detected.
    private fun isWebWatchHost(spec: AndroidAccountSessionSpec): Boolean {
        if (spec.providerId == "muse") return true
        val host = runCatching { Uri.parse(spec.entryUrl).host?.lowercase().orEmpty() }
            .getOrDefault("")
        return host == "muse.ai" || host.endsWith(".muse.ai")
    }

    private fun isActivityForeground(): Boolean =
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun startWebWatchLoop(spec: AndroidAccountSessionSpec) {
        stopWebWatchLoop()
        if (!isWebWatchHost(spec)) return
        webWatchPhase = 0
        webWatchSettleLen = -1
        webWatchSettleSinceMs = 0L
        webWatchGenStartMs = 0L
        webWatchApprovalPresentSig = null
        webWatchApprovalPresentStreak = 0
        webWatchApprovalAbsentStreak = 0
        webWatchApprovalEmittedSig = null
        webWatchApprovalLastEmitMs = 0L
        webWatchApprovalClearSent = false
        webWatchKeepAlivePaused = false
        val task = object : Runnable {
            override fun run() {
                if (webWatchRunnable !== this ||
                    !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)
                ) {
                    stopWebWatchLoop()
                    return
                }
                val wv = mainWebView
                if (wv == null) {
                    uiHandler.postDelayed(this, WEB_WATCH_POLL_MS)
                    return
                }
                // Keep-alive budget exhausted while backgrounded: pause
                // the view for real and stop watching (documented cap).
                if (webWatchPhase != 0 && !isActivityForeground() &&
                    webWatchGenStartMs > 0L &&
                    SystemClock.elapsedRealtime() - webWatchGenStartMs > WEB_WATCH_KEEPALIVE_MS
                ) {
                    if (!webWatchKeepAlivePaused) {
                        webWatchKeepAlivePaused = true
                        runCatching { wv.onPause() }
                    }
                    stopWebWatchLoop()
                    return
                }
                wv.evaluateJavascript(WEB_WATCH_READ_SCRIPT) { raw ->
                    if (webWatchRunnable !== this) return@evaluateJavascript
                    handleWebWatchRead(spec, raw)
                }
                uiHandler.postDelayed(this, WEB_WATCH_POLL_MS)
            }
        }
        webWatchRunnable = task
        uiHandler.postDelayed(task, 1200L)
    }

    private fun stopWebWatchLoop() {
        webWatchRunnable?.let { uiHandler.removeCallbacks(it) }
        webWatchRunnable = null
        webWatchPhase = 0
    }

    /** True while a generation is in flight — onPause must not suspend the page. */
    private fun webWatchKeepAliveActive(): Boolean =
        webWatchRunnable != null && webWatchPhase != 0

    private data class WebWatchRead(
        val streaming: Boolean,
        val lastLen: Int,
        val lastChangeMs: Long,
        val approvalKind: String?,
        val approvalSig: String?,
        val url: String,
    )

    private fun parseWebWatchRead(raw: String?): WebWatchRead? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            val decoded = org.json.JSONTokener(raw).nextValue() as? String ?: return null
            val obj = JSONObject(decoded)
            if (!obj.optBoolean("ok", false)) return null
            WebWatchRead(
                streaming = obj.optBoolean("streaming", false),
                lastLen = obj.optInt("lastLen", -1),
                lastChangeMs = obj.optLong("lastChange", 0L),
                approvalKind = obj.optString("approval", "").ifEmpty { null },
                approvalSig = obj.optString("approvalSig", "").ifEmpty { null },
                url = obj.optString("url", ""),
            )
        } catch (ignored: Throwable) {
            null
        }
    }

    private fun handleWebWatchRead(spec: AndroidAccountSessionSpec, raw: String?) {
        val read = parseWebWatchRead(raw) ?: return
        val now = SystemClock.elapsedRealtime()
        // gen20 approval edges (the gen11 rule re-emitted every 60s
        // while the signal persisted, so a false positive re-flagged
        // the account forever):
        //  - emit ONCE per distinct prompt fingerprint, only after the
        //    same fingerprint is seen on WEB_WATCH_APPROVAL_STREAK
        //    consecutive polls (a flickering render never fires);
        //  - when the signal has been absent for the same streak, emit
        //    ONE cleared event (the prompt was handled on the page);
        //  - while Adam is looking at the account (foreground) with no
        //    prompt present, emit cleared once per foreground stretch,
        //    so opening the account also retires a room item that an
        //    earlier activity instance raised.
        val sig = read.approvalSig
        if (read.approvalKind != null && sig != null) {
            webWatchApprovalAbsentStreak = 0
            if (sig == webWatchApprovalPresentSig) {
                webWatchApprovalPresentStreak++
            } else {
                webWatchApprovalPresentSig = sig
                webWatchApprovalPresentStreak = 1
            }
            if (webWatchApprovalPresentStreak >= WEB_WATCH_APPROVAL_STREAK &&
                sig != webWatchApprovalEmittedSig
            ) {
                webWatchApprovalEmittedSig = sig
                webWatchApprovalLastEmitMs = now
                AccountSessionCoordinator.emitWebWatchApproval(
                    spec,
                    read.approvalKind,
                    read.url,
                    isActivityForeground(),
                    sig,
                    reconfirm = false,
                )
            } else if (sig == webWatchApprovalEmittedSig &&
                now - webWatchApprovalLastEmitMs >= WEB_WATCH_APPROVAL_RECONFIRM_MS
            ) {
                // gen27: liveness re-confirmation for the same prompt —
                // refreshes the frontend's live registry without a new
                // system notification (Rust skips it for reconfirms).
                webWatchApprovalLastEmitMs = now
                AccountSessionCoordinator.emitWebWatchApproval(
                    spec,
                    read.approvalKind,
                    read.url,
                    isActivityForeground(),
                    sig,
                    reconfirm = true,
                )
            }
        } else {
            webWatchApprovalPresentSig = null
            webWatchApprovalPresentStreak = 0
            webWatchApprovalAbsentStreak++
            if (webWatchApprovalAbsentStreak >= WEB_WATCH_APPROVAL_STREAK) {
                if (webWatchApprovalEmittedSig != null) {
                    webWatchApprovalEmittedSig = null
                    AccountSessionCoordinator.emitWebWatchApprovalCleared(spec)
                } else if (isActivityForeground() && !webWatchApprovalClearSent) {
                    webWatchApprovalClearSent = true
                    AccountSessionCoordinator.emitWebWatchApprovalCleared(spec)
                }
            }
            if (!isActivityForeground()) {
                webWatchApprovalClearSent = false
            }
        }
        // Generation state machine with a stability settle (the gen-8
        // text-stability rule, applied to the web page): "finished" only
        // counts when the stop control is gone AND the last assistant
        // text has been unchanged for the settle window.
        if (read.streaming) {
            if (webWatchPhase == 0) webWatchGenStartMs = now
            webWatchPhase = 1
            webWatchSettleSinceMs = 0L
            webWatchSettleLen = read.lastLen
            return
        }
        if (webWatchPhase == 1) {
            webWatchPhase = 2
            webWatchSettleSinceMs = now
            webWatchSettleLen = read.lastLen
            return
        }
        if (webWatchPhase == 2) {
            if (read.lastLen != webWatchSettleLen) {
                webWatchSettleLen = read.lastLen
                webWatchSettleSinceMs = now
                return
            }
            val pageStableMs = System.currentTimeMillis() - read.lastChangeMs
            if (now - webWatchSettleSinceMs >= WEB_WATCH_SETTLE_MS &&
                pageStableMs >= WEB_WATCH_SETTLE_MS
            ) {
                webWatchPhase = 0
                webWatchGenStartMs = 0L
                AccountSessionCoordinator.emitWebWatchFinished(spec, isActivityForeground())
            }
        }
    }

    private data class ProbeData(
        val auth: Boolean,
        val loggedOut: Boolean,
        val typed: String,
        val email: String,
        val avatar: String,
        val quotaText: String,
        val quotaPct: Int?,
        val quotaDetailJson: String,
        val personaColor: String = "",
    )

    private fun buildProbeScript(spec: AndroidAccountSessionSpec): String {
        val isCustom = spec.providerId != "muse" && spec.providerId != "hark"
        if (!isCustom) return IDENTITY_PROBE_SCRIPT
        val customHost = runCatching { Uri.parse(spec.entryUrl).host?.lowercase().orEmpty() }.getOrDefault("")
        // GEN-27 (fold-in #3): true custom sites (providerId
        // "custom-…") get the restricted avatar capture — header
        // profile control or the site's own icon only, never
        // conversation images (see extractAvatarCustomSite).
        val siteFlag = if (spec.providerId.startsWith("custom-")) " window.__maamCustomSite = true;" else ""
        return "window.__maamIsCustom = true;$siteFlag window.__maamCustomHost = ${JSONObject.quote(customHost)};\n$IDENTITY_PROBE_SCRIPT"
    }

    private fun startIdentityProbeLoop(spec: AndroidAccountSessionSpec) {
        stopIdentityProbeLoop()
        val probeScript = buildProbeScript(spec)
        var consecutiveLoggedOut = 0
        var loggedOutReported = false
        val task = object : Runnable {
            override fun run() {
                if (!AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    stopIdentityProbeLoop()
                    return
                }
                val popup = popupWebView
                popup?.evaluateJavascript(probeScript) { raw ->
                    if (identityProbeRunnable !== this || popup !== popupWebView ||
                        !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) return@evaluateJavascript
                    parseProbeOutput(raw)?.let { parsed ->
                        if (parsed.typed.isNotEmpty()) {
                            capturedIdentityHint = parsed.typed
                        }
                    }
                }
                mainWebView?.evaluateJavascript(probeScript) { raw ->
                    if (identityProbeRunnable !== this ||
                        !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) return@evaluateJavascript
                    val parsed = parseProbeOutput(raw)
                    if (parsed != null) {
                        if (parsed.typed.isNotEmpty()) {
                            capturedIdentityHint = parsed.typed
                        }
                        if (parsed.auth) {
                            consecutiveLoggedOut = 0
                            probeAwaitingConfirm = false
                            loggedOutReported = false
                            val resolved = parsed.email.ifEmpty { capturedIdentityHint.orEmpty() }
                            if (parsed.quotaText.isNotEmpty() || parsed.quotaPct != null) {
                                updateHeaderMeta(
                                    spec,
                                    quotaOverride = parsed.quotaText.ifEmpty { null },
                                    quotaPctOverride = parsed.quotaPct,
                                )
                            }
                            AccountSessionCoordinator.emitIdentityDetected(
                                spec,
                                resolved,
                                parsed.avatar.ifEmpty { null },
                                parsed.quotaText.ifEmpty { null },
                                parsed.quotaPct,
                                parsed.quotaDetailJson.ifEmpty { null },
                                parsed.personaColor.ifEmpty { null },
                            )
                        } else if (parsed.loggedOut) {
                            consecutiveLoggedOut += 1
                            if (consecutiveLoggedOut == 1) {
                                probeAwaitingConfirm = true
                                uiHandler.removeCallbacks(this)
                                uiHandler.postDelayed(this, 350L)
                            } else if (consecutiveLoggedOut >= 2 && !loggedOutReported) {
                                probeAwaitingConfirm = false
                                loggedOutReported = true
                                AccountSessionCoordinator.emitSessionLoggedOut(spec)
                            } else {
                                probeAwaitingConfirm = false
                            }
                        } else {
                            consecutiveLoggedOut = 0
                            probeAwaitingConfirm = false
                        }
                    }
                }
                uiHandler.postDelayed(this, 4500L)
            }
        }
        identityProbeRunnable = task
        uiHandler.postDelayed(task, 250L)
    }

    private fun parseProbeOutput(raw: String?): ProbeData? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            val decoded = org.json.JSONTokener(raw).nextValue() as? String ?: return null
            val obj = JSONObject(decoded)
            val pctRaw = obj.optInt("quotaPct", -1)
            ProbeData(
                auth = obj.optBoolean("auth", false),
                loggedOut = obj.optBoolean("loggedOut", false),
                typed = obj.optString("typed", ""),
                email = obj.optString("email", ""),
                avatar = obj.optString("avatar", ""),
                quotaText = obj.optString("quotaText", ""),
                quotaPct = if (pctRaw in 0..100) pctRaw else null,
                quotaDetailJson = obj.optString("quotaDetail", ""),
                personaColor = obj.optString("personaColor", ""),
            )
        } catch (ignored: Throwable) {
            null
        }
    }

    fun closeAndFinishFromManager(keepPage: Boolean = false) {
        closingFromManager = true
        clearAndroidProxyOverride()
        releaseSessionViews(keepPage)
        if (!isFinishing) {
            finish()
        }
    }

    private fun returnToAccountList() {
        val spec = currentSpec
        closingFromManager = true
        clearAndroidProxyOverride()
        releaseSessionViews(keepPage = true)
        if (spec != null) {
            AccountSessionCoordinator.emitActivityClosed(spec.switchSeq, spec.viewInstanceId)
        }
        finish()
    }

    private fun cancelPendingFileChooser() {
        pendingFilePathCallback?.onReceiveValue(null)
        pendingFilePathCallback = null
    }

    private fun cancelPendingWebPermissionRequest() {
        pendingWebPermissionRequest?.let { req ->
            runCatching { req.deny() }
        }
        pendingWebPermissionRequest = null
        pendingWebPermissionAllowedResources = null
    }

    private fun hideFullscreenCustomView() {
        val view = customView ?: return
        val cb = customViewCallback
        customView = null
        customViewCallback = null
        fullscreenContainer.removeView(view)
        fullscreenContainer.visibility = View.GONE
        runCatching { cb?.onCustomViewHidden() }
    }

    private fun destroyPopupWebView() {
        val popup = popupWebView
        popupWebView = null
        val wasOAuthFlow = popupOAuthFlow
        popupOAuthFlow = false
        popupInputEnabled = false
        popupOverlayRoot.visibility = View.GONE
        popupDomainLabel.text = ""
        popupWebContainer.removeAllViews()
        popup?.setDownloadListener(null)
        popup?.removeJavascriptInterface(ANDROID_DOWNLOAD_BRIDGE_NAME)
        popup?.destroy()
        if (wasOAuthFlow) {
            // gen8.1: an OAuth round-trip (completed or cancelled) can
            // change the account page's state — e.g. a connector that is
            // now connected — so refresh the opener. During session
            // teardown mainWebView is already null and this is a no-op.
            runCatching { mainWebView?.reload() }
        }
    }

    /** Same reusability rule the parked-page cache applies (profile + host). */
    private fun isPageReusableFor(view: WebView, spec: AndroidAccountSessionSpec): Boolean {
        val uri = view.url?.let(Uri::parse) ?: return false
        if (!AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)) return false
        return runCatching {
            WebViewCompat.getProfile(view).name == spec.uuid
        }.getOrDefault(false)
    }

    private fun releaseSessionViews(keepPage: Boolean = false) {
        val spec = currentSpec
        val view = mainWebView
        // Retain the live page whenever it still belongs to this account's
        // profile and sits on an allowed host. The old strict check (last
        // committed authority must equal the current authority) discarded
        // the page — and forced a cold reload — whenever it was mid-
        // navigation or had legitimately moved to another allowed subdomain.
        val retain = keepPage && mainInputEnabled && popupWebView == null &&
            spec != null && view != null && isPageReusableFor(view, spec)
        activeSessionGeneration.incrementAndGet()
        cancelAllBlobTransfers()
        mainWebView = null
        currentSpec = null
        committedAuthority = null
        stopIdentityProbeLoop()
        stopWebWatchLoop()
        cancelPendingFileChooser()
        cancelPendingWebPermissionRequest()
        hideFullscreenCustomView()
        capturedIdentityHint = null
        mainInputEnabled = false
        destroyPopupWebView()
        mainWebContainer.removeAllViews()
        if (view == null) return
        view.setDownloadListener(null)
        view.removeJavascriptInterface(ANDROID_DOWNLOAD_BRIDGE_NAME)
        if (retain && spec != null) {
            view.visibility = View.INVISIBLE
            view.clearFocus()
            view.setOnTouchListener(null)
            view.webChromeClient = null
            RecentAccountPages.park(view, spec)
        } else {
            view.destroy()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureAccountWebView(
        wv: WebView,
        spec: AndroidAccountSessionSpec,
        supportMultipleWindows: Boolean,
        applyInitialSettings: Boolean,
        isPopup: Boolean,
    ) {
        runCatching {
            val cm = WebViewCompat.getProfile(wv).cookieManager
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, true)
        }
        // gen8-A5/A1: dark page background (no white flash) and, together
        // with the DayNight activity theme, a dark colour scheme for the
        // page itself; algorithmic darkening covers light-only sites.
        wv.setBackgroundColor(Color.parseColor("#0B0B0D"))
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            runCatching { WebSettingsCompat.setAlgorithmicDarkeningAllowed(wv.settings, true) }
        }
        if (applyInitialSettings) {
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                setSupportMultipleWindows(supportMultipleWindows)
                javaScriptCanOpenWindowsAutomatically = false
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = false
                useWideViewPort = true
                loadWithOverviewMode = true
                // gen8.1 (audit #4): pinch-zoom for dense desktop-style
                // pages — built-in controls on, on-screen +/- buttons off.
                builtInZoomControls = true
                displayZoomControls = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                val cleanUa = sanitizeAndroidUserAgent(userAgentString)
                if (cleanUa != userAgentString) {
                    userAgentString = cleanUa
                }
            }
            if (!isPopup && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(
                        wv,
                        QUOTA_HOOK_INIT_SCRIPT,
                        setOf(
                            "https://muse.ai",
                            "https://*.muse.ai",
                            "https://app.hark.com",
                            "https://*.hark.com",
                            "https://cue.im",
                            "https://*.cue.im",
                            "https://manus.im",
                            "https://*.manus.im",
                        ),
                    )
                }
            }
            spec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runCatching {
                        WebViewCompat.addDocumentStartJavaScript(
                            wv,
                            tzScript,
                            setOf("*"),
                        )
                    }
                }
            }
        }
        wv.addJavascriptInterface(blobBridge, ANDROID_DOWNLOAD_BRIDGE_NAME)
        wv.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            handleDownloadRequest(wv, spec, url, userAgent, contentDisposition, mimeType, isPopup)
        })
    }

    private fun handleWebPermissionRequest(request: PermissionRequest) {
        val spec = currentSpec
        if (spec == null || isFinishing || isDestroyed) {
            runCatching { request.deny() }
            return
        }
        val originTrusted = AccountSessionCoordinator.hostMatchesAllowed(request.origin, spec.allowedHosts)
        val requested = request.resources ?: emptyArray()
        val targetResources = ArrayList<String>()
        for (res in requested) {
            when (res) {
                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> targetResources.add(res)
                PermissionRequest.RESOURCE_AUDIO_CAPTURE,
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                    if (originTrusted) targetResources.add(res)
                }
            }
        }
        if (targetResources.isEmpty()) {
            runCatching { request.deny() }
            return
        }
        val missingPerms = ArrayList<String>()
        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in targetResources &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPerms.add(Manifest.permission.RECORD_AUDIO)
        }
        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in targetResources &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPerms.add(Manifest.permission.CAMERA)
        }
        if (missingPerms.isEmpty()) {
            runCatching { request.grant(targetResources.toTypedArray()) }
                .onFailure { runCatching { request.deny() } }
            return
        }
        cancelPendingWebPermissionRequest()
        pendingWebPermissionRequest = request
        pendingWebPermissionAllowedResources = targetResources.toTypedArray()
        mediaPermissionLauncher.launch(missingPerms.toTypedArray())
    }

    private fun decideMainFrameOverride(
        view: WebView,
        spec: AndroidAccountSessionSpec,
        uri: Uri,
        isRedirect: Boolean,
        isPopup: Boolean,
        hasGesture: Boolean = false,
    ): Boolean {
        val raw = uri.toString()
        if (isPopup && raw == "about:blank") {
            return false
        }
        if (raw == "about:srcdoc") {
            return false
        }
        if (raw.startsWith("blob:https://", ignoreCase = true)) {
            val innerUri = runCatching { Uri.parse(raw.substring(5)) }.getOrNull()
            val allowed = AccountSessionCoordinator.hostMatchesAllowed(innerUri, spec.allowedHosts)
            // gen8.1: a blob spawned by an OAuth page (provider origin)
            // must not kill the popup mid-flow; blocking the navigation
            // is enough (real downloads go through the download listener).
            if (!allowed && isPopup && !popupOAuthFlow) destroyPopupWebView()
            return !allowed
        }
        if (AccountSessionCoordinator.isGoogleOAuthHost(uri) && !spec.allowedHosts.any { it == "*" }) {
            if (isPopup) destroyPopupWebView()
            AccountSessionCoordinator.emitExternalAuthUnavailable(
                spec.switchSeq,
                spec.viewInstanceId,
                AccountSessionLanguage.text(
                    "Google OAuth 按政策需使用系统浏览器，请使用邮箱/手机号登录，或在账号设置中通过「导入 Cookie」载入登录态",
                    "Google OAuth requires the system browser. Sign in with email/phone or import cookies in Account Settings.",
                ),
                raw,
            )
            return true
        }
        if (shouldInterceptUrlAsDownload(uri, isRedirect)) {
            handleDownloadRequest(
                view = view,
                spec = spec,
                url = raw,
                userAgent = view.settings.userAgentString,
                contentDisposition = null,
                mimeType = null,
                isPopup = isPopup,
            )
            return true
        }
        val allowed = AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)
        if (!allowed && isPopup) {
            // gen8.1-FIX2: inside the auth popup, an OAuth authorize URL —
            // and any later https hop while that round-trip is under way
            // (provider login form, consent, 2FA) — must load in the
            // popup. Destroying the popup on the first off-host hop is
            // what made connector "Connect" buttons dead.
            if (isOAuthAuthorizeUrl(uri)) {
                popupOAuthFlow = true
                return false
            }
            if (popupOAuthFlow && uri.scheme.equals("https", ignoreCase = true)) {
                return false
            }
            // Audit #1: a plain off-site target=_blank link is not an
            // auth flow — hand it to the system browser (gesture-gated,
            // like gen8-A2) instead of letting it vanish with the popup.
            destroyPopupWebView()
            if (hasGesture) {
                val scheme = uri.scheme?.lowercase()
                if (scheme == "http" || scheme == "https") {
                    openExternalUrl(raw)
                }
            }
            return true
        }
        if (!allowed && !isPopup && isOAuthAuthorizeUrl(uri)) {
            // gen8.1-FIX2: connector OAuth launched as a top-level
            // navigation runs in the bound popup — not blocked, and not
            // kicked to the system browser, where the account session
            // does not exist.
            openOAuthPopup(spec, raw)
            return true
        }
        if (!allowed && hasGesture) {
            // gen8-A2: links the AI (or the page) offers that point off the
            // account site used to be swallowed here — the tap simply did
            // nothing. A real user tap now opens the system browser.
            // Non-gesture navigations (redirects/scripts) stay blocked.
            val scheme = uri.scheme?.lowercase()
            if (scheme == "http" || scheme == "https") {
                openExternalUrl(raw)
            }
        }
        return !allowed
    }

    // gen8.1: recognises OAuth/OIDC authorize endpoints — well-known
    // provider hosts plus generic authorize-path / response_type
    // markers — so connector connect flows can be told apart from plain
    // off-site links. (accounts.google.com is deliberately absent: the
    // Google carve-out above handles it — Google blocks WebView sign-in
    // by policy.)
    private fun isOAuthAuthorizeUrl(uri: Uri): Boolean {
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path?.lowercase() ?: ""
        val knownHost = when (host) {
            "github.com" -> path.startsWith("/login/oauth/")
            "gitlab.com", "bitbucket.org" -> path.contains("/oauth/")
            "login.microsoftonline.com" -> path.contains("/oauth2")
            "appleid.apple.com" -> path.startsWith("/auth/")
            "discord.com" -> path.startsWith("/oauth2/")
            "slack.com" -> path.startsWith("/oauth")
            else -> false
        }
        if (knownHost) return true
        if (path.contains("/oauth/authorize") || path.contains("/oauth2/authorize") ||
            path.contains("/login/oauth") || (path.contains("oauth") && path.contains("authorize"))
        ) {
            return true
        }
        val query = uri.query?.lowercase() ?: ""
        return query.contains("response_type=code") && query.contains("client_id=")
    }

    private fun handleDownloadRequest(
        view: WebView,
        spec: AndroidAccountSessionSpec,
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        isPopup: Boolean,
    ) {
        if (url.isNullOrBlank()) return
        if (currentSpec !== spec || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
            return
        }
        val gen = activeSessionGeneration.get()
        // gen28: remember this request so a failure banner can offer a
        // working retry instead of a dead end. Cleared on success.
        lastFailedDownload = PendingDownloadRequest(spec, url, userAgent, contentDisposition, mimeType, isPopup)
        if (isPopup && popupOverlayRoot.visibility != View.VISIBLE && !url.startsWith("blob:", ignoreCase = true)) {
            destroyPopupWebView()
        }
        when {
            url.startsWith("blob:", ignoreCase = true) -> {
                // gen28: the in-frame auto capture (DOWNLOAD_HOOK v2)
                // may already be streaming — or have saved — this exact
                // blob URL. Starting the legacy main-frame script too
                // would double-download at best and "Failed to fetch"
                // at worst (opaque-frame blobs). A FAILED auto capture
                // falls through to the legacy path as a second attempt.
                val autoState = synchronized(blobLock) { blobAutoTransfers[url] }
                val autoFresh = autoState != null &&
                    System.currentTimeMillis() - autoState.startedAtMs < 30_000L
                if (autoState != null && autoFresh && autoState.status != 2) {
                    showDownloadStatus(
                        AccountSessionLanguage.text3("正在下载…", "Sedang mengunduh…", "Downloading…"),
                        canOpen = false, showDir = false, isError = false, autoHide = false,
                    )
                } else {
                    val defaultName = sanitizeDownloadFilename(
                        parseContentDispositionFilename(contentDisposition),
                        mimeType,
                    )
                    startBlobDownload(view, gen, url, defaultName, mimeType, isPopup)
                }
            }
            url.startsWith("data:", ignoreCase = true) -> {
                startDataDownload(gen, url, contentDisposition, mimeType)
            }
            url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true) -> {
                val guessed = parseContentDispositionFilename(contentDisposition)
                    ?: runCatching { URLUtil.guessFileName(url, contentDisposition, mimeType) }.getOrNull()
                val initialName = sanitizeDownloadFilename(guessed, mimeType)
                val profileCookies = runCatching {
                    WebViewCompat.getProfile(view).cookieManager
                }.getOrNull()
                val refererUrl = view.url
                val effectiveUa = userAgent?.takeIf { it.isNotBlank() } ?: view.settings.userAgentString
                startHttpDownload(
                    sessionGen = gen,
                    spec = spec,
                    rawUrl = url,
                    initialName = initialName,
                    declaredMime = mimeType,
                    userAgent = effectiveUa,
                    refererUrl = refererUrl,
                    profileCookieManager = profileCookies,
                )
            }
            else -> {
                showDownloadStatus(
                    AccountSessionLanguage.text3(
                        "暂不支持此下载链接",
                        "Jenis tautan ini belum bisa diunduh dari aplikasi.",
                        "This kind of link cannot be downloaded in the app yet.",
                    ),
                    canOpen = false, showDir = false, isError = true, autoHide = true,
                )
            }
        }
    }

    private fun resolveJavaNetProxy(proxyUrl: String?): Proxy? {
        val cleaned = proxyUrl?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        return runCatching {
            val u = Uri.parse(cleaned)
            val scheme = u.scheme?.lowercase().orEmpty()
            val host = u.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val port = if (u.port > 0) u.port else return@runCatching null
            when (scheme) {
                "http", "https" -> Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
                "socks", "socks4", "socks5" -> Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
                else -> null
            }
        }.getOrNull()
    }

    private fun startHttpDownload(
        sessionGen: Long,
        spec: AndroidAccountSessionSpec,
        rawUrl: String,
        initialName: String,
        declaredMime: String?,
        userAgent: String,
        refererUrl: String?,
        profileCookieManager: android.webkit.CookieManager?,
    ) {
        val downloadProxy = resolveJavaNetProxy(spec.proxyUrl)
        showDownloadStatus(
            AccountSessionLanguage.text("正在下载：$initialName…", "Downloading $initialName…"),
            canOpen = false, showDir = false, isError = false, autoHide = false,
        )
        downloadExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                val initialParsed = URL(rawUrl)
                var currentUrl = initialParsed
                var activeConn: HttpURLConnection? = null
                for (hop in 0 until 10) {
                    val scheme = currentUrl.protocol.lowercase()
                    if (scheme != "https" && scheme != "http") {
                        throw IllegalArgumentException(AccountSessionLanguage.text("不支持的下载地址协议", "Unsupported download URL protocol"))
                    }
                    val rawConn = if (downloadProxy != null) {
                        currentUrl.openConnection(downloadProxy)
                    } else {
                        currentUrl.openConnection()
                    }
                    val c = (rawConn as HttpURLConnection).apply {
                        connectTimeout = 20_000
                        readTimeout = 60_000
                        instanceFollowRedirects = false
                        if (userAgent.isNotEmpty()) setRequestProperty("User-Agent", userAgent)
                        // gen8-A1: cookies were previously attached only
                        // for same-site/allowed hosts, so files served
                        // from CDN hosts arrived unauthenticated and the
                        // download failed. getCookie(url) only returns
                        // that host's own cookies — safe to always send.
                        profileCookieManager?.getCookie(currentUrl.toString())
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { setRequestProperty("Cookie", it) }
                        if (!refererUrl.isNullOrBlank()) {
                            setRequestProperty("Referer", refererUrl)
                        }
                    }
                    val code = c.responseCode
                    if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                        code == HttpURLConnection.HTTP_MOVED_TEMP ||
                        code == HttpURLConnection.HTTP_SEE_OTHER ||
                        code == 307 ||
                        code == 308
                    ) {
                        val loc = c.getHeaderField("Location")
                        c.disconnect()
                        if (loc.isNullOrBlank()) throw IllegalStateException(AccountSessionLanguage.text("下载重定向缺少目标地址", "Download redirect missing target URL"))
                        currentUrl = URL(currentUrl, loc)
                        continue
                    }
                    activeConn = c
                    break
                }
                conn = activeConn ?: throw IllegalStateException(AccountSessionLanguage.text("下载重定向次数过多", "Too many download redirects"))
                val status = conn.responseCode
                if (status !in 200..299) {
                    throw IllegalStateException(AccountSessionLanguage.text("服务器返回错误状态（HTTP $status）", "Server error (HTTP $status)"))
                }
                val contentDisp = conn.getHeaderField("Content-Disposition")
                val serverMime = conn.contentType ?: declaredMime
                val rawName = parseContentDispositionFilename(contentDisp)
                    ?: runCatching { URLUtil.guessFileName(currentUrl.toString(), contentDisp, serverMime) }.getOrNull()
                    ?: initialName
                val finalName = sanitizeDownloadFilename(rawName, serverMime)
                val finalMime = resolveMimeType(finalName, serverMime)
                val saved = conn.inputStream.use { input ->
                    saveStreamToPublicDownloads(finalName, finalMime) { out ->
                        copyStreamWithCheck(input, out, sessionGen)
                    }
                }
                onDownloadCompleted(sessionGen, saved)
            } catch (t: Throwable) {
                onDownloadFailed(sessionGen, t.message ?: AccountSessionLanguage.text("网络下载失败", "Network download failed"))
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun startDataDownload(
        sessionGen: Long,
        dataUrl: String,
        contentDisposition: String?,
        declaredMime: String?,
    ) {
        val commaIdx = dataUrl.indexOf(',')
        if (commaIdx <= 5) {
            showDownloadStatus(
                AccountSessionLanguage.text3(
                    "无效的数据下载链接",
                    "Tautan unduhannya tidak valid.",
                    "Invalid data download link",
                ),
                canOpen = false, showDir = false, isError = true, autoHide = true, canRetry = lastFailedDownload != null,
            )
            return
        }
        val meta = dataUrl.substring(5, commaIdx)
        val payload = dataUrl.substring(commaIdx + 1)
        val isBase64 = meta.split(';').any { it.trim().equals("base64", ignoreCase = true) }
        val dataMime = meta.substringBefore(';').trim().ifEmpty { declaredMime ?: "application/octet-stream" }
        val fileName = sanitizeDownloadFilename(parseContentDispositionFilename(contentDisposition), dataMime)
        showDownloadStatus(
            AccountSessionLanguage.text("正在保存：$fileName…", "Saving $fileName…"),
            canOpen = false, showDir = false, isError = false, autoHide = false,
        )
        downloadExecutor.execute {
            try {
                val bytes = if (isBase64) {
                    Base64.decode(payload, Base64.DEFAULT)
                } else {
                    URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.UTF_8)
                }
                val finalMime = resolveMimeType(fileName, dataMime)
                val saved = saveStreamToPublicDownloads(fileName, finalMime) { out ->
                    out.write(bytes)
                }
                onDownloadCompleted(sessionGen, saved)
            } catch (t: Throwable) {
                onDownloadFailed(sessionGen, t.message ?: AccountSessionLanguage.text("保存数据失败", "Failed to save data"))
            }
        }
    }

    private fun startBlobDownload(
        view: WebView,
        sessionGen: Long,
        blobUrl: String,
        defaultName: String,
        mimeType: String?,
        isPopup: Boolean,
    ) {
        val token = UUID.randomUUID().toString()
        synchronized(blobLock) {
            pendingBlobTokens[token] = BlobInitMeta(
                generation = sessionGen,
                defaultName = defaultName,
                fallbackMime = mimeType?.trim().orEmpty(),
            )
        }
        showDownloadStatus(
            AccountSessionLanguage.text("正在下载：$defaultName…", "Downloading $defaultName…"),
            canOpen = false, showDir = false, isError = false, autoHide = false,
        )
        val quotedToken = JSONObject.quote(token)
        val quotedUrl = JSONObject.quote(blobUrl)
        val js = """
            (() => {
              const token = $quotedToken;
              const blobUrl = $quotedUrl;
              const bridge = window.$ANDROID_DOWNLOAD_BRIDGE_NAME;
              if (!bridge) return;
              (async () => {
                try {
                  // gen28: the in-frame auto capture owns this URL —
                  // stay out of its way (its completion/failure drives
                  // the banner).
                  try { if (bridge.isBlobAutoTransferActive(blobUrl)) return; } catch (_) {}
                  const last = window.__maamLastDownload;
                  const hintName = (last && Date.now() - last.ts < 15000 && (!last.url || last.url === blobUrl))
                    ? (last.name || '')
                    : '';
                  // gen8-A1: prefer the createObjectURL registry — a
                  // direct fetch() of a blob: URL minted in another frame
                  // rejects with "Failed to fetch" even though the bytes
                  // are right here in the page.
                  // gen28: also scan same-origin child frames' registries
                  // (cross-origin frames throw on access and are skipped;
                  // their own in-frame capture covers them).
                  let blob = null;
                  const findIn = (w) => {
                    try {
                      const reg = w.__maamBlobRegistry;
                      if (reg && reg[blobUrl] instanceof Blob) return reg[blobUrl];
                    } catch (_) {}
                    try {
                      for (let i = 0; i < w.frames.length; i++) {
                        const hit = findIn(w.frames[i]);
                        if (hit) return hit;
                      }
                    } catch (_) {}
                    return null;
                  };
                  blob = findIn(window);
                  if (!blob) {
                    const res = await fetch(blobUrl);
                    if (!res.ok) throw new Error('HTTP ' + res.status);
                    blob = await res.blob();
                  }
                  const mime = blob.type || '';
                  bridge.beginBlobDownload(token, hintName, mime, blobUrl);
                  const chunkSize = 384 * 1024;
                  let offset = 0;
                  while (offset < blob.size) {
                    const slice = blob.slice(offset, offset + chunkSize);
                    const buf = await slice.arrayBuffer();
                    const bytes = new Uint8Array(buf);
                    let binary = '';
                    const step = 0x8000;
                    for (let i = 0; i < bytes.length; i += step) {
                      binary += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
                    }
                    bridge.appendBlobChunk(token, btoa(binary));
                    offset += chunkSize;
                  }
                  bridge.finishBlobDownload(token, ${if (isPopup) "true" else "false"});
                } catch (e) {
                  // gen28: report a stable CODE, never the raw JS error
                  // text — "Failed to fetch" in the banner was this
                  // e.message leaking through verbatim.
                  try {
                    bridge.failBlobDownload(token, 'blob_read_failed', ${if (isPopup) "true" else "false"});
                  } catch (_) {}
                }
              })();
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    private inner class AndroidBlobDownloadBridge {
        // gen28: called synchronously from the in-frame click capture,
        // before the browser's download machinery can hand the same
        // blob URL to the DownloadListener.
        @JavascriptInterface
        fun markBlobAutoTransfer(url: String, token: String) {
            if (url.isBlank() || token.isBlank()) return
            synchronized(blobLock) {
                blobAutoTransfers[url] = BlobAutoState(token, System.currentTimeMillis(), 0)
            }
        }

        // gen28: the legacy main-frame script asks whether the in-frame
        // capture already owns this URL (streaming or saved).
        @JavascriptInterface
        fun isBlobAutoTransferActive(url: String): Boolean {
            val now = System.currentTimeMillis()
            synchronized(blobLock) {
                val st = blobAutoTransfers[url] ?: return false
                return (st.status == 0 || st.status == 1) && now - st.startedAtMs < 30_000L
            }
        }

        @JavascriptInterface
        fun beginBlobDownload(token: String, hintName: String, mimeType: String, sourceUrl: String) {
            // gen28: frame-captured transfers arrive with a token the
            // native side never pre-registered — synthesize their meta
            // instead of dropping the download on the floor.
            val meta = synchronized(blobLock) {
                val m = pendingBlobTokens.remove(token) ?: BlobInitMeta(
                    generation = activeSessionGeneration.get(),
                    defaultName = hintName.trim().ifEmpty { "download" },
                    fallbackMime = mimeType.trim(),
                )
                if (m.generation != activeSessionGeneration.get()) return
                m
            }
            val effectiveMime = mimeType.trim().ifEmpty { meta.fallbackMime }
            val resolvedName = sanitizeDownloadFilename(
                hintName.trim().ifEmpty { meta.defaultName },
                effectiveMime,
            )
            val tmpDir = File(applicationContext.cacheDir, "dl_tmp").apply { mkdirs() }
            val tempFile = File(tmpDir, "blob_${UUID.randomUUID()}.part")
            try {
                val fos = FileOutputStream(tempFile)
                val session = BlobTransferSession(
                    token = token,
                    generation = meta.generation,
                    defaultName = resolvedName,
                    tempFile = tempFile,
                    stream = fos,
                    mimeType = effectiveMime,
                    hintName = hintName.trim(),
                    sourceUrl = sourceUrl.trim(),
                )
                if (sourceUrl.isNotBlank()) {
                    // gen28: a frame-captured download had no
                    // DownloadListener pass, so seed the retry record
                    // here — a failure must still offer a retry that
                    // re-runs the (legacy) download for this URL.
                    currentSpec?.let { spec ->
                        lastFailedDownload = PendingDownloadRequest(
                            spec = spec,
                            url = sourceUrl.trim(),
                            userAgent = null,
                            contentDisposition = null,
                            mimeType = effectiveMime,
                            isPopup = false,
                        )
                    }
                }
                synchronized(blobLock) {
                    if (meta.generation != activeSessionGeneration.get()) {
                        runCatching { fos.close() }
                        tempFile.delete()
                        return
                    }
                    activeBlobSessions[token] = session
                }
                uiHandler.post {
                    if (activeSessionGeneration.get() == meta.generation) {
                        showDownloadStatus(
                            AccountSessionLanguage.text("正在下载：$resolvedName…", "Downloading $resolvedName…"),
                            canOpen = false, showDir = false, isError = false, autoHide = false,
                        )
                    }
                }
            } catch (t: Throwable) {
                tempFile.delete()
                onDownloadFailed(meta.generation, t.message ?: AccountSessionLanguage.text("无法创建临时下载文件", "Failed to create temporary download file"))
            }
        }

        @JavascriptInterface
        fun appendBlobChunk(token: String, base64Chunk: String) {
            val session = synchronized(blobLock) { activeBlobSessions[token] } ?: return
            if (session.generation != activeSessionGeneration.get()) {
                abortBlobSession(token)
                return
            }
            try {
                val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
                synchronized(blobLock) {
                    val active = activeBlobSessions[token] ?: return
                    if (active.generation != activeSessionGeneration.get()) {
                        activeBlobSessions.remove(token)
                        runCatching { active.stream.close() }
                        active.tempFile.delete()
                        return
                    }
                    if (active.totalBytes + bytes.size > MAX_BLOB_DOWNLOAD_BYTES) {
                        activeBlobSessions.remove(token)
                        runCatching { active.stream.close() }
                        active.tempFile.delete()
                        onDownloadFailed(active.generation, AccountSessionLanguage.text("文件超过 256MB 大小限制", "File exceeds 256MB limit"))
                        return
                    }
                    active.stream.write(bytes)
                    active.totalBytes += bytes.size
                }
            } catch (t: Throwable) {
                abortBlobSession(token)
                onDownloadFailed(session.generation, t.message ?: AccountSessionLanguage.text("写入下载分片失败", "Failed to write download chunk"))
            }
        }

        @JavascriptInterface
        fun finishBlobDownload(token: String, closeHiddenPopup: Boolean) {
            val session = synchronized(blobLock) { activeBlobSessions.remove(token) } ?: return
            runCatching {
                session.stream.flush()
                session.stream.close()
            }
            if (closeHiddenPopup) {
                uiHandler.post {
                    if (popupOverlayRoot.visibility != View.VISIBLE) {
                        destroyPopupWebView()
                    }
                }
            }
            if (session.generation != activeSessionGeneration.get()) {
                session.tempFile.delete()
                return
            }
            val finalName = sanitizeDownloadFilename(
                session.hintName.ifEmpty { session.defaultName },
                session.mimeType,
            )
            val finalMime = resolveMimeType(finalName, session.mimeType)
            downloadExecutor.execute {
                try {
                    val saved = FileInputStream(session.tempFile).use { input ->
                        saveStreamToPublicDownloads(finalName, finalMime) { out ->
                            copyStreamWithCheck(input, out, session.generation)
                        }
                    }
                    if (session.sourceUrl.isNotBlank()) {
                        synchronized(blobLock) {
                            blobAutoTransfers[session.sourceUrl]?.let { it.status = 1 }
                        }
                    }
                    onDownloadCompleted(session.generation, saved)
                } catch (t: Throwable) {
                    if (session.sourceUrl.isNotBlank()) {
                        synchronized(blobLock) {
                            blobAutoTransfers[session.sourceUrl]?.let { it.status = 2 }
                        }
                    }
                    onDownloadFailed(session.generation, t.message ?: AccountSessionLanguage.text("导出文件失败", "Failed to export file"))
                } finally {
                    session.tempFile.delete()
                }
            }
        }

        @JavascriptInterface
        fun failBlobDownload(token: String, reason: String, closeHiddenPopup: Boolean) {
            // gen28: a failed capture frees the URL so a later
            // DownloadListener pass may retry via the legacy path.
            synchronized(blobLock) {
                for ((_, st) in blobAutoTransfers) {
                    if (st.token == token) st.status = 2
                }
            }
            val gen = abortBlobSession(token) ?: synchronized(blobLock) {
                pendingBlobTokens.remove(token)?.generation
            }
            if (closeHiddenPopup) {
                uiHandler.post {
                    if (popupOverlayRoot.visibility != View.VISIBLE) {
                        destroyPopupWebView()
                    }
                }
            }
            if (gen != null) {
                onDownloadFailed(gen, reason.ifBlank { AccountSessionLanguage.text("下载失败", "Download failed") })
            }
        }
    }

    private fun abortBlobSession(token: String): Long? {
        val session = synchronized(blobLock) { activeBlobSessions.remove(token) } ?: return null
        runCatching { session.stream.close() }
        session.tempFile.delete()
        return session.generation
    }

    private fun cancelAllBlobTransfers() {
        val sessions = synchronized(blobLock) {
            pendingBlobTokens.clear()
            activeBlobSessions.values.toList().also { activeBlobSessions.clear() }
        }
        for (s in sessions) {
            runCatching { s.stream.close() }
            s.tempFile.delete()
        }
    }

    private fun copyStreamWithCheck(input: InputStream, output: OutputStream, sessionGen: Long) {
        val buf = ByteArray(16 * 1024)
        while (true) {
            if (Thread.currentThread().isInterrupted || sessionGen != activeSessionGeneration.get()) {
                throw InterruptedException(AccountSessionLanguage.text("会话已切换", "Session switched"))
            }
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
        }
        output.flush()
    }

    private fun saveStreamToPublicDownloads(
        filename: String,
        mimeType: String,
        writer: (OutputStream) -> Unit,
    ): SavedDownloadResult {
        val ctx = applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, filename)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException(AccountSessionLanguage.text("无法创建系统下载目录文件", "Unable to create file in Downloads"))
            try {
                resolver.openOutputStream(itemUri, "w")?.use { out ->
                    writer(out)
                } ?: throw IllegalStateException(AccountSessionLanguage.text("无法写入系统下载文件", "Unable to write file to Downloads"))
                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                runCatching { resolver.update(itemUri, doneValues, null, null) }
                val actualName = runCatching {
                    resolver.query(itemUri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { cursor ->
                            if (cursor.moveToFirst()) cursor.getString(0) else null
                        }
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: filename
                return SavedDownloadResult(
                    filename = actualName,
                    mimeType = mimeType,
                    openUri = itemUri,
                    publicDownloads = true,
                    fallbackDir = null,
                )
            } catch (t: Throwable) {
                runCatching { resolver.delete(itemUri, null, null) }
                throw t
            }
        }

        val publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val tryPublic = runCatching {
            if (!publicDir.exists()) publicDir.mkdirs()
            val outFile = createUniqueFile(publicDir, filename)
            try {
                FileOutputStream(outFile).use { out -> writer(out) }
            } catch (t: Throwable) {
                outFile.delete()
                throw t
            }
            MediaScannerConnection.scanFile(ctx, arrayOf(outFile.absolutePath), arrayOf(mimeType), null)
            val uri = runCatching {
                FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", outFile)
            }.getOrNull()
            SavedDownloadResult(
                filename = outFile.name,
                mimeType = mimeType,
                openUri = uri,
                publicDownloads = true,
                fallbackDir = publicDir,
            )
        }.getOrNull()
        if (tryPublic != null) return tryPublic

        val fallbackDir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(ctx.filesDir, "Download")
        if (!fallbackDir.exists()) fallbackDir.mkdirs()
        val fallbackFile = createUniqueFile(fallbackDir, filename)
        try {
            FileOutputStream(fallbackFile).use { out -> writer(out) }
        } catch (t: Throwable) {
            fallbackFile.delete()
            throw t
        }
        return SavedDownloadResult(
            filename = fallbackFile.name,
            mimeType = mimeType,
            openUri = null,
            publicDownloads = false,
            fallbackDir = fallbackDir,
        )
    }

    private fun createUniqueFile(dir: File, filename: String): File {
        var candidate = File(dir, filename)
        if (!candidate.exists()) return candidate
        val dot = filename.lastIndexOf('.')
        val stem = if (dot > 0) filename.substring(0, dot) else filename
        val ext = if (dot > 0) filename.substring(dot) else ""
        var counter = 1
        while (candidate.exists() && counter < 1000) {
            candidate = File(dir, "$stem ($counter)$ext")
            counter += 1
        }
        return candidate
    }

    private fun onDownloadCompleted(sessionGen: Long, saved: SavedDownloadResult) {
        uiHandler.post {
            if (isFinishing || isDestroyed || sessionGen != activeSessionGeneration.get()) return@post
            lastFailedDownload = null
            lastDownloadedUri = saved.openUri
            lastDownloadedMime = saved.mimeType
            lastDownloadedFallbackDir = saved.fallbackDir
            val prefix = if (saved.publicDownloads) {
                AccountSessionLanguage.text("已保存到「下载」：", "Saved to Downloads: ")
            } else {
                AccountSessionLanguage.text("已保存（应用下载目录）：", "Saved to app downloads: ")
            }
            showDownloadStatus(
                text = "$prefix${saved.filename}",
                canOpen = saved.openUri != null,
                showDir = saved.publicDownloads,
                isError = false,
                autoHide = true,
            )
            // gen8-A1: let the frontend index this file into Media Vault.
            currentSpec?.let { spec ->
                AccountSessionCoordinator.emitDownloadCompleted(spec, saved.filename, saved.mimeType)
            }
        }
    }

    // gen28: raw error text NEVER reaches the banner. JS TypeErrors
    // ("Failed to fetch"), Java exception messages and server codes are
    // mapped here to a friendly explanation in the app's language, with
    // the retry button as the way forward. (The pre-gen28 banner showed
    // the JS message verbatim: "Download failed: Failed to fetch".)
    private fun friendlyDownloadError(reason: String): String {
        val r = reason.trim()
        val httpMatch = Regex("""HTTP\s+(\d{3})""").find(r)
        return when {
            r == "blob_read_failed" || r.contains("Failed to fetch", ignoreCase = true) ||
                r.contains("blob", ignoreCase = true) && r.contains("fail", ignoreCase = true) ->
                AccountSessionLanguage.text3(
                    "无法从页面读取该文件，请重试",
                    "Berkasnya tidak bisa diambil dari halaman. Coba unduh lagi.",
                    "The file could not be read from the page. Try downloading again.",
                )
            httpMatch != null -> {
                val code = httpMatch.groupValues[1]
                AccountSessionLanguage.text3(
                    "服务器拒绝了下载（HTTP $code），请稍后重试",
                    "Server menolak unduhan ini (kode $code). Coba lagi nanti.",
                    "The server refused this download (HTTP $code). Try again later.",
                )
            }
            r.contains("256MB") || r.contains("大小限制") ->
                AccountSessionLanguage.text3(
                    "文件超过 256MB 上限，无法下载",
                    "Berkasnya lebih besar dari batas 256 MB.",
                    "The file exceeds the 256 MB limit.",
                )
            r.contains("会话已切换") || r.contains("Session switched", ignoreCase = true) ->
                AccountSessionLanguage.text3(
                    "会话已切换，下载已取消",
                    "Sesinya berganti, unduhan dibatalkan.",
                    "The session changed, so the download was cancelled.",
                )
            r.contains("协议") || r.contains("protocol", ignoreCase = true) ->
                AccountSessionLanguage.text3(
                    "暂不支持此下载链接",
                    "Jenis tautan ini belum bisa diunduh dari aplikasi.",
                    "This kind of link cannot be downloaded in the app yet.",
                )
            else ->
                AccountSessionLanguage.text3(
                    "下载失败，请检查网络后重试",
                    "Unduhan gagal. Periksa koneksi internet lalu coba lagi.",
                    "Download failed. Check your connection and try again.",
                )
        }
    }

    private fun onDownloadFailed(sessionGen: Long, reason: String) {
        uiHandler.post {
            if (isFinishing || isDestroyed || sessionGen != activeSessionGeneration.get()) return@post
            lastDownloadedUri = null
            showDownloadStatus(
                text = friendlyDownloadError(reason),
                canOpen = false,
                showDir = false,
                isError = true,
                autoHide = false,
                canRetry = lastFailedDownload != null,
            )
        }
    }

    private fun retryLastDownload() {
        val pending = lastFailedDownload ?: return
        val view = if (pending.isPopup) {
            popupWebView ?: mainWebView
        } else {
            mainWebView
        } ?: return
        // Only meaningful while the same session is on screen; the
        // handler itself re-validates spec currency.
        if (currentSpec !== pending.spec) {
            hideDownloadBanner()
            return
        }
        hideDownloadBanner()
        handleDownloadRequest(
            view = view,
            spec = pending.spec,
            url = pending.url,
            userAgent = pending.userAgent,
            contentDisposition = pending.contentDisposition,
            mimeType = pending.mimeType,
            isPopup = pending.isPopup,
        )
    }

    private fun showDownloadStatus(
        text: String,
        canOpen: Boolean,
        showDir: Boolean,
        isError: Boolean,
        autoHide: Boolean,
        canRetry: Boolean = false,
    ) {
        cancelDownloadBannerTimer()
        downloadBannerText.text = text
        downloadBannerText.setTextColor(
            Color.parseColor(if (isError) "#F87171" else "#F5F0E8")
        )
        downloadOpenBtn.visibility = if (canOpen) View.VISIBLE else View.GONE
        downloadDirBtn.visibility = if (showDir) View.VISIBLE else View.GONE
        downloadRetryBtn.visibility = if (canRetry) View.VISIBLE else View.GONE
        downloadBannerRoot.visibility = View.VISIBLE
        if (autoHide) {
            val task = Runnable { hideDownloadBanner() }
            downloadBannerHideRunnable = task
            uiHandler.postDelayed(task, 10_000L)
        }
    }

    private fun cancelDownloadBannerTimer() {
        downloadBannerHideRunnable?.let { uiHandler.removeCallbacks(it) }
        downloadBannerHideRunnable = null
    }

    private fun hideDownloadBanner() {
        cancelDownloadBannerTimer()
        downloadBannerRoot.visibility = View.GONE
    }

    private fun openLastDownloadedFile() {
        val uri = lastDownloadedUri ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, lastDownloadedMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            val generic = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (runCatching { startActivity(generic) }.isFailure) {
                showDownloadStatus(
                    text = AccountSessionLanguage.text(
                        "暂无可直接打开此格式的应用，请点「下载目录」查看",
                        "No app can open this file type. Find it in Downloads.",
                    ),
                    canOpen = false,
                    showDir = true,
                    isError = false,
                    autoHide = true,
                )
            }
        } catch (_: Throwable) {
            openDownloadsFolder()
        }
    }

    private fun openDownloadsFolder() {
        val openedDownloads = runCatching {
            startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        }.isSuccess
        if (openedDownloads) return

        val openedDoc = runCatching {
            val docIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivity(docIntent)
        }.isSuccess
        if (!openedDoc) {
            val hint = lastDownloadedFallbackDir?.absolutePath
                ?: AccountSessionLanguage.text("系统「文件管理 -> 下载」", "Files → Downloads")
            showDownloadStatus(
                text = AccountSessionLanguage.text("请前往 $hint 查看已下载文件", "Find downloaded files in $hint"),
                canOpen = lastDownloadedUri != null,
                showDir = false,
                isError = false,
                autoHide = true,
            )
        }
    }
}
