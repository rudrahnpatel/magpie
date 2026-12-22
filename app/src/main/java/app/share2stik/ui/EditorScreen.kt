package app.share2stik.ui

import android.view.ViewGroup
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.widget.ImageView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material3.FilterChip
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import app.share2stik.media.AnimatedSticker
import app.share2stik.media.Aspect
import app.share2stik.media.Crop
import app.share2stik.media.StickerImage
import app.share2stik.media.VideoSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import android.os.SystemClock
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.produceState
import app.share2stik.Prefs
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import app.share2stik.core.Core
import app.share2stik.wa.WhatsApp
import kotlinx.coroutines.delay
import java.util.Locale

const val FAVOURITE_HINT = "In WhatsApp, long-press the sticker → Add to favourites."

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(vm: MainViewModel, editor: Editor, onSettings: () -> Unit) {
    val message by vm.message.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(message) { message?.let { snack.showSnackbar(it); vm.consumeMessage() } }

    val title = when (editor) {
        // A section shows where it sits first ("12:03–12:13 of 24:51 · Title"): long titles get cut at the end.
        is Editor.Ready -> editor.auto?.title ?: if (editor.edit != null) "Edit · " + (editor.media.title ?: "sticker") else (editor.media.section?.let { it.label() + " · " } ?: "") + (editor.media.title ?: "New sticker")
        is Editor.Saved -> if (editor.edited) "Sticker updated" else if (editor.count > 1) "${editor.count} stickers saved" else "Sticker saved"
        else -> "New sticker"
    }
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = { vm.cancel() }) { Icon(Icons.Outlined.Close, "Close") } },
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            when (editor) {
                is Editor.Preparing -> Preparing(editor, vm)
                is Editor.Failed -> Failed(editor, vm, onSettings)
                is Editor.Ready -> if (editor.auto != null) AutoProgress(editor, editor.auto, vm) else ReadyEditor(editor, vm)
                is Editor.Saved -> SavedView(editor, vm)
                Editor.Closed -> {}
            }
        }
    }
}

