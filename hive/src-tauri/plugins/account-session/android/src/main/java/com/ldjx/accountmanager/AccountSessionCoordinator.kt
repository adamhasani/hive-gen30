package com.ldjx.accountmanager

import android.net.Uri
import app.tauri.plugin.Channel
import app.tauri.plugin.JSObject
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

data class AndroidAccountSessionSpec(
    val providerId: String,
    val providerName: String,
    val uuid: String,
    val alias: String,
    val autoAlias: Boolean,
    // gen8-B8: last known quota label for the native web header bar.
    val quotaText: String? = null,
    // gen8.1: remaining quota percent (REMAINING semantics); the header
    // prefers it over quotaText so the framing matches the in-app list.
    val quotaPercent: Int? = null,
    val entryUrl: String,
    val allowedHosts: List<String>,
    // gen12: open external links from this session in a Custom Tab
    // (follows the user's app setting at session-open time).
    val openLinksCustomTab: Boolean = false,
    val timezone: String? = null,
    val timezoneInitScript: String? = null,
    val proxyUrl: String? = null,
    val switchSeq: Long,
    val viewInstanceId: Long,
    val isColdStart: Boolean,
)

/** gen12: a share payload waiting for the event channel (cold start). */
data class PendingShare(
    val shareKind: String,
    val text: String,
    val subject: String,
    val imagePath: String,
    val imageName: String,
    val mimeType: String,
)

/** gen12: a shortcut tap waiting for the event channel (cold start). */
data class PendingShortcut(
    val target: String,
    val providerId: String,
    val uuid: String,
)

object AccountSessionCoordinator {
    private val lock = Any()
    private val localViewBump = AtomicLong(1_000_000L)

    @Volatile
    private var pluginInitialized: Boolean = false
    private var eventChannel: Channel? = null
    private var pendingOAuthCallbackUrl: String? = null
    private var pendingShare: PendingShare? = null
    private var pendingShortcut: PendingShortcut? = null
    private val pendingComposerTexts = mutableMapOf<String, String>()
    private var latestSwitchSeq: Long = 0L
    private var activeSpec: AndroidAccountSessionSpec? = null
    private var committedSpec: AndroidAccountSessionSpec? = null
    private var activityRef: WeakReference<AccountWebActivity>? = null

    fun setEventChannel(channel: Channel) {
        val queuedUrl: String?
        val queuedShare: PendingShare?
        val queuedShortcut: PendingShortcut?
        synchronized(lock) {
            pluginInitialized = true
            eventChannel = channel
            queuedUrl = pendingOAuthCallbackUrl
            pendingOAuthCallbackUrl = null
            queuedShare = pendingShare
            pendingShare = null
            queuedShortcut = pendingShortcut
            pendingShortcut = null
        }
        if (!queuedUrl.isNullOrEmpty()) {
            channel.send(
                JSObject().apply {
                    put("kind", "oauthCallback")
                    put("url", queuedUrl)
                },
            )
        }
        if (queuedShare != null) {
            channel.send(shareEventObject(queuedShare))
        }
        if (queuedShortcut != null) {
            channel.send(shortcutEventObject(queuedShortcut))
        }
    }

    fun attachActivity(activity: AccountWebActivity) {
        synchronized(lock) {
            activityRef = WeakReference(activity)
        }
    }

    fun detachActivity(activity: AccountWebActivity) {
        synchronized(lock) {
            if (activityRef?.get() === activity) {
                activityRef = null
            }
        }
    }

    fun beginSession(spec: AndroidAccountSessionSpec): AccountWebActivity? {
        synchronized(lock) {
            if (spec.switchSeq < latestSwitchSeq) return null
            latestSwitchSeq = spec.switchSeq
            activeSpec = spec
            return activityRef?.get()
        }
    }

    fun currentActiveSpec(): AndroidAccountSessionSpec? {
        synchronized(lock) {
            return activeSpec
        }
    }

    /** The session activity if it is still alive (not finishing/destroyed). */
    fun activityIfAlive(): AccountWebActivity? {
        val act = synchronized(lock) { activityRef?.get() } ?: return null
        return if (act.isFinishing || act.isDestroyed) null else act
    }

