package app.share2stik.ui

import android.graphics.Bitmap
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import app.share2stik.Prefs
import app.share2stik.core.SectionCore
import app.share2stik.media.JobLog
import app.share2stik.media.Sections
import app.share2stik.media.StreamClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** A long video waiting for the user to pick a part. Answered once, through [answer]. */
class SectionRequest(
    val url: String,
    val probe: SectionCore.Probe,
    /** The link's own timestamp (YouTube `t=`). */
    val linkStartS: Double?,
    /** The window picked last time for this link ("Try again"). */
    val last: Sections.Choice.Window?,
    /** Open on the most replayed part when neither of those is there. */
    val suggest: Boolean,
    private val deferred: CompletableDeferred<Sections.Choice>,
) {
    fun answer(c: Sections.Choice) {
        deferred.complete(c)
    }
}

/**
 * Bridges the download coroutine and the picker screen: [ask] shows the picker and suspends
 * until the user answers; cancelling the job (Close / back) takes the picker down.
 */
class SectionPickerHost {
    private val _request = MutableStateFlow<SectionRequest?>(null)
    val request: StateFlow<SectionRequest?> = _request

    suspend fun ask(url: String, probe: SectionCore.Probe, linkStartS: Double?, suggest: Boolean): Sections.Choice {
        val d = CompletableDeferred<Sections.Choice>()
        _request.value = SectionRequest(url, probe, linkStartS, Sections.lastWindow(url), suggest, d)
        try {
            return d.await()
        } finally {
            _request.value = null
        }
    }
}

private sealed interface PreviewState {
    data object Loading : PreviewState
    data object Ready : PreviewState
    data class Failed(val why: String) : PreviewState
}

/** Builds the stream preview player: OkHttp (IPv4 when forced) with yt-dlp's headers for the format. */
@OptIn(UnstableApi::class)
private fun previewPlayer(ctx: android.content.Context, p: SectionCore.Preview): ExoPlayer {
    val ds = OkHttpDataSource.Factory(StreamClient.client()).setDefaultRequestProperties(p.headers)
    p.headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.let { ds.setUserAgent(it.value) }
    return ExoPlayer.Builder(ctx)
        .setMediaSourceFactory(DefaultMediaSourceFactory(ctx).setDataSourceFactory(ds))
        .build()
        .apply {
            setMediaItem(MediaItem.fromUri(p.url))
            prepare()
        }
}

