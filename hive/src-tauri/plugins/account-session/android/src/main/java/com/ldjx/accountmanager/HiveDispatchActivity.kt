package com.ldjx.accountmanager

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * gen12: landing point for every home-screen shortcut.
 *
 * Dynamic/pinned account shortcuts arrive as explicit intents with
 * extras; the static shortcuts.xml entries arrive as VIEW intents with
 * a `hive://` data URI (home / needsyou). Either way the target is
 * forwarded to the app through [AccountSessionCoordinator] (queued if
 * the app was cold-started by the tap) and the main activity is
 * brought forward, mirroring OAuthCallbackActivity.
 */
class HiveDispatchActivity : Activity() {
    companion object {
        const val ACTION_DISPATCH = "com.ldjx.accountmanager.action.DISPATCH"
        const val EXTRA_TARGET = "hive_target"
        const val EXTRA_PROVIDER_ID = "hive_provider_id"
        const val EXTRA_UUID = "hive_uuid"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleDispatch(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleDispatch(intent)
    }

    private fun handleDispatch(intent: Intent?) {
        runCatching {
            var target = intent?.getStringExtra(EXTRA_TARGET)?.trim().orEmpty()
            val providerId = intent?.getStringExtra(EXTRA_PROVIDER_ID)?.trim().orEmpty()
            val uuid = intent?.getStringExtra(EXTRA_UUID)?.trim().orEmpty()
            if (target.isEmpty()) {
                val data = intent?.dataString.orEmpty()
                target = when {
                    data.startsWith("hive://needsyou") -> "needsyou"
                    else -> "home"
                }
            }
            AccountSessionCoordinator.emitShortcutTarget(target, providerId, uuid)
            packageManager.getLaunchIntentForPackage(packageName)?.apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NEW_TASK,
                )
                startActivity(this)
            }
        }
        finish()
    }
}
