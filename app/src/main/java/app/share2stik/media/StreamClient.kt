package app.share2stik.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.share2stik.Prefs
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * HTTP for the section picker (stream preview and thumbnail). It follows *Force IPv4*: stream
 * links are signed for the address yt-dlp resolved them from (`ip=` in YouTube's URLs), and
 * yt-dlp ran with `-4`; on networks with a dead IPv6 route the system stack would also try IPv6
 * first and hang. Android's HttpURLConnection can't be told to use IPv4, OkHttp's [Dns] can.
 */
object StreamClient {
    private val ipv4Only = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = Dns.SYSTEM.lookup(hostname)
            return all.filterIsInstance<Inet4Address>().ifEmpty { all }
        }
    }

    private var cached: Pair<Boolean, OkHttpClient>? = null

    @Synchronized
    fun client(): OkHttpClient {
        val v4 = Prefs.forceIpv4.value
        cached?.let { (k, c) -> if (k == v4) return c }
        val c = OkHttpClient.Builder()
            .dns(if (v4) ipv4Only else Dns.SYSTEM)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
        cached = v4 to c
        return c
    }

    /** Downloads and decodes a thumbnail (jpg/webp), scaled down to about [maxWidth] px. Null on any failure. */
    fun thumbnail(url: String, maxWidth: Int = 960): Bitmap? = runCatching {
        client().newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) return null
            val bytes = r.body?.bytes() ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= maxWidth) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    }.getOrNull()
}