@Composable
fun SectionPickerScreen(req: SectionRequest, log: JobLog?, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val limits = SectionCore.limits
    val probe = req.probe
    val preview = probe.preview

    val player = remember(req) {
        if (preview == null || probe.isLive) null else previewPlayer(ctx, preview).also {
            log?.add("section", "preview: streaming format ${preview.formatId} (${preview.height ?: "?"}p)")
        }
    }
    DisposableEffect(player) { onDispose { player?.release() } }

    var state by remember(req) {
        mutableStateOf<PreviewState>(
            when {
                probe.isLive -> PreviewState.Failed("live stream")
                preview == null -> PreviewState.Failed("this site gives no single-file stream to preview")
                else -> PreviewState.Loading
            },
        )
    }
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableDoubleStateOf(0.0) }
    var playerDuration by remember { mutableStateOf<Double?>(null) }
    val duration = probe.duration ?: playerDuration

    // Start where the user was last time, else where the link points, else on the most replayed part, else at 0.
    val replay = probe.replay
    val first = remember(req) {
        val w = firstWindow(req)
        SectionCore.plan(w.first, w.second, probe.duration)
    }
    var start by remember(req) { mutableDoubleStateOf(first.start) }
    var end by remember(req) { mutableDoubleStateOf(first.end) }
    var startText by remember(req) { mutableStateOf(Sections.clock(first.start)) }
    var endText by remember(req) { mutableStateOf(Sections.clock(first.end)) }

    fun setWindow(s: Double, e: Double?) {
        val p = SectionCore.plan(s, e, duration)
        start = p.start
        end = p.end
        startText = Sections.clock(p.start)
        endText = Sections.clock(p.end)
    }

    DisposableEffect(player) {
        val l = object : Player.Listener {
            override fun onPlaybackStateChanged(s: Int) {
                if (s == Player.STATE_READY && state == PreviewState.Loading) {
                    state = PreviewState.Ready
                    player?.duration?.takeIf { it > 0 }?.let { playerDuration = it / 1000.0 }
                    log?.add("section", "preview ready")
                    player?.seekTo((start * 1000).toLong())
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }

            override fun onPlayerError(error: PlaybackException) {
                val why = (error.cause?.message ?: error.errorCodeName).take(120)
                log?.add("section!", "preview failed: ${error.errorCodeName}: ${error.cause?.message}")
                state = PreviewState.Failed(why)
            }
        }
        player?.addListener(l)
        onDispose { player?.removeListener(l) }
    }
    // A stream that never starts (stalled route, slow host) counts as failed after 20 s.
    LaunchedEffect(player) {
        if (player == null) return@LaunchedEffect
        delay(20_000)
        if (state == PreviewState.Loading) {
            log?.add("section!", "preview: no picture after 20 s")
            player.stop()
            state = PreviewState.Failed("the stream didn't start in 20 s")
        }
    }
    LaunchedEffect(player, state) {
        if (player == null || state != PreviewState.Ready) return@LaunchedEffect
        while (true) {
            position = player.currentPosition / 1000.0
            delay(200)
        }
    }

    val thumb by produceState<Bitmap?>(null, probe.thumbnail, state) {
        if (state is PreviewState.Failed && probe.thumbnail != null && value == null) {
            value = withContext(Dispatchers.IO) { StreamClient.thumbnail(probe.thumbnail) }
        }
    }

    val plan = SectionCore.plan(start, end, duration)
    val startTyped = SectionCore.parseTimestamp(startText)
    val endTyped = SectionCore.parseTimestamp(endText)
    val valid = startTyped != null && endTyped != null && endTyped > startTyped

    Scaffold(topBar = { ScreenBar("Pick a part", onClose, close = true, subtitle = probe.title ?: "Long video") }) { pad ->
        MakeLayout(
            modifier = Modifier.padding(top = pad.calculateTopPadding()),
            ratio = 16f / 9f,
            shapes = null,
            // Preview: the stream, or the thumbnail when it can't play.
            stage = {
                if (player != null && state !is PreviewState.Failed) {
                    AndroidView(
                        factory = { c ->
                            PlayerView(c).apply {
                                useController = false
                                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                                this.player = player
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                        // The picture is put away while the keyboard is up.
                        onRelease = { it.player = null },
                    )
                    if (state == PreviewState.Loading) CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp)
                } else {
                    thumb?.let { Image(it.asImageBitmap(), "Video thumbnail", Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                }
            },
            bar = {
                if (probe.isLive) {
                    MainButton("Close", onClose, Modifier.fillMaxWidth())
                } else {
                    if (!valid) {
                        Quiet("Times look like 1:23 or 1:02:03, and end comes after start.", error = true)
                    } else Column {
                        Text(
                            buildString {
                                append("${(plan.end - plan.start).toInt()} s · ${Sections.clock(plan.start)}–${Sections.clock(plan.end)}")
                                if (endTyped != null && endTyped - start > limits.maxWindowS) append(" (capped at ${limits.maxWindowS.toInt()} s)")
                            },
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Quiet(
                            "Downloads ${(plan.dlEnd - plan.dlStart).toInt()} s, with a little spare on each side" +
                                (duration?.let { ", not all ${Sections.clock(it)}" } ?: "") + ".",
                        )
                    }
                    MainButton(
                        "Download this part",
                        {
                            player?.pause()
                            req.answer(Sections.Choice.Window(plan.start, plan.end))
                        },
                        Modifier.fillMaxWidth(),
                        enabled = valid,
                    )
                }
            },
        ) {
            if (probe.isLive) {
                Remark("This is a live stream, which can't be cut here. Try again once it has ended.")
            } else {
                Quiet("Pick up to ${limits.maxWindowS.toInt()} s. Only that part is downloaded.")
                (state as? PreviewState.Failed)?.let { f ->
                    Remark("The preview can't play here (${f.why}). Type the start and end below instead.")
                }

                if (player != null && state == PreviewState.Ready) {
                    // Transport + scrub bar with the marked window under it, then marking.
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            FilledTonalIconButton(onClick = { if (playing) player.pause() else player.play() }, modifier = Modifier.size(Magpie.Touch)) {
                                Icon(if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, if (playing) "Pause" else "Play")
                            }
                            Spacer(Modifier.width(10.dp))
                            Text(
                                Sections.clock(position) + (duration?.let { " / " + Sections.clock(it) } ?: ""),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                            )
                        }
                        val max = (duration ?: (position + 60.0)).toFloat().coerceAtLeast(1f)
                        Column {
                            replay?.let { ReplayTimeline(it, max.toDouble(), replayTrack) }
                            Slider(
                                value = position.toFloat().coerceIn(0f, max),
                                onValueChange = { v ->
                                    position = v.toDouble()
                                    player.seekTo((v * 1000).toLong())
                                },
                                valueRange = 0f..max,
                            )
                            WindowStrip(start, end, max.toDouble(), Modifier.fillMaxWidth().padding(horizontal = if (replay != null) TRACK_INSET else 10.dp).height(6.dp))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(Magpie.Gap)) {
                            SideButton("Start here", {
                                val s = position
                                val keep = end - start
                                setWindow(s, if (end > s && keep <= limits.maxWindowS) s + keep else null)
                            }, Modifier.weight(1f))
                            SideButton("End here", {
                                val e = position
                                if (e <= start) setWindow((e - limits.defaultWindowS).coerceAtLeast(0.0), e) else setWindow(start, e)
                            }, Modifier.weight(1f))
                        }
                    }
                }

                if (replay != null) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Without a preview there's no scrub bar to draw it over: the graph on its own.
                    if (player == null || state != PreviewState.Ready) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val total = duration ?: replay.end
                        ReplayTimeline(replay, total, replayTrack)
                        WindowStrip(start, end, total, Modifier.fillMaxWidth().padding(horizontal = TRACK_INSET).height(6.dp))
                    }
                    ReplayChips(replay, start, end, limits.defaultWindowS) { p ->
                        setWindow(p.window.start, p.window.end)
                        player?.takeIf { state == PreviewState.Ready }?.seekTo((start * 1000).toLong())
                    }
                }

                // Typed times (also the only way when the preview can't play).
                Row(horizontalArrangement = Arrangement.spacedBy(Magpie.Gap)) {
                    OutlinedTextField(
                        value = startText,
                        onValueChange = { t ->
                            startText = t
                            SectionCore.parseTimestamp(t)?.let { s ->
                                start = s
                                if (end <= s || end - s > limits.maxWindowS) {
                                    end = SectionCore.plan(s, null, duration).end
                                    endText = Sections.clock(end)
                                }
                                player?.takeIf { state == PreviewState.Ready }?.seekTo((s * 1000).toLong())
                            }
                        },
                        label = { Text("Start") },
                        placeholder = { Text("12:03") },
                        isError = startTyped == null,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = endText,
                        onValueChange = { t ->
                            endText = t
                            SectionCore.parseTimestamp(t)?.let { end = it }
                        },
                        label = { Text("End") },
                        placeholder = { Text("12:13") },
                        isError = endTyped == null || endTyped <= start,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
                        modifier = Modifier.weight(1f),
                    )
                }
                SideButton(
                    "Download the whole video",
                    {
                        player?.pause()
                        req.answer(Sections.Choice.Whole)
                    },
                    Modifier.fillMaxWidth(),
                )
            }
            val debug by Prefs.debug.collectAsStateWithLifecycle()
            if (debug && log != null) LiveLogPanel(log, Modifier.fillMaxWidth(), height = 220.dp)
        }
    }
}

