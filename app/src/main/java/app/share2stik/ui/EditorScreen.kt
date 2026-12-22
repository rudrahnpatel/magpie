package app.share2stik.ui

import android.os.SystemClock
import android.view.ViewGroup
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import app.share2stik.Prefs
import app.share2stik.core.Core
import app.share2stik.media.AnimatedSticker
import app.share2stik.media.Crop
import app.share2stik.wa.WhatsApp
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

const val FAVOURITE_HINT = "In WhatsApp, hold the sticker and choose Add to favourites."

@Composable
fun EditorScreen(vm: MainViewModel, editor: Editor, onSettings: () -> Unit) {
    val snack = rememberMessages(vm)
    val title = when (editor) {
        // A section shows where it sits first ("12:03–12:13 of 24:51 · Title"): long titles get cut at the end.
        is Editor.Ready -> editor.auto?.title ?: if (editor.finishing && editor.edit == null) "Your sticker" else if (editor.edit != null) "Edit · " + (editor.media.title ?: "sticker") else (editor.media.section?.let { it.label() + " · " } ?: "") + (editor.media.title ?: "New sticker")
        is Editor.Saved -> if (editor.edited) "Sticker updated" else if (editor.count > 1) "${editor.count} stickers saved" else "Sticker saved"
        else -> "New sticker"
    }
    Scaffold(
        topBar = { ScreenBar(title, onLeave = vm::back, close = (editor as? Editor.Ready)?.finishing != true) },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(top = pad.calculateTopPadding())) {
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
        Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = if (debug) Arrangement.Top else Arrangement.Center,
    ) {
        Text(s.stage, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            s.progress?.let { "${(it * 100).toInt()}%" } ?: "$elapsed s",
            Modifier.padding(top = 4.dp, bottom = 14.dp), style = MaterialTheme.typography.displayLarge,
        )
        LinearProgressIndicator(
            progress = { s.progress ?: 0f },
            modifier = Modifier.fillMaxWidth(),
            drawStopIndicator = {},
            gapSize = 0.dp,
        )
        Quiet(listOfNotNull(s.detail, "$elapsed s".takeIf { s.progress != null }).joinToString(" · "), Modifier.padding(top = 8.dp), maxLines = 2)
        if (s.canCancel) {
            Spacer(Modifier.height(16.dp))
            SideButton("Cancel", vm::cancel)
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
        Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = if (debug) Arrangement.Top else Arrangement.Center,
    ) {
        Text(s.title, style = MaterialTheme.typography.displaySmall)
        Spacer(Modifier.height(8.dp))
        Text(s.message, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(20.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Magpie.Gap), verticalArrangement = Arrangement.spacedBy(Magpie.Gap)) {
            if (s.retry != null) MainButton("Try again", s.retry)
            if (s.suggestUpdate) SideButton("Update yt-dlp", { vm.updateYtDlp(then = s.retry) })
            if (s.networkHint) SideButton("Settings", onSettings)
            SideButton("Close", vm::cancel)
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

@Composable
private fun ReadyEditor(s: Editor.Ready, vm: MainViewModel) {
    val ctx = LocalContext.current
    val packs by vm.packs.collectAsStateWithLifecycle()
    val strip by vm.filmstrip.collectAsStateWithLifecycle()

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
    var emojis by rememberSaveable(s.media.jobDir.path) { mutableStateOf(emptyList<String>()) }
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

    var picking by rememberSaveable { mutableStateOf(false) }
    var texting by rememberSaveable(s.media.jobDir.path) { mutableStateOf(false) }
    var textChosen by rememberSaveable(s.media.jobDir.path) { mutableStateOf<Int?>(null) }
    val v = s.video
    // Step 1: which part, which piece of the picture, and the words. Nothing is encoded yet.
    if (!s.finishing) MakeLayout(
        Modifier, ratio = if (texting) 1f else if (v != null) v.width.toFloat() / v.height else 9f / 16f, keep = texting,
        shapes = if (texting) null else Shapes(s.crop.aspect, enabled = v != null) { vm.setCrop(Crop(it)) },
        stage = {
            if (texting) TextStage(s.preview, s.caption, textChosen, true, { textChosen = it }, vm::setCaption)
            else AndroidView(
                factory = { c ->
                    PlayerView(c).apply {
                        useController = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        this.player = player
                    }
                },
                modifier = Modifier.fillMaxSize(),
                onRelease = { it.player = null },
            )
            if (v != null && !texting) CropOverlay(s.crop, v, onChange = vm::setCrop, modifier = Modifier.fillMaxSize())
        },
        bar = { MainButton("Next", { playing = false; vm.next() }, Modifier.fillMaxWidth()) },
    ) {
        StageSwitch(texting, true) { texting = it; playing = false }
        if (texting) {
            TextPanel(s.caption, textChosen, true, { textChosen = it }, vm::setCaption)
            return@MakeLayout
        }
        s.editNote?.let { Remark(it) }
        ClipHead(playing, { playing = !playing }, s.range, origin)
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
        }
        DebugPanelIfOn(vm)
    }
    // Step 2: the sticker itself, and what changes how it's made.
    else MakeLayout(
        Modifier, ratio = 1f, shapes = null,
        stage = { StickerStage(s) },
        bar = {
            if (edit != null) EditNote(edit, s.animated)
            SaveBar(
                pack = if (inPlace) null else chosen?.pack?.name ?: newName.trim().ifEmpty { "New pack" }, onPack = { picking = true },
                note = if (fits) null else "This pack has room for ${chosen?.status?.free ?: 0} more; ${if (both) "both versions need 2 places" else "pick another"}.", problem = true,
                button = if (edit != null) "Save changes" else if (both) "Make 2 stickers" else "Make sticker",
                enabled = fits && !(moving && edit.mustStay), busy = if (s.saving) s.savingStage ?: "Making the sticker…" else null,
                onSave = { vm.save(packChoice, newName, quickAdd && quickAddApplies, both, emojis) },
            )
        },
    ) {
        StickerFacts(s, vm, origin)
        Segments(listOf(true to "Animated", false to "Still"), s.animated, vm::setAnimated, enabled = { !s.saving && (!it || v != null) })
        LookTiles(s, vm)
        // A stored sticker's emoji are changed in its sheet, without making it again.
        if (edit == null) EmojiPick(emojis, !s.saving) { emojis = it }
        if (quickAddApplies) CopiesSwitch(fillers, quickAdd, !s.saving) { quickAdd = it }
        DebugPanelIfOn(vm)
    }
    if (picking) PackSheet(kindPacks, s.animated, adding, packChoice, { packChoice = it }, newName, { newName = it }) { picking = false }
}

/** Over a clip selector: play it, how long it is, and where it sits. Shared with Photo + sound. */
@Composable
internal fun ClipHead(playing: Boolean, onPlay: () -> Unit, range: Core.Range, origin: Double) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(secs(range.length), style = MaterialTheme.typography.headlineMedium)
            Quiet("${clock(origin + range.start)} – ${clock(origin + range.end)} · up to ${Core.limits.maxClipS.toInt()} s")
        }
        SideButton(if (playing) "Stop" else "Play clip", onPlay, icon = if (playing) Icons.Filled.Stop else Icons.Filled.PlayArrow)
    }
}

