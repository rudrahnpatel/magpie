package app.share2stik.wa

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/** Talking to WhatsApp: the add-pack intent, the "already added" check and plain audio sharing. */
object WhatsApp {
    const val CONSUMER = "com.whatsapp"
    const val BUSINESS = "com.whatsapp.w4b"
    const val MIN_VERSION_FOR_SOUNDS = "2.26.48.10"

    fun installed(ctx: Context, pkg: String): Boolean = try {
        ctx.packageManager.getApplicationInfo(pkg, 0).enabled
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    fun anyInstalled(ctx: Context) = installed(ctx, CONSUMER) || installed(ctx, BUSINESS)

    /** Installed WhatsApp version name, for the "sounds need 2.26.48.10+" hint. */
    fun versionName(ctx: Context): String? = listOf(CONSUMER, BUSINESS).firstNotNullOfOrNull {
        runCatching { ctx.packageManager.getPackageInfo(it, 0).versionName }.getOrNull()
    }

    /** True if [v] is older than 2.26.48.10 (unknown versions count as fine). */
    fun tooOldForSounds(v: String?): Boolean {
        if (v == null) return false
        val a = v.split('.').mapNotNull { it.takeWhile(Char::isDigit).toIntOrNull() }
        val b = MIN_VERSION_FOR_SOUNDS.split('.').map { it.toInt() }
        for (i in b.indices) {
            val x = a.getOrElse(i) { 0 }
            if (x != b[i]) return x < b[i]
        }
        return false
    }

    /** The intent from the official sample. Launch it for result; WhatsApp shows its own confirm screen. */
    fun addPackIntent(identifier: String, name: String): Intent =
        Intent("com.whatsapp.intent.action.ENABLE_STICKER_PACK").apply {
            putExtra("sticker_pack_id", identifier)
            putExtra("sticker_pack_authority", StickerContentProvider.AUTHORITY)
            putExtra("sticker_pack_name", name)
        }

    /**
     * Picks the app to send the add intent to: a chooser when both WhatsApp and WhatsApp Business
     * are installed, else the one that is. Null when neither is installed.
     */
    fun addPackLaunchIntent(ctx: Context, identifier: String, name: String): Intent? {
        val base = addPackIntent(identifier, name)
        val c = installed(ctx, CONSUMER)
        val b = installed(ctx, BUSINESS)
        return when {
            c && b -> Intent.createChooser(base, "Add to WhatsApp")
            c -> base.setPackage(CONSUMER)
            b -> base.setPackage(BUSINESS)
            else -> null
        }
    }

    /** Whether WhatsApp (and Business, if installed) already has the pack. */
    fun isWhitelisted(ctx: Context, identifier: String): Boolean = try {
        val c = installed(ctx, CONSUMER)
        val b = installed(ctx, BUSINESS)
        if (!c && !b) false else (!c || checkProvider(ctx, CONSUMER, identifier)) && (!b || checkProvider(ctx, BUSINESS, identifier))
    } catch (e: Exception) {
        false
    }

    private fun checkProvider(ctx: Context, pkg: String, identifier: String): Boolean {
        val authority = "$pkg.provider.sticker_whitelist_check"
        ctx.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA) ?: return false
        val uri = Uri.Builder().scheme("content").authority(authority).appendPath("is_whitelisted")
            .appendQueryParameter("authority", StickerContentProvider.AUTHORITY)
            .appendQueryParameter("identifier", identifier).build()
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getInt(c.getColumnIndexOrThrow("result")) == 1
        }
        return false
    }

    /** Sends a single .opus clip as audio (fallback that works with one clip, no pack needed). */
    fun shareAudio(ctx: Context, file: File, title: String?): Boolean {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "audio/ogg"
            putExtra(Intent.EXTRA_STREAM, uri)
            if (title != null) putExtra(Intent.EXTRA_TITLE, title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val target = when {
            installed(ctx, CONSUMER) -> Intent(send).setPackage(CONSUMER)
            installed(ctx, BUSINESS) -> Intent(send).setPackage(BUSINESS)
            else -> Intent.createChooser(send, "Share sound")
        }
        return try {
            ctx.startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: ActivityNotFoundException) {
            ctx.startActivity(Intent.createChooser(send, "Share sound").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }
    }
}
