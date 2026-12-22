package app.share2stik

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * App settings (SharedPreferences), exposed as StateFlows so screens follow changes.
 * Also keeps the yt-dlp update bookkeeping.
 */
object Prefs {
    private const val FILE = "share2stik"
    private lateinit var sp: SharedPreferences

    private val _debug = MutableStateFlow(false)
    val debug: StateFlow<Boolean> = _debug
    private val _forceIpv4 = MutableStateFlow(true)
    val forceIpv4: StateFlow<Boolean> = _forceIpv4
    /** Default index on the Smooth ↔ Sharp slider (0 = smoothest). */
    private val _motionStop = MutableStateFlow(0)
    val motionStop: StateFlow<Int> = _motionStop
    /** Animated stickers: the Rust encoder (true) or ffmpeg's libwebp_anim. */
    private val _nativeEncoder = MutableStateFlow(true)
    val nativeEncoder: StateFlow<Boolean> = _nativeEncoder
    /** With Remove background: also save the normal version (the last choice). */
    private val _saveBoth = MutableStateFlow(false)
    val saveBoth: StateFlow<Boolean> = _saveBoth

    /** White border around normal (not cut-out) stickers: off until switched on, then the last choice. */
    private val _outline = MutableStateFlow(false)
    val outline: StateFlow<Boolean> = _outline

    fun init(ctx: Context) {
        if (::sp.isInitialized) return
        sp = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        _debug.value = sp.getBoolean("debug", false)
        _forceIpv4.value = sp.getBoolean("force_ipv4", true)
        _motionStop.value = sp.getInt("motion_stop", 0)
        _outline.value = sp.getBoolean("outline", false)
        _nativeEncoder.value = sp.getBoolean("native_encoder", true)
        _saveBoth.value = sp.getBoolean("save_both", false)
    }

    fun setDebug(v: Boolean) { sp.edit().putBoolean("debug", v).apply(); _debug.value = v }
    fun setForceIpv4(v: Boolean) { sp.edit().putBoolean("force_ipv4", v).apply(); _forceIpv4.value = v }
    fun setMotionStop(v: Int) { sp.edit().putInt("motion_stop", v).apply(); _motionStop.value = v }
    fun setOutline(v: Boolean) { sp.edit().putBoolean("outline", v).apply(); _outline.value = v }
    fun setNativeEncoder(v: Boolean) { sp.edit().putBoolean("native_encoder", v).apply(); _nativeEncoder.value = v }
    fun setSaveBoth(v: Boolean) { sp.edit().putBoolean("save_both", v).apply(); _saveBoth.value = v }

    /** Last successful yt-dlp update check (ms since epoch), 0 = never. */
    /** Size of the yt-dlp file the two values around this describe; see YtDlp.stateFits. */
    var ytDlpSize: Long
        get() = sp.getLong("ytdlp_size", 0)
        set(v) { sp.edit().putLong("ytdlp_size", v).apply() }

    var ytDlpCheckedAt: Long
        get() = sp.getLong("ytdlp_checked_at", 0)
        set(v) { sp.edit().putLong("ytdlp_checked_at", v).apply() }

    /** Version string of the yt-dlp file in use, as reported by `yt-dlp --version`. */
    var ytDlpVersion: String?
        get() = sp.getString("ytdlp_version", null)
        set(v) { sp.edit().putString("ytdlp_version", v).apply() }
}