    fun recoverSpecOnActivityRecreate(): AndroidAccountSessionSpec? {
        synchronized(lock) {
            if (!pluginInitialized) {
                return null
            }
            val base = committedSpec ?: return null
            if (latestSwitchSeq != base.switchSeq) {
                emitRecreateRequestedLocked(latestSwitchSeq)
                return null
            }
            val refreshed = base.copy(viewInstanceId = localViewBump.incrementAndGet())
            activeSpec = refreshed
            committedSpec = refreshed
            return refreshed
        }
    }

    fun isCurrent(switchSeq: Long, viewInstanceId: Long): Boolean {
        synchronized(lock) {
            val cur = activeSpec ?: return false
            return latestSwitchSeq == switchSeq &&
                cur.switchSeq == switchSeq &&
                cur.viewInstanceId == viewInstanceId
        }
    }

    fun markCommittedAndReveal(switchSeq: Long, title: String) {
        val targetActivity: AccountWebActivity?
        val specSnapshot: AndroidAccountSessionSpec?
        synchronized(lock) {
            val cur = activeSpec
            if (cur == null || latestSwitchSeq != switchSeq || cur.switchSeq != switchSeq) {
                return
            }
            committedSpec = cur
            specSnapshot = cur
            targetActivity = activityRef?.get()
        }
        if (specSnapshot != null) {
            targetActivity?.revealCommittedSession(
                specSnapshot.switchSeq,
                specSnapshot.viewInstanceId,
                title,
            )
        }
    }

    fun invalidateAndClose(nextSeq: Long): AccountWebActivity? {
        synchronized(lock) {
            if (nextSeq < latestSwitchSeq) return null
            latestSwitchSeq = nextSeq
            activeSpec = null
            return activityRef?.get()
        }
    }

    fun isUuidActive(uuid: String): Boolean {
        synchronized(lock) {
            return activeSpec?.uuid == uuid
        }
    }

    fun hostMatchesAllowed(uri: Uri?, allowedHosts: List<String>): Boolean {
        if (uri == null || !uri.scheme.equals("https", ignoreCase = true)) {
            return false
        }
        val host = uri.host?.lowercase() ?: return false
        if (allowedHosts.any { it == "*" }) {
            return true
        }
        return allowedHosts.any { allowed ->
            val clean = allowed.lowercase()
            host == clean || host.endsWith(".$clean")
        }
    }

    fun isGoogleOAuthHost(uri: Uri?): Boolean {
        if (uri == null) return false
        val host = uri.host?.lowercase() ?: return false
        return host == "accounts.google.com" || host.endsWith(".accounts.google.com")
    }

