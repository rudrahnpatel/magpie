package app.share2stik.wa

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import app.share2stik.BuildConfig
import app.share2stik.Paths
import app.share2stik.core.Core
import java.io.File
import java.io.FileNotFoundException

/**
 * Serves sticker packs to WhatsApp. Mirrors the official sample's StickerContentProvider
 * (github.com/WhatsApp/stickers, Android), but reads the pack store (Rust core) on every call
 * instead of assets, and matches asset URIs generically because packs change at runtime.
 * Column names and URI shapes must not change: WhatsApp depends on them.
 */
class StickerContentProvider : ContentProvider() {

    companion object {
        private const val MIN_STICKERS = 3
        const val AUTHORITY = BuildConfig.STICKER_AUTHORITY
        private const val METADATA = "metadata"
        private const val STICKERS = "stickers"
        private const val STICKERS_ASSET = "stickers_asset"

        private const val METADATA_CODE = 1
        private const val METADATA_SINGLE_CODE = 2
        private const val STICKERS_CODE = 3
        private const val ASSET_CODE = 4

        private val MATCHER by lazy {
            UriMatcher(UriMatcher.NO_MATCH).apply {
                addURI(AUTHORITY, METADATA, METADATA_CODE)
                addURI(AUTHORITY, "$METADATA/*", METADATA_SINGLE_CODE)
                addURI(AUTHORITY, "$STICKERS/*", STICKERS_CODE)
                addURI(AUTHORITY, "$STICKERS_ASSET/*/*", ASSET_CODE)
            }
        }

        val METADATA_URI: Uri by lazy { Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(METADATA).build() }

        private val PACK_COLUMNS = arrayOf(
            "sticker_pack_identifier",
            "sticker_pack_name",
            "sticker_pack_publisher",
            "sticker_pack_icon",
            "android_play_store_link",
            "ios_app_download_link",
            "sticker_pack_publisher_email",
            "sticker_pack_publisher_website",
            "sticker_pack_privacy_policy_website",
            "sticker_pack_license_agreement_website",
            "image_data_version",
            "whatsapp_will_not_cache_stickers",
            "animated_sticker_pack",
        )

        private val STICKER_COLUMNS = arrayOf(
            "sticker_file_name",
            "sticker_emoji",
            "sticker_accessibility_text",
            "sticker_sound_file_name",
        )

        fun soundMime(name: String?): String = if (name?.endsWith(".m4a") == true) "audio/mp4" else "audio/ogg"
    }

    private fun root(): String = Paths.storeRoot(context!!).absolutePath

    override fun onCreate(): Boolean {
        val pkg = context!!.packageName
        check(AUTHORITY.startsWith(pkg)) { "authority ($AUTHORITY) must start with the package name ($pkg)" }
        return true
    }

    /**
     * Packs WhatsApp may see: read without validating every file (this runs on each query, on a
     * binder thread), and only those with a tray and at least 3 stickers. A pack that isn't
     * ready is never offered, so WhatsApp never gets an empty or broken one.
     */
    private fun packs(): List<Core.Pack> = runCatching { Core.readPacks(root()) }.getOrDefault(emptyList())
        .filter { it.trayImageFile != null && it.stickers.size >= MIN_STICKERS }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        return when (MATCHER.match(uri)) {
            METADATA_CODE -> packCursor(uri, packs())
            METADATA_SINGLE_CODE -> packCursor(uri, packs().filter { it.identifier == uri.lastPathSegment })
            STICKERS_CODE -> stickerCursor(uri, packs().firstOrNull { it.identifier == uri.lastPathSegment })
            else -> throw IllegalArgumentException("Unknown URI: $uri")
        }
    }

    private fun packCursor(uri: Uri, list: List<Core.Pack>): Cursor {
        val c = MatrixCursor(PACK_COLUMNS)
        for (p in list) {
            c.newRow()
                .add(p.identifier)
                .add(p.name)
                .add(p.publisher)
                .add(p.trayImageFile ?: "")
                .add("")
                .add("")
                .add("")
                .add("")
                .add("")
                .add("")
                .add(p.imageDataVersion.toString())
                .add(0)
                .add(if (p.animated) 1 else 0)
        }
        c.setNotificationUri(context!!.contentResolver, uri)
        return c
    }

    private fun stickerCursor(uri: Uri, pack: Core.Pack?): Cursor {
        val c = MatrixCursor(STICKER_COLUMNS)
        pack?.stickers?.forEach { s ->
            c.addRow(arrayOf<Any?>(s.imageFile, s.emojis.joinToString(","), s.accessibilityText, s.soundFile))
        }
        c.setNotificationUri(context!!.contentResolver, uri)
        return c
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (MATCHER.match(uri) != ASSET_CODE) return null
        val seg = uri.pathSegments
        if (seg.size != 3) throw IllegalArgumentException("path segments should be 3, uri is: $uri")
        val (pack, file) = seg[1] to seg[2]
        // The store only returns files that belong to the pack, so nothing else is reachable.
        val path = Core.assetPath(root(), pack, file) ?: throw FileNotFoundException("not in pack: $uri")
        return ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = when (MATCHER.match(uri)) {
        METADATA_CODE -> "vnd.android.cursor.dir/vnd.$AUTHORITY.$METADATA"
        METADATA_SINGLE_CODE -> "vnd.android.cursor.item/vnd.$AUTHORITY.$METADATA"
        STICKERS_CODE -> "vnd.android.cursor.dir/vnd.$AUTHORITY.$STICKERS"
        ASSET_CODE -> {
            val name = uri.lastPathSegment.orEmpty()
            when {
                name.endsWith(".webp") -> "image/webp"
                name.endsWith(".png") -> "image/png"
                else -> soundMime(name)
            }
        }
        else -> throw IllegalArgumentException("Unknown URI: $uri")
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Not supported")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Not supported")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Not supported")
}
