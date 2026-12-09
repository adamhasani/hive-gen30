package com.ldjx.accountmanager

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream

/**
 * gen12: "Bagikan → Hive" and the "Tanya Muse" text-selection action.
 *
 * Receives ACTION_SEND (text/plain or image mime types) and ACTION_PROCESS_TEXT,
 * normalises the payload, and forwards it through
 * [AccountSessionCoordinator.emitShareReceived] — the frontend then
 * shows the account picker and delivers the content. Images are first
 * copied twice: into the app cache inbox (`share_inbox/`, the durable
 * copy the Rust `read_shared_file` command serves for Direct
 * attachments) and into the public Downloads folder (so a Media Vault
 * entry for the image points at a real file, exactly like Web-mode
 * downloads). The activity itself is invisible and finishes at once.
 */
class ShareReceiverActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleShare(intent)
        finish()
    }

    private fun handleShare(intent: Intent?) {
        runCatching {
            when (intent?.action) {
                Intent.ACTION_SEND -> {
                    val type = intent.type.orEmpty()
                    if (type.startsWith("image/")) {
                        val uri = streamUri(intent)
                        if (uri != null) {
                            shareImage(uri, type)
                        }
                    } else {
                        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
                        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            AccountSessionCoordinator.emitShareReceived(
                                "text", text, subject, "", "", "",
                            )
                        }
                    }
                }

                Intent.ACTION_PROCESS_TEXT -> {
                    val text = intent
                        .getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
                        ?.toString()
                        ?.trim()
                        .orEmpty()
                    if (text.isNotEmpty()) {
                        AccountSessionCoordinator.emitShareReceived(
                            "processText", text, "", "", "", "",
                        )
                    }
                }
            }
            launchMain()
        }
    }

    @Suppress("DEPRECATION")
    private fun streamUri(intent: Intent): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else {
                        null
                    }
                }
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun sanitizeFileName(raw: String, mimeType: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_', '.')
        val withExt = if (cleaned.contains('.')) {
            cleaned
        } else {
            val ext = when {
                mimeType.contains("png") -> "png"
                mimeType.contains("webp") -> "webp"
                mimeType.contains("gif") -> "gif"
                mimeType.contains("heic") -> "heic"
                else -> "jpg"
            }
            "$cleaned.$ext"
        }
        return withExt.ifBlank { "shared-image.jpg" }
    }

    private fun shareImage(uri: Uri, declaredType: String) {
        val mime = runCatching { contentResolver.getType(uri) }.getOrNull()
            ?.takeIf { it.startsWith("image/") }
            ?: declaredType.ifBlank { "image/jpeg" }
        val displayName = queryDisplayName(uri) ?: "shared-${System.currentTimeMillis()}.jpg"
        val safeName = sanitizeFileName(displayName, mime)
        val inboxDir = File(cacheDir, "share_inbox").apply { mkdirs() }
        val inboxFile = File(inboxDir, "${System.currentTimeMillis()}-$safeName")
        val copied = runCatching {
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(inboxFile).use { out -> input.copyTo(out) }
            } ?: throw IllegalStateException("no stream")
            true
        }.getOrDefault(false)
        if (!copied) {
            return
        }
        // Durable public copy for the Media Vault record. Failure here
        // is not fatal: the inbox copy still serves Direct delivery.
        runCatching { copyToPublicDownloads(inboxFile, safeName, mime) }
        AccountSessionCoordinator.emitShareReceived(
            "image", "", "", inboxFile.absolutePath, safeName, mime,
        )
    }

    private fun copyToPublicDownloads(source: File, filename: String, mimeType: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = applicationContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, filename)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Unable to create file in Downloads")
            try {
                resolver.openOutputStream(itemUri, "w")?.use { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                } ?: throw IllegalStateException("Unable to write file in Downloads")
                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                runCatching { resolver.update(itemUri, doneValues, null, null) }
            } catch (t: Throwable) {
                runCatching { resolver.delete(itemUri, null, null) }
                throw t
            }
        } else {
            // Pre-Q: the plugin manifest already caps WRITE_EXTERNAL_STORAGE
            // at maxSdkVersion 28, which is exactly this branch.
            val publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!publicDir.exists()) publicDir.mkdirs()
            val outFile = File(publicDir, filename)
            source.inputStream().use { input ->
                FileOutputStream(outFile).use { out -> input.copyTo(out) }
            }
        }
    }

    private fun launchMain() {
        runCatching {
            packageManager.getLaunchIntentForPackage(packageName)?.apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NEW_TASK,
                )
                startActivity(this)
            }
        }
    }
}
