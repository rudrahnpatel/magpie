package app.share2stik.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import app.share2stik.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** What the updater is doing; the prompt dialog and the Settings row both follow it. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    /** Found an update. [prompt] = the dialog is open (false after "Later"). */
    data class Available(val offer: UpdateOffer, val prompt: Boolean = true) : UpdateState
    /** [progress] 0..1, null while the size is unknown. */
    data class Downloading(val offer: UpdateOffer, val progress: Float?) : UpdateState
    /** Downloaded. [needsPermission] = waiting for "Install unknown apps" to be allowed. */
    data class Ready(val offer: UpdateOffer, val file: File, val needsPermission: Boolean = false) : UpdateState
    data class Failed(val message: String, val offer: UpdateOffer? = null) : UpdateState
}

/**
 * Self-update from GitHub Releases (`BuildConfig.UPDATE_REPO`, set by the gradle property
 * `share2stik.updateRepo`): checks `releases/latest` at most every 6 h on start (plus a manual
 * check in Settings), prompts Later / Skip this version / Update, downloads the APK with progress
 * and hands it to the system installer. A normal app can't install silently: Android's confirm
 * screen is the expected end. With no repo set, nothing here touches the network.
 */
object Updater {
    val repo: String = BuildConfig.UPDATE_REPO
    val enabled: Boolean = UpdateLogic.validRepo(repo)

    private const val AUTO_EVERY_MS = 6 * 60 * 60 * 1000L
    private const val UA = "share2stik-updater"
    private const val APK_MIME = "application/vnd.android.package-archive"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences("updater", Context.MODE_PRIVATE)

    /** Last check (ms since epoch), 0 = never. */
    fun lastCheck(ctx: Context): Long = prefs(ctx).getLong("last_check", 0)

    fun currentVersionLabel(): String = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

    /**
     * Start-up check: release builds only (a debug-signed app can't take a release APK), at most
     * every 6 h, never offers a skipped tag, and stays quiet on errors (offline is normal).
     */
    fun autoCheck(ctx: Context) {
        if (!enabled || BuildConfig.DEBUG || job?.isActive == true) return
        if (_state.value !is UpdateState.Idle) return
        // An install that was waiting for "Install unknown apps" when the app was killed: offer
        // it again now instead of after the throttle.
        val pending = prefs(ctx).getString("pending_tag", null) != null
        val since = System.currentTimeMillis() - lastCheck(ctx)
        if (!pending && since in 0 until AUTO_EVERY_MS) return
        val app = ctx.applicationContext
        job = scope.launch {
            val offer = runCatching { fetchOffer(app) }.getOrNull()
            // Set again if the permission is still missing next time.
            prefs(app).edit().remove("pending_tag").apply()
            val skipped = prefs(app).getString("skipped_tag", null)
            if (offer != null && offer.release.tag != skipped) _state.value = UpdateState.Available(offer)
        }
    }

    /** "Check for updates" in Settings: ignores the throttle and skipped versions, shows errors. */
    fun checkNow(ctx: Context) {
        if (!enabled || job?.isActive == true) return
        val app = ctx.applicationContext
        _state.value = UpdateState.Checking
        job = scope.launch {
            _state.value = runCatching { fetchOffer(app) }.fold(
                onSuccess = { if (it == null) UpdateState.UpToDate else UpdateState.Available(it) },
                onFailure = { UpdateState.Failed("Couldn't check: ${it.message ?: it.javaClass.simpleName}") },
            )
        }
    }

    /** "Later": close the prompt; Settings still shows the update. */
    fun later() {
        val s = _state.value
        _state.value = when (s) {
            is UpdateState.Available -> s.copy(prompt = false)
            is UpdateState.Failed -> s.offer?.let { UpdateState.Available(it, prompt = false) } ?: UpdateState.Idle
            is UpdateState.Ready -> UpdateState.Available(s.offer, prompt = false)
            else -> s
        }
    }

    /** Reopen the prompt from Settings. */
    fun showPrompt(offer: UpdateOffer) { _state.value = UpdateState.Available(offer) }

    fun skip(ctx: Context, offer: UpdateOffer) {
        prefs(ctx).edit().putString("skipped_tag", offer.release.tag).remove("pending_tag").apply()
        _state.value = UpdateState.Idle
    }

    fun cancelDownload() {
        val s = _state.value as? UpdateState.Downloading ?: return
        job?.cancel()
        _state.value = UpdateState.Available(s.offer)
    }

    /** Downloads the APK (reusing a finished one) and opens the installer when done. */
    fun download(ctx: Context, offer: UpdateOffer) {
        if (_state.value is UpdateState.Downloading) return
        val app = ctx.applicationContext
        _state.value = UpdateState.Downloading(offer, null)
        job = scope.launch {
            runCatching { fetchApk(app, offer) }.fold(
                onSuccess = { file ->
                    if (_state.value is UpdateState.Downloading) launchInstaller(app, offer, file)
                },
                onFailure = { if (isActive) _state.value = UpdateState.Failed("Download failed: ${it.message ?: it.javaClass.simpleName}", offer) },
            )
        }
    }