@Composable
private fun Preparing(s: Editor.Preparing, vm: MainViewModel) {
    val debug by Prefs.debug.collectAsStateWithLifecycle()
    val log by vm.log.collectAsStateWithLifecycle()
    // Elapsed seconds, ticking once a second: no endless progress animation (it kept the CPU busy).
    val elapsed by produceState(0L, s.since) {
        while (true) {
            value = (SystemClock.elapsedRealtime() - s.since) / 1000
            delay(1000)
        }
    }
    Column(
        Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = if (debug) Arrangement.Top else Arrangement.Center,
    ) {
        if (debug) Spacer(Modifier.height(8.dp))
        Text(s.stage, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(14.dp))
        LinearProgressIndicator(
            progress = { s.progress ?: 0f },
            modifier = Modifier.fillMaxWidth(),
            drawStopIndicator = {},
            gapSize = 0.dp,
        )
        Text(
            buildString {
                if (s.progress != null && s.detail == null) append("${(s.progress * 100).toInt()}%")
                s.detail?.let { append(it) }
                if (isNotEmpty()) append(" · ")
                append("${elapsed} s")
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
        if (s.canCancel) {
            Spacer(Modifier.height(16.dp))
            OutlinedButton(onClick = { vm.cancel() }) { Text("Cancel") }
        }
        if (debug) {
            log?.let {
                Spacer(Modifier.height(16.dp))
                LiveLogPanel(it, Modifier.fillMaxWidth().weight(1f), height = null)
            }
        }
    }
}

/** One-tap background change: what it's doing, instead of the editor. */
@Composable
private fun AutoProgress(s: Editor.Ready, auto: Auto, vm: MainViewModel) {
    val cut = s.cutProgress
    Preparing(
        Editor.Preparing(
            stage = s.savingStage ?: "Making the sticker…",
            progress = cut?.let { if (it.total > 0) it.done.toFloat() / it.total else null },
            canCancel = s.savingStage != "Saving…",
            detail = cut?.let { "Frame ${it.done} of ${it.total}" },
            since = auto.since,
        ),
        vm,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Failed(s: Editor.Failed, vm: MainViewModel, onSettings: () -> Unit) {
    val debug by Prefs.debug.collectAsStateWithLifecycle()
    val log by vm.log.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = if (debug) Arrangement.Top else Arrangement.Center,
    ) {
        Text(s.title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(s.message, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(20.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (s.retry != null) Button(onClick = s.retry) { Text("Try again") }
            if (s.suggestUpdate) FilledTonalButton(onClick = { vm.updateYtDlp(then = s.retry) }) { Text("Update yt-dlp") }
            if (s.networkHint) FilledTonalButton(onClick = onSettings) { Text("Settings") }
            TextButton(onClick = { vm.cancel() }) { Text("Close") }
        }
        if (debug) {
            Spacer(Modifier.height(16.dp))
            val l = log
            if (l != null) LiveLogPanel(l, Modifier.fillMaxWidth().weight(1f), height = null)
            else if (s.raw != null) LogPanel(s.raw.lines(), { s.raw }, "error", Modifier.fillMaxWidth().weight(1f), height = null)
        }
    }
}

private fun secs(t: Double) = String.format(Locale.ROOT, "%.1f s", t)

private fun clock(t: Double): String {
    val ms = (t * 1000).toLong()
    return String.format(Locale.ROOT, "%d:%02d.%d", ms / 60000, (ms / 1000) % 60, (ms % 1000) / 100)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReadyEditor(s: Editor.Ready, vm: MainViewModel) {
    val ctx = LocalContext.current
    val packs by vm.packs.collectAsStateWithLifecycle()
    val strip by vm.filmstrip.collectAsStateWithLifecycle()
    val limits = Core.limits

    // Player for the preview; "Play clip" loops the selection with sound.
    val player = remember(s.media.video) {
        ExoPlayer.Builder(ctx).build().apply {
            setMediaItem(MediaItem.fromUri(s.media.video.toURI().toString()))
            repeatMode = Player.REPEAT_MODE_OFF
            prepare()
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    var playing by remember { mutableStateOf(false) }
    var playhead by remember { mutableStateOf<Double?>(null) }
    LaunchedEffect(playing, s.range) {
        if (!playing) {
            player.pause()
            player.seekTo(((if (s.animated) s.range.start else s.frameTime) * 1000).toLong())
            playhead = null
            return@LaunchedEffect
        }
        player.seekTo((s.range.start * 1000).toLong())
        player.play()
        while (true) {
            val pos = player.currentPosition / 1000.0
            playhead = pos
            if (pos >= s.range.end || player.playbackState == Player.STATE_ENDED) {
                player.seekTo((s.range.start * 1000).toLong())
                player.play()
            }
            delay(40)
        }
    }
    LaunchedEffect(s.frameTime) { if (!playing && !s.animated) player.seekTo((s.frameTime * 1000).toLong()) }

    // Packs of the sticker's kind only: WhatsApp packs are all-animated or all-still.
    val kindPacks = packs.filter { it.pack.animated == s.animated }
    var packChoice by rememberSaveable(s.animated) { mutableStateOf<String?>(null) } // null = new pack
    var chosenOnce by rememberSaveable(s.animated) { mutableStateOf(false) }
    LaunchedEffect(kindPacks, s.animated) {
        if (!chosenOnce || kindPacks.none { it.pack.identifier == packChoice }) {
            packChoice = kindPacks.lastOrNull { it.status.free > 0 }?.pack?.identifier
            chosenOnce = true
        }
    }
    var newName by rememberSaveable { mutableStateOf("") }
    val chosen = kindPacks.firstOrNull { it.pack.identifier == packChoice }
    val haveInPack = chosen?.status?.count ?: 0
    var quickAdd by rememberSaveable { mutableStateOf(true) }
    // An edit goes back where it was, unless its kind changed: a pack is all-animated or all-still.
    val edit = s.edit
    val moving = edit != null && edit.animated != s.animated
    val inPlace = edit != null && !moving
    val wantBoth by Prefs.saveBoth.collectAsStateWithLifecycle()
    val both = wantBoth && s.removeBg && edit == null
    val adding = if (both) 2 else 1
    val fillers = fillersNeeded(haveInPack, adding)
    val quickAddApplies = !inPlace && fillers > 0
    val fits = inPlace || chosen == null || chosen.status.free >= adding
    // A stored piece shows the times of the video it came from.
    val origin = if (edit != null) s.origin else 0.0

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        s.editNote?.let {
            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.large) {
                Text(it, Modifier.fillMaxWidth().padding(12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
            }
        }
        // Video, large, with the crop box on top.
        Box(
            Modifier.fillMaxWidth().height(300.dp).clip(MaterialTheme.shapes.medium)
                .background(MaterialTheme.colorScheme.surfaceContainerLowest),
            contentAlignment = Alignment.Center,
        ) {
            val v = s.video
            val ratio = if (v != null) v.width.toFloat() / v.height else 9f / 16f
            // The whole frame, letterboxed (never filled/cropped), so the crop box maps 1:1 onto it.
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val (fw, fh) = StickerImage.fitInside(maxWidth.value, maxHeight.value, ratio)
            Box(Modifier.size(fw.dp, fh.dp)) {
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
                )
                if (v != null) CropOverlay(s.crop, v, onChange = vm::setCrop, modifier = Modifier.fillMaxSize())
            }
            }
        }
        // Crop shape
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Aspect.entries.forEach { a ->
                FilterChip(
                    selected = s.crop.aspect == a,
                    onClick = { vm.setCrop(Crop(a)) },
                    label = { Text(a.label) },
                )
            }
        }

        // Selection
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = { playing = !playing }) {
                Icon(if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, null)
                Spacer(Modifier.width(6.dp))
                Text(if (playing) "Stop" else "Play clip")
            }
            Spacer(Modifier.weight(1f))
            Column(horizontalAlignment = Alignment.End) {
                Text(secs(s.range.length), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Text(
                    "${clock(origin + s.range.start)} – ${clock(origin + s.range.end)} · max ${limits.maxClipS.toInt()} s",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        ClipSelector(
            peaks = s.peaks,
            duration = s.duration,
            range = s.range,
            playhead = playhead,
            onChange = { a, b, h -> vm.adjust(a, b, h) },
            strip = strip,
            onWindow = { ws, span -> vm.loadFilmstrip(ws, span, 8) },
            replay = s.replay?.graph,
        )
        s.replay?.let { ReplayRow(it, s.range, onNext = vm::nextPeak) }

        // Sticker: kind, live preview, motion / frame
        Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = s.animated, onClick = { vm.setAnimated(true) },
                        shape = SegmentedButtonDefaults.itemShape(0, 2), enabled = s.video != null,
                    ) { Text("Animated") }
                    SegmentedButton(
                        selected = !s.animated, onClick = { vm.setAnimated(false) },
                        shape = SegmentedButtonDefaults.itemShape(1, 2),
                    ) { Text("Still") }
                }
                RemoveBgRow(s, vm)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(116.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest),
                        contentAlignment = Alignment.Center,
                    ) {
                        val v = s.variants
                        // The chosen stop if it's done, else the nearest finished one while it encodes.
                        val shown = v.results[s.motionStop] ?: v.results.minByOrNull { kotlin.math.abs(it.key - s.motionStop) }?.value
                        when {
                            s.animated && shown != null -> AnimatedWebp(shown.file, Modifier.fillMaxSize().padding(4.dp))
                            s.preview != null -> Image(s.preview.asImageBitmap(), "Sticker", Modifier.fillMaxSize().padding(4.dp))
                            else -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                        }
                        if (s.animated && v.results[s.motionStop] == null && v.error == null && s.motionStop !in v.failed) {
                            CircularProgressIndicator(
                                Modifier.align(Alignment.BottomEnd).padding(6.dp).size(14.dp),
                                strokeWidth = 2.dp,
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        if (s.animated) {
                            Text("Smooth ↔ Sharp", style = MaterialTheme.typography.titleSmall)
                            Slider(
                                value = s.motionStop.toFloat(),
                                onValueChange = { vm.setMotion(it.roundToInt()) },
                                valueRange = 0f..(AnimatedSticker.FPS_STOPS.size - 1).toFloat(),
                                steps = AnimatedSticker.FPS_STOPS.size - 2,
                            )
                            StopTicks(s.variants, s.motionStop)
                            val v = s.variants
                            val done = v.results[s.motionStop]
                            val failed = v.failed[s.motionStop]
                            val proxyP by vm.proxyProgress.collectAsState().value.collectAsState()
                            val fps = AnimatedSticker.FPS_STOPS[s.motionStop]
                            val fallback = if (failed != null) vm.fallbackStop(s)?.let { AnimatedSticker.FPS_STOPS[it] } else null
                            Text(
                                when {
                                    v.error != null -> v.error
                                    failed != null -> "$failed: saving uses ${fallback ?: "a lower"} fps"
                                    done != null -> (if (s.autoMotion) "Auto · " else "") + done.label() + " ✓"
                                    v.estimates[s.motionStop] != null -> v.estimates.getValue(s.motionStop)
                                    v.stage == "Optimizing video…" -> "Optimizing video… ${(proxyP * 100).roundToInt()}%"
                                    else -> v.stage ?: ""
                                },
                                style = MaterialTheme.typography.bodySmall,
                                // Only a real failure is red; a soft picture or a fallback fps is just a note.
                                color = if (v.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            val q = done?.rung?.q ?: v.estimateQ[s.motionStop]
                            if (failed == null && q != null && q < 30) {
                                Text(
                                    if (s.motionStop < AnimatedSticker.FPS_STOPS.lastIndex) "Soft picture at $fps fps; a lower fps is sharper"
                                    else "Soft picture; a shorter clip is sharper",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        } else {
                            Text("Frame at ${clock(origin + s.frameTime)}", style = MaterialTheme.typography.titleSmall)
                            if (s.range.length > 0.05) {
                                Slider(
                                    value = s.frameTime.toFloat(),
                                    onValueChange = { vm.setFrame(it.toDouble()) },
                                    valueRange = s.range.start.toFloat()..s.range.end.toFloat(),
                                )
                            }
                        }
                    }
                }
            }
        }

        // Pack
        if (edit != null) EditNote(edit, s.animated)
        if (!inPlace) {
            PackPicker(kindPacks, s.animated, adding, packChoice, onChoose = { packChoice = it }, newName = newName, onNewName = { newName = it })
            if (!fits) {
                Text(
                    "This pack has room for ${chosen?.status?.free ?: 0} more; ${if (both) "both versions need 2 places" else "pick another"}.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (quickAddApplies) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Quick add", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "WhatsApp needs 3 stickers per pack. Fill the gap with $fillers " +
                                (if (fillers == 1) "copy" else "copies") + (if (s.animated) " of this clip" else " using nearby frames") +
                                ", so you can add it now. New stickers replace fillers later.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(checked = quickAdd, onCheckedChange = { quickAdd = it })
                }
            }
        }

        Button(
            onClick = { playing = false; vm.save(packChoice, newName, quickAdd && quickAddApplies, both) },
            enabled = !s.saving && fits && !(moving && edit.mustStay),
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) {
            if (s.saving) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                Spacer(Modifier.width(10.dp))
                Text(s.savingStage ?: "Making sticker…")
            } else {
                Text(if (edit != null) "Save changes" else if (both) "Make 2 stickers" else if (s.animated) "Make animated sticker" else "Make sticker")
            }
        }
        DebugPanelIfOn(vm)
        Spacer(Modifier.height(16.dp))
    }
}

/** Plays an animated WebP (API 28+); older phones show its first frame. */
@Composable
fun AnimatedWebp(file: File, modifier: Modifier = Modifier) {
    val drawable by produceState<Drawable?>(null, file) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                if (Build.VERSION.SDK_INT >= 28) ImageDecoder.decodeDrawable(ImageDecoder.createSource(file))
                else BitmapDrawable(null, BitmapFactory.decodeFile(file.absolutePath))
            }.getOrNull()
        }
    }
    AndroidView(
        factory = { c -> ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_CENTER } },
        update = { iv ->
            iv.setImageDrawable(drawable)
            (drawable as? Animatable)?.start()
        },
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PackPicker(
    packs: List<Core.PackEntry>,
    animated: Boolean,
    /** How many places the pack must have. */
    need: Int,
    choice: String?,
    onChoose: (String?) -> Unit,
    newName: String,
    onNewName: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val chosen = packs.firstOrNull { it.pack.identifier == choice }
    val kind = if (animated) "animated" else "still"
    val label = chosen?.let { "${it.pack.name} (${it.status.count})" } ?: "New $kind pack"
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ExposedDropdownMenuBox(expanded = open, onExpandedChange = { open = it }) {
            OutlinedTextField(
                value = label,
                onValueChange = {},
                readOnly = true,
                label = { Text("Save to $kind pack") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            )
            DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.exposedDropdownSize()) {
                packs.forEach { e ->
                    val full = e.status.free < need
                    DropdownMenuItem(
                        text = { Text("${e.pack.name} (${e.status.count})", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        enabled = !full,
                        onClick = { onChoose(e.pack.identifier); open = false },
                    )
                }
                DropdownMenuItem(text = { Text("New $kind pack") }, onClick = { onChoose(null); open = false })
            }
        }
        if (chosen == null) {
            OutlinedTextField(
                value = newName,
                onValueChange = { onNewName(it.take(60)) },
                label = { Text("Pack name (optional)") },
                placeholder = { Text("My sounds ${packs.size + 1}") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** Where an edited sticker goes when it's saved. */
@Composable
internal fun EditNote(edit: EditTarget, animated: Boolean) {
    val moving = edit.animated != animated
    val was = if (edit.animated) "animated" else "still"
    Text(
        when {
            !moving -> "Replaces the sticker in “${edit.packName}”." +
                when (edit.fillers) { 0 -> ""; 1 -> " Its filler is remade too."; else -> " Its ${edit.fillers} fillers are remade too." }
            edit.mustStay -> "“${edit.packName}” holds only $was stickers and is in WhatsApp, where it needs at least 3. " +
                "Add another sticker to it before changing this one's kind."
            else -> "“${edit.packName}” holds only $was stickers. Pick ${if (animated) "an animated" else "a still"} pack: " +
                "the sticker moves there" + if (edit.fillers > 0) " and its fillers are deleted." else "."
        },
        style = MaterialTheme.typography.bodyMedium,
        color = if (moving && edit.mustStay) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SavedView(s: Editor.Saved, vm: MainViewModel) {
    val ctx = LocalContext.current
    val add = rememberAddToWhatsApp(vm)
    val packs by vm.packs.collectAsStateWithLifecycle()
    val entry = packs.firstOrNull { it.pack.identifier == s.packId }
    val status = entry?.status ?: s.status
    val pack = entry?.pack ?: s.result.pack
    val sticker = pack.stickers.firstOrNull { it.id == s.result.stickerId }
    val player = rememberSoundPlayer()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (sticker != null && pack.animated) {
                AnimatedWebp(
                    vm.imageFile(pack.identifier, sticker.imageFile),
                    Modifier.size(112.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainer),
                )
                Spacer(Modifier.width(14.dp))
            } else if (sticker != null) {
                StickerThumb(
                    vm.imageFile(pack.identifier, sticker.imageFile), pack.imageDataVersion, false,
                    player.playingId == sticker.id, size = 112,
                    modifier = Modifier.clip(RoundedCornerShape(14.dp)).then(
                        Modifier.background(MaterialTheme.colorScheme.surfaceContainer)
                    ),
                )
                Spacer(Modifier.width(14.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(if (s.edited) "Updated in ${pack.name}" else "Saved to ${pack.name}", style = MaterialTheme.typography.titleMedium)
                Text(
                    buildString {
                        append("${status.count} sound${if (status.count == 1) "" else "s"} in the pack")
                        if (s.result.variantsAdded > 0) append(if (s.edited) " · ${s.result.variantsAdded} filler remade" else " (${s.result.variantsAdded} filler)")
                        if (s.result.variantsRemoved > 0) append(" · replaced a filler")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (sticker?.soundFile != null) {
                    TextButton(onClick = { vm.soundFile(pack.identifier, sticker.soundFile)?.let { player.toggle(sticker.id, it) } }) {
                        Text(if (player.playingId == sticker.id) "Stop" else "Play sound")
                    }
                }
            }
        }

        s.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (s.edited && pack.addedToWhatsApp) {
            Text("WhatsApp still shows the old sticker until you update the pack there.", style = MaterialTheme.typography.bodyMedium)
        }
        Button(
            onClick = { add(pack.identifier, pack.name) },
            enabled = status.ready,
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) { Text(if (pack.addedToWhatsApp) "Update in WhatsApp" else "Add to WhatsApp") }
        when {
            status.needsMore > 0 -> Text(
                "Add ${status.needsMore} more sound${if (status.needsMore == 1) "" else "s"} to send this pack to WhatsApp.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            status.issues.isNotEmpty() -> Text(status.issues.first(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            else -> Text(FAVOURITE_HINT, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        s.alsoChanged?.let { (id, name) ->
            FilledTonalButton(onClick = { add(id, name) }, modifier = Modifier.fillMaxWidth()) {
                Text("Update “$name” in WhatsApp", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        OutlinedButton(
            onClick = { s.soundFile?.let { WhatsApp.shareAudio(ctx, it, s.title) } },
            enabled = s.soundFile?.exists() == true,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Share as audio") }
        Text(
            "Sends just this clip as a voice/audio message: works right away, no pack needed.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = { vm.closeEditor() }, modifier = Modifier.align(Alignment.End)) { Text("Done") }
        DebugPanelIfOn(vm)
    }
}

/** The live job log under a screen's content, when debug mode is on. */
@Composable
private fun DebugPanelIfOn(vm: MainViewModel) {
    val debug by Prefs.debug.collectAsStateWithLifecycle()
    val log by vm.log.collectAsStateWithLifecycle()
    val l = log
    if (debug && l != null) LiveLogPanel(l, Modifier.fillMaxWidth(), height = 220.dp)
}

/** fps under each slider stop; a tick on the ones already encoded (moving there is instant). */
@Composable
private fun StopTicks(v: Editor.Variants, selected: Int) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        AnimatedSticker.FPS_STOPS.forEachIndexed { i, fps ->
            val ready = i in v.results
            Text(
                (if (ready) "✓" else if (i in v.failed) "×" else "") + fps,
                style = MaterialTheme.typography.labelSmall,
                color = when {
                    i == selected -> MaterialTheme.colorScheme.primary
                    ready -> MaterialTheme.colorScheme.onSurface
                    else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                },
            )
        }
    }
}