/** The sticker as it will be sent, as big as the screen allows. */
@Composable
private fun StickerStage(s: Editor.Ready) {
    val v = s.variants
    val done = v.results[s.motionStop]
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // The chosen stop if it's done, else the nearest finished one while it encodes.
        val shown = done ?: v.results.minByOrNull { abs(it.key - s.motionStop) }?.value
        when {
            s.animated && shown != null -> AnimatedWebp(shown.file, Modifier.fillMaxSize().padding(10.dp))
            s.preview != null -> Captioned(s.preview, s.caption, Modifier.fillMaxSize().padding(10.dp))
            else -> CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
        }
        if (s.animated && done == null && v.error == null && v.failed[s.motionStop] == null) {
            CircularProgressIndicator(Modifier.align(Alignment.BottomEnd).padding(14.dp).size(20.dp), strokeWidth = 2.dp)
        }
    }
}

/** What is known about the sticker on the stage, and what decides how it moves or which frame it is. */
@Composable
private fun StickerFacts(s: Editor.Ready, vm: MainViewModel, origin: Double) {
    val v = s.variants
    val done = v.results[s.motionStop]
    val failed = v.failed[s.motionStop]
    val fps = AnimatedSticker.FPS_STOPS[s.motionStop]
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (s.animated) {
            val built by vm.proxyProgress.collectAsState().value.collectAsState()
            val fallback = if (failed != null) vm.fallbackStop(s)?.let { AnimatedSticker.FPS_STOPS[it] } else null
            Text(if (done != null) "${done.fps} fps, ${done.bytes / 1024} KB" else "$fps fps", style = MaterialTheme.typography.titleMedium)
            Quiet(
                when {
                    v.error != null -> v.error
                    failed != null -> "$failed: it will be saved at ${fallback ?: "a lower"} fps."
                    done != null -> "Ready. WhatsApp allows 500 KB."
                    v.estimates[s.motionStop] != null -> v.estimates.getValue(s.motionStop)
                    v.stage == "Optimizing video…" -> "Getting the video ready… ${(built * 100).roundToInt()}%"
                    else -> v.stage ?: "Making the sticker…"
                },
                // Only a real failure is red; a soft picture or a lower fps is just a note.
                error = v.error != null,
            )
            val q = done?.rung?.q ?: v.estimateQ[s.motionStop]
            if (failed == null && q != null && q < 30) {
                Quiet(if (s.motionStop < AnimatedSticker.FPS_STOPS.lastIndex) "The picture is soft; a lower fps is sharper." else "The picture is soft; a shorter clip is sharper.")
            }
        } else {
            Text("Frame at ${clock(origin + s.frameTime)}", style = MaterialTheme.typography.titleMedium)
            if (s.range.length > 0.05) Slider(
                value = s.frameTime.toFloat(),
                onValueChange = { vm.setFrame(it.toDouble()) },
                valueRange = s.range.start.toFloat()..s.range.end.toFloat(),
            )
        }
    }
    if (s.animated) Fold("Smooth or sharp", if (s.autoMotion) "Auto: the smoothest that still looks good" else "$fps fps, set by you") {
        Slider(
            value = s.motionStop.toFloat(),
            onValueChange = { vm.setMotion(it.roundToInt()) },
            valueRange = 0f..(AnimatedSticker.FPS_STOPS.size - 1).toFloat(),
            steps = AnimatedSticker.FPS_STOPS.size - 2,
        )
        StopTicks(v, s.motionStop)
        Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) { Quiet("Smoother"); Quiet("Sharper") }
        if (done != null) Quiet("Detail ${done.rung.detail}, quality ${done.rung.q}")
    }
}

