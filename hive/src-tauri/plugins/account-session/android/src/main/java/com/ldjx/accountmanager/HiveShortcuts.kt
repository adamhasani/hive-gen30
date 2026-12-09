package com.ldjx.accountmanager

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Build

/**
 * gen12: home-screen shortcuts for Hive accounts.
 *
 * Dynamic shortcuts (long-press the Hive icon) are published from the
 * account list the frontend sends over; a single account can also be
 * pinned as its own home-screen icon via the system pin flow (the
 * launcher shows its own confirmation — that is the user gesture the
 * platform requires). Both routes fire an explicit intent at
 * [HiveDispatchActivity], which forwards the target through
 * [AccountSessionCoordinator] into the app.
 *
 * Framework APIs only (ShortcutManager is API 25+, pinning API 26+);
 * below that the calls quietly no-op.
 */
object HiveShortcuts {
    data class Account(val providerId: String, val uuid: String, val label: String)

    private fun shortcutId(providerId: String, uuid: String): String = "acc:$providerId:$uuid"

    fun dispatchIntent(context: Context, providerId: String, uuid: String): Intent =
        Intent(context, HiveDispatchActivity::class.java).apply {
            action = HiveDispatchActivity.ACTION_DISPATCH
            putExtra(HiveDispatchActivity.EXTRA_TARGET, "account")
            putExtra(HiveDispatchActivity.EXTRA_PROVIDER_ID, providerId)
            putExtra(HiveDispatchActivity.EXTRA_UUID, uuid)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

    private fun icon(context: Context): Icon {
        val pkg = context.packageName
        // gen11's amber hexagon bitmap (drawable-nodpi) is the brand mark.
        val hexId = context.resources.getIdentifier("ic_hive_large", "drawable", pkg)
        if (hexId != 0) {
            return Icon.createWithResource(context, hexId)
        }
        val launcherId = context.resources.getIdentifier("ic_launcher", "mipmap", pkg)
        if (launcherId != 0) {
            return Icon.createWithResource(context, launcherId)
        }
        return Icon.createWithBitmap(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
    }

    private fun buildInfo(context: Context, acc: Account): ShortcutInfo =
        ShortcutInfo.Builder(context, shortcutId(acc.providerId, acc.uuid))
            .setShortLabel(acc.label.trim().take(25).ifBlank { "Hive" })
            .setLongLabel(acc.label.trim().ifBlank { "Hive" })
            .setIcon(icon(context))
            .setIntent(dispatchIntent(context, acc.providerId, acc.uuid))
            .build()

    /** Replace the dynamic shortcut set (at most 4, platform-capped). */
    fun publish(context: Context, accounts: List<Account>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return
        val sm = context.getSystemService(ShortcutManager::class.java) ?: return
        val cap = try {
            sm.maxShortcutCountPerActivity
        } catch (_: Throwable) {
            4
        }
        val list = accounts.take(minOf(4, maxOf(0, cap))).map { buildInfo(context, it) }
        try {
            sm.dynamicShortcuts = list
        } catch (_: Throwable) {
            // Some launchers reject an empty/oversized set; failing
            // silently is correct — shortcuts are a convenience only.
        }
    }

    /** Ask the launcher to pin one account. Returns false when the
     * platform/launcher cannot pin (the caller tells the user). */
    fun pin(context: Context, providerId: String, uuid: String, label: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val sm = context.getSystemService(ShortcutManager::class.java) ?: return false
        if (!sm.isRequestPinShortcutSupported) return false
        val info = buildInfo(context, Account(providerId, uuid, label))
        return try {
            sm.requestPinShortcut(info, null)
        } catch (_: Throwable) {
            false
        }
    }
}