/** Half the slider's 4 dp thumb: where its track begins and ends, so the graph lines up with it. */
private val TRACK_INSET = 2.dp
private val replayTrack = Modifier.fillMaxWidth().padding(horizontal = TRACK_INSET).height(36.dp)

/** Where the picker opens: the last window ("Try again") > the link's time > the best peak > 0. End null = the default length. */
internal fun firstWindow(req: SectionRequest): Pair<Double, Double?> {
    req.last?.let { return it.start to it.end }
    req.linkStartS?.let { return it to null }
    val peak = req.probe.replay?.peaks?.firstOrNull()?.takeIf { req.suggest }
    return if (peak != null) peak.window.start to peak.window.end else 0.0 to null
}

/** The marked window on the video's timeline, drawn under the scrub bar. */
@Composable
private fun WindowStrip(start: Double, end: Double, total: Double, modifier: Modifier) {
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val window = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val r = CornerRadius(size.height / 2)
        drawRoundRect(track, cornerRadius = r)
        if (total <= 0) return@Canvas
        val x0 = (start / total).coerceIn(0.0, 1.0).toFloat() * size.width
        val x1 = (end / total).coerceIn(0.0, 1.0).toFloat() * size.width
        drawRoundRect(window, topLeft = Offset(x0, 0f), size = Size((x1 - x0).coerceAtLeast(3.dp.toPx()), size.height), cornerRadius = r)
    }
}