/** Where an edited sticker goes when it's saved. */
@Composable
internal fun EditNote(edit: EditTarget, animated: Boolean) {
    val moving = edit.animated != animated
    val was = if (edit.animated) "animated" else "still"
    Text(
        when {
            !moving && edit.copy -> "This copy becomes its own sticker in “${edit.packName}”. The original stays as it is."
            !moving -> "Replaces the sticker in “${edit.packName}”." +
                when (edit.fillers) { 0 -> ""; 1 -> " Its copy changes too."; else -> " Its ${edit.fillers} copies change too." }
            edit.mustStay -> "“${edit.packName}” holds only $was stickers and is in WhatsApp, where it needs at least 3. " +
                "Add another sticker to it before changing this one's kind."
            else -> "“${edit.packName}” holds only $was stickers. Pick ${if (animated) "an animated" else "a still"} pack: " +
                "the sticker moves there" + if (edit.fillers > 0) " and its copies are deleted." else "."
        },
        style = MaterialTheme.typography.bodySmall,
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

    val sound = sticker?.soundFile?.let { vm.soundFile(pack.identifier, it) }
    val playing = sticker != null && player.playingId == sticker.id
    val content = @Composable { m: Modifier ->
        Column(
            m.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp),
            Arrangement.spacedBy(10.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
        ) {
            if (sticker != null) Box(
                Modifier.size(224.dp).clip(if (sticker.soundFile != null) Magpie.Talking else Magpie.Silent).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .clickable(enabled = sound != null, onClickLabel = if (playing) "Stop" else "Play") { sound?.let { player.toggle(sticker.id, it) } },
            ) { StickerPicture(vm.imageFile(pack.identifier, sticker.imageFile), pack.imageDataVersion, moving = pack.animated, Modifier.fillMaxSize().padding(16.dp)) }
            if (sound != null) SideButton(if (playing) "Stop" else "Play sound", { player.toggle(sticker.id, sound) }, icon = if (playing) Icons.Filled.Stop else Icons.Filled.PlayArrow)
            Text(if (s.edited) "Updated in ${pack.name}" else "Saved in ${pack.name}", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
            Quiet(
                packLine(Core.PackEntry(pack, status)) + when {
                    s.edited || s.result.variantsRemoved == 0 -> ""
                    else -> ". It took a copy's place."
                },
                align = TextAlign.Center,
            )
            s.note?.let { Remark(it) }
            DebugPanelIfOn(vm)
        }
    }
    val bar = @Composable { m: Modifier ->
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = Magpie.Pane, modifier = m) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(Magpie.Edge), Arrangement.spacedBy(10.dp)) {
                when {
                    status.needsMore > 0 || status.issues.isNotEmpty() -> PackNote(status)
                    s.edited && pack.addedToWhatsApp -> Quiet("WhatsApp shows the old sticker until you update the pack.")
                    else -> Quiet(FAVOURITE_HINT)
                }
                // Here sending is the next step, the first time or not.
                if (status.ready) MainButton(if (pack.addedToWhatsApp) "Update in WhatsApp" else "Add to WhatsApp", { add(pack.identifier, pack.name) }, Modifier.fillMaxWidth())
                s.alsoChanged?.let { (id, name) -> SideButton("Update “$name” in WhatsApp", { add(id, name) }, Modifier.fillMaxWidth()) }
                TileRow {
                    ActionTile(Icons.Outlined.Share, "Share as audio", { s.soundFile?.let { WhatsApp.shareAudio(ctx, it, s.title) } }, Modifier.weight(1f), enabled = s.soundFile?.exists() == true)
                    ActionTile(Icons.Outlined.Check, "Done", vm::closeEditor, Modifier.weight(1f))
                }
            }
        }
    }
    // On its side the phone has no height for both: the sticker left, what's next right.
    if (LocalConfiguration.current.screenHeightDp < 480) Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.Bottom) {
        content(Modifier.weight(1f).fillMaxHeight())
        bar(Modifier.weight(1f))
    } else Column(Modifier.fillMaxSize()) {
        content(Modifier.weight(1f).fillMaxWidth())
        bar(Modifier)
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

/** The fps under each slider stop; a tick on the ones already made (moving there is instant), a cross on those that can't fit. */
@Composable
private fun StopTicks(v: Editor.Variants, selected: Int) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        AnimatedSticker.FPS_STOPS.forEachIndexed { i, fps ->
            val ready = i in v.results
            val ink = if (i == selected || ready) c.onSurface else c.onSurfaceVariant
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("$fps", style = MaterialTheme.typography.labelSmall, color = ink)
                Box(Modifier.size(14.dp)) {
                    if (ready) Icon(Icons.Outlined.Check, "Ready", Modifier.size(14.dp), tint = ink)
                    else if (i in v.failed) Icon(Icons.Outlined.Close, "Doesn't fit", Modifier.size(14.dp), tint = ink)
                }
            }
        }
    }
}