    /** From the prompt's "Install" button, and on resume after the permission screen. */
    fun install(ctx: Context) {
        val s = _state.value as? UpdateState.Ready ?: return
        launchInstaller(ctx.applicationContext, s.offer, s.file)
    }

    /** Called on resume: if the user just allowed "Install unknown apps", carry on. */
    fun onResume(ctx: Context) {
        val s = _state.value as? UpdateState.Ready ?: return
        if (s.needsPermission && canInstall(ctx)) install(ctx)
    }

    private fun canInstall(ctx: Context) = ctx.packageManager.canRequestPackageInstalls()

    private fun launchInstaller(ctx: Context, offer: UpdateOffer, file: File) {
        if (!canInstall(ctx)) {
            prefs(ctx).edit().putString("pending_tag", offer.release.tag).apply()
            _state.value = UpdateState.Ready(offer, file, needsPermission = true)
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            return
        }
        prefs(ctx).edit().remove("pending_tag").apply()
        _state.value = UpdateState.Ready(offer, file)
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
        try {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, APK_MIME)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: ActivityNotFoundException) {
            _state.value = UpdateState.Failed("No installer found on this phone", offer)
        }
    }

    // --- network -------------------------------------------------------------------------------

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
        }

    /** One `releases/latest` call; null when up to date or the repo has no release yet. */
    private fun fetchOffer(ctx: Context): UpdateOffer? {
        val conn = open("https://api.github.com/repos/$repo/releases/latest").apply {
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            val code = conn.responseCode
            prefs(ctx).edit().putLong("last_check", System.currentTimeMillis()).apply()
            if (code == 404) return null // no release published yet
            if (code != 200) throw IOException("GitHub answered $code")
            val release = parseRelease(JSONObject(conn.inputStream.bufferedReader().use { it.readText() }))
            val current = AppVersion.installed(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong()) ?: return null
            return UpdateLogic.offerFor(release, current, Build.SUPPORTED_ABIS.toList())
        } finally {
            conn.disconnect()
        }
    }

    private fun parseRelease(j: JSONObject): ReleaseInfo {
        val arr = j.optJSONArray("assets")
        val assets = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
            val a = arr!!.optJSONObject(i) ?: return@mapNotNull null
            ReleaseAsset(
                name = a.optString("name"),
                url = a.optString("browser_download_url"),
                size = a.optLong("size"),
                contentType = a.optString("content_type"),
            )
        }
        return ReleaseInfo(
            tag = j.optString("tag_name"),
            name = j.optString("name"),
            notes = if (j.isNull("body")) "" else j.optString("body"), // optString gives "null" for JSON null
            htmlUrl = j.optString("html_url"),
            draft = j.optBoolean("draft"),
            prerelease = j.optBoolean("prerelease"),
            assets = assets,
        )
    }

    /** cache/updates/ is the folder the FileProvider shares (res/xml/file_paths.xml). */
    private fun updatesDir(ctx: Context) = File(ctx.cacheDir, "updates").apply { mkdirs() }

    private suspend fun fetchApk(ctx: Context, offer: UpdateOffer): File {
        val apk = offer.apk
        val dir = updatesDir(ctx)
        val file = File(dir, apk.name.replace(Regex("[^A-Za-z0-9._+-]"), "_"))
        val part = File(dir, file.name + ".part")
        dir.listFiles()?.forEach { if (it != file && it != part) it.delete() }
        // Reuse a finished download (toggling "Install unknown apps" can restart the app).
        if (file.isFile && file.length() == apk.size) {
            _state.update { if (it is UpdateState.Downloading) UpdateState.Downloading(offer, 1f) else it }
            return file
        }
        val conn = open(apk.url)
        try {
            val code = conn.responseCode
            if (code != 200) throw IOException("server answered $code")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: apk.size
            var got = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw IOException("cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        if (total > 0) {
                            val pct = (got * 100 / total).toInt()
                            if (pct != lastPct) {
                                lastPct = pct
                                val p = (got.toFloat() / total).coerceIn(0f, 1f)
                                // Atomic: never overwrite the state Cancel just set.
                                _state.update { if (it is UpdateState.Downloading) UpdateState.Downloading(offer, p) else it }
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        if (apk.size > 0 && part.length() != apk.size) {
            val len = part.length()
            part.delete()
            throw IOException("incomplete ($len of ${apk.size} bytes)")
        }
        if (!part.renameTo(file)) throw IOException("couldn't save the APK")
        return file
    }
}
