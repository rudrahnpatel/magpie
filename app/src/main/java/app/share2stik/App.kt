package app.share2stik

import android.app.Application
import android.content.Context
import java.io.File

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
    }
}

/** Where things live. Packs are in files/ (kept); downloads and work files in cache/ (cleaned). */
object Paths {
    fun storeRoot(ctx: Context): File = File(ctx.filesDir, "stickers").apply { mkdirs() }
    fun jobsDir(ctx: Context): File = File(ctx.cacheDir, "jobs").apply { mkdirs() }
    fun sharedDir(ctx: Context): File = File(ctx.cacheDir, "shared").apply { mkdirs() }
    /** The last few job logs (debug mode), kept across restarts. */
    fun logsDir(ctx: Context): File = File(ctx.filesDir, "logs").apply { mkdirs() }
}