    fun emitPageCommitVisible(spec: AndroidAccountSessionSpec, url: String) {
        val ch = synchronized(lock) {
            if (!isCurrent(spec.switchSeq, spec.viewInstanceId)) return
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "pageCommitVisible")
            put("providerId", spec.providerId)
            put("uuid", spec.uuid)
            put("switchSeq", spec.switchSeq)
            put("viewInstanceId", spec.viewInstanceId)
            put("url", url)
        }
        ch.send(obj)
    }

    fun emitIdentityDetected(
        spec: AndroidAccountSessionSpec,
        identity: String,
        avatarUrl: String?,
        quotaText: String?,
        quotaPercent: Int?,
        quotaDetailJson: String?,
        personaColor: String? = null,
    ) {
        val ch = synchronized(lock) {
            if (!isCurrent(spec.switchSeq, spec.viewInstanceId)) return
            if (identity.isNotEmpty() && activeSpec?.autoAlias == true) {
                activeSpec = activeSpec?.copy(autoAlias = false, alias = identity)
                committedSpec = committedSpec?.copy(autoAlias = false, alias = identity)
            }
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "identityDetected")
            put("providerId", spec.providerId)
            put("uuid", spec.uuid)
            put("switchSeq", spec.switchSeq)
            put("viewInstanceId", spec.viewInstanceId)
            put("identity", identity)
            if (!avatarUrl.isNullOrEmpty()) put("avatarUrl", avatarUrl)
            if (!quotaText.isNullOrEmpty()) put("quotaText", quotaText)
            if (quotaPercent != null) put("quotaPercent", quotaPercent)
            if (!quotaDetailJson.isNullOrEmpty()) put("quotaDetailJson", quotaDetailJson)
            if (!personaColor.isNullOrEmpty()) put("personaColor", personaColor)
        }
        ch.send(obj)
    }

    fun emitSessionFailed(switchSeq: Long, viewInstanceId: Long, reason: String) {
        val ch = synchronized(lock) {
            if (activeSpec?.switchSeq == switchSeq && activeSpec?.viewInstanceId == viewInstanceId) {
                activeSpec = null
            }
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "sessionFailed")
            put("switchSeq", switchSeq)
            put("viewInstanceId", viewInstanceId)
            put("reason", reason)
        }
        ch.send(obj)
    }

    fun emitActivityClosed(switchSeq: Long, viewInstanceId: Long) {
        val ch = synchronized(lock) {
            if (activeSpec?.switchSeq == switchSeq && activeSpec?.viewInstanceId == viewInstanceId) {
                activeSpec = null
            }
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "activityClosed")
            put("switchSeq", switchSeq)
            put("viewInstanceId", viewInstanceId)
        }
        ch.send(obj)
    }

    fun emitExternalAuthUnavailable(switchSeq: Long, viewInstanceId: Long, reason: String, url: String? = null) {
        val ch = synchronized(lock) {
            if (!isCurrent(switchSeq, viewInstanceId)) return
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "externalAuthUnavailable")
            put("switchSeq", switchSeq)
            put("viewInstanceId", viewInstanceId)
            put("reason", reason)
            if (!url.isNullOrEmpty()) put("url", url)
        }
        ch.send(obj)
    }

    fun emitOAuthCallback(url: String) {
        if (url.isBlank()) return
        val ch = synchronized(lock) {
            val existing = eventChannel
            if (existing == null) {
                pendingOAuthCallbackUrl = url
            }
            existing
        } ?: return
        ch.send(
            JSObject().apply {
                put("kind", "oauthCallback")
                put("url", url)
            },
        )
    }

    private fun emitRecreateRequestedLocked(previousSwitchSeq: Long) {
        val ch = eventChannel ?: return
        val obj = JSObject().apply {
            put("kind", "recreateRequested")
            put("previousSwitchSeq", previousSwitchSeq)
        }
        ch.send(obj)
    }

    fun emitUpdateProgress(
        stage: String,
        downloaded: Long,
        total: Long?,
        percent: Int?,
        message: String,
    ) {
        val ch = synchronized(lock) { eventChannel } ?: return
        val obj = JSObject().apply {
            put("kind", "updateProgress")
            put("stage", stage)
            put("downloaded", downloaded)
            if (total != null) put("total", total)
            if (percent != null) put("percent", percent)
            put("message", message)
        }
        ch.send(obj)
    }

    // gen8-A1: report a finished Web-mode download so the frontend can
    // index it into Media Vault.
    fun emitDownloadCompleted(spec: AndroidAccountSessionSpec, filename: String, mimeType: String) {
        val ch = synchronized(lock) {
            if (!isCurrent(spec.switchSeq, spec.viewInstanceId)) return
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "downloadCompleted")
            put("providerId", spec.providerId)
            put("uuid", spec.uuid)
            put("switchSeq", spec.switchSeq)
            put("viewInstanceId", spec.viewInstanceId)
            put("filename", filename)
            put("mimeType", mimeType)
        }
        ch.send(obj)
    }

    // gen11: the web watcher saw the page finish a reply (stop control
    // gone + assistant text stable for the settle window). `foreground`
    // tells Rust whether Adam is looking at this page right now — the
    // system notification only fires when he is not.
    fun emitWebWatchFinished(spec: AndroidAccountSessionSpec, foreground: Boolean) {
        val ch = synchronized(lock) {
            if (!isCurrent(spec.switchSeq, spec.viewInstanceId)) return
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "webWatchFinished")
            put("providerId", spec.providerId)
            put("uuid", spec.uuid)
            put("switchSeq", spec.switchSeq)
            put("viewInstanceId", spec.viewInstanceId)
            put("foreground", foreground)
        }
        ch.send(obj)
    }

    // gen11: the web watcher saw an in-page approval/attention prompt.
    // gen20: `sig` fingerprints the prompt (container-text hash) so the
    // frontend can honour dismissals and tell a new prompt from a
    // re-emission of the same page state.
    fun emitWebWatchApproval(
        spec: AndroidAccountSessionSpec,
        approvalKind: String,
        url: String,
        foreground: Boolean,
        sig: String,
        // gen27: true for the periodic liveness re-emission of a prompt
        // that is still on screen — Rust forwards it to the frontend
        // (live-registry refresh) but skips the system notification.
        reconfirm: Boolean = false,
    ) {
        val ch = synchronized(lock) {
            if (!isCurrent(spec.switchSeq, spec.viewInstanceId)) return
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "webWatchApproval")
            put("providerId", spec.providerId)
            put("uuid", spec.uuid)
            put("switchSeq", spec.switchSeq)
            put("viewInstanceId", spec.viewInstanceId)
            put("approvalKind", approvalKind)
            put("url", url)
            put("sig", sig)
            put("foreground", foreground)
            put("reconfirm", reconfirm)
        }
        ch.send(obj)
    }

    // gen20: a previously flagged web approval prompt is gone —
    // dismissed/handled on the page, or the user opened the account
    // and no prompt is present. The frontend drops the room item.
    fun emitWebWatchApprovalCleared(spec: AndroidAccountSessionSpec) {
        val ch = synchronized(lock) {
            if (!isCurrent(spec.switchSeq, spec.viewInstanceId)) return
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "webWatchApprovalCleared")
            put("providerId", spec.providerId)
            put("uuid", spec.uuid)
            put("switchSeq", spec.switchSeq)
            put("viewInstanceId", spec.viewInstanceId)
        }
        ch.send(obj)
    }

    // ---- gen12: share / shortcut / composer-text plumbing ----

    private fun shareEventObject(p: PendingShare): JSObject = JSObject().apply {
        put("kind", "shareReceived")
        put("shareKind", p.shareKind)
        put("text", p.text)
        put("subject", p.subject)
        put("imagePath", p.imagePath)
        put("imageName", p.imageName)
        put("mimeType", p.mimeType)
    }

    private fun shortcutEventObject(p: PendingShortcut): JSObject = JSObject().apply {
        put("kind", "shortcutTarget")
        put("target", p.target)
        put("providerId", p.providerId)
        put("uuid", p.uuid)
    }

    /** Called by ShareReceiverActivity (may run before the app UI and
     * its event channel exist — the payload is queued and flushed by
     * setEventChannel, exactly like the OAuth callback). */
    fun emitShareReceived(
        shareKind: String,
        text: String,
        subject: String,
        imagePath: String,
        imageName: String,
        mimeType: String,
    ) {
        val payload = PendingShare(shareKind, text, subject, imagePath, imageName, mimeType)
        val ch = synchronized(lock) {
            val existing = eventChannel
            if (existing == null) {
                pendingShare = payload
            }
            existing
        } ?: return
        ch.send(shareEventObject(payload))
    }

    /** Called by HiveDispatchActivity when a home-screen shortcut is
     * tapped; queued on cold start like the share payload. */
    fun emitShortcutTarget(target: String, providerId: String, uuid: String) {
        val payload = PendingShortcut(target, providerId, uuid)
        val ch = synchronized(lock) {
            val existing = eventChannel
            if (existing == null) {
                pendingShortcut = payload
            }
            existing
        } ?: return
        ch.send(shortcutEventObject(payload))
    }

    /** Deliver text into an account's Web-stage composer. When that
     * account's web activity is alive the text is inserted right away;
     * otherwise it is queued and the activity consumes it when its
     * page next finishes loading (see takePendingComposerText). */
    fun queueComposerText(providerId: String, uuid: String, text: String) {
        if (text.isEmpty()) return
        val activity = activityIfAlive()
        val spec = currentActiveSpec()
        if (activity != null && spec != null && spec.uuid == uuid && spec.providerId == providerId) {
            activity.insertComposerText(text)
            return
        }
        synchronized(lock) {
            val existing = pendingComposerTexts[uuid]
            pendingComposerTexts[uuid] = if (existing.isNullOrEmpty()) {
                text
            } else {
                "$existing\n$text"
            }
        }
    }

    fun takePendingComposerText(uuid: String): String? {
        synchronized(lock) {
            return pendingComposerTexts.remove(uuid)
        }
    }

    fun emitSessionLoggedOut(spec: AndroidAccountSessionSpec) {
        val ch = synchronized(lock) {
            if (!isCurrent(spec.switchSeq, spec.viewInstanceId)) return
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "sessionLoggedOut")
            put("providerId", spec.providerId)
            put("uuid", spec.uuid)
            put("switchSeq", spec.switchSeq)
            put("viewInstanceId", spec.viewInstanceId)
        }
        ch.send(obj)
    }
}
