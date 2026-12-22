package app.share2stik.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.CropSquare
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import app.share2stik.Prefs
import app.share2stik.core.Core
import app.share2stik.media.BackgroundRemover
import app.share2stik.media.Crop
import app.share2stik.media.VoiceRecorder
import kotlinx.coroutines.delay
import java.util.Locale

/** v1.2 "Photo + sound": crop a photo, give it a sound, save it as a still sticker. */
@Composable
fun PhotoSoundScreen(pvm: PhotoSoundViewModel, vm: MainViewModel, s: PhotoState) {
    val message by pvm.message.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(message) { message?.let { snack.showSnackbar(it); pvm.consumeMessage() } }

    Scaffold(
        topBar = { ScreenBar(if (s.edit != null) "Edit sticker" else "Photo + sound", { pvm.close() }, close = true, enabled = !s.saving) },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        PhotoSoundBody(pvm, vm, s, Modifier.fillMaxSize().padding(top = pad.calculateTopPadding()))
    }
}

@Composable
private fun PhotoSoundBody(pvm: PhotoSoundViewModel, vm: MainViewModel, s: PhotoState, modifier: Modifier) {
    val packs by vm.packs.collectAsStateWithLifecycle()
    val stillPacks = packs.filter { !it.pack.animated }
    var packChoice by rememberSaveable { mutableStateOf<String?>(null) } // null = new pack
    var chosenOnce by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(stillPacks) {
        if (!chosenOnce || stillPacks.none { it.pack.identifier == packChoice }) {
            packChoice = stillPacks.lastOrNull { it.status.free > 0 }?.pack?.identifier
            chosenOnce = true
        }
    }
    var newName by rememberSaveable { mutableStateOf("") }
    var choosingPack by rememberSaveable { mutableStateOf(false) }
    val haveInPack = stillPacks.firstOrNull { it.pack.identifier == packChoice }?.status?.count ?: 0
    var quickAdd by rememberSaveable { mutableStateOf(true) }
    var emojis by rememberSaveable(s.jobDir.path) { mutableStateOf(emptyList<String>()) }
    val quickAddApplies = s.edit == null && haveInPack < 2
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if (uri != null) pvm.open(uri) }

    val post = s.post
    val editing = post?.carousel == true && post.editing != null
    val grid = s.inBatchGrid
    val edit = s.edit
    val batchN = if (grid) post!!.selected.size else 1
    val ready = if (grid) {
        batchN > 0 && post!!.slides.none { it.file == null && it.index in post.selected } && (!post.withSound || s.sound is PhotoSound.Ready)
    } else (s.sound is PhotoSound.Ready || s.silent) && s.photo != null && !s.cutting
    // In a carousel every slide has its own texts.
    var textTab by rememberSaveable(s.jobDir.path) { mutableStateOf(false) }
    var textChosen by rememberSaveable(s.jobDir.path, post?.editing) { mutableStateOf<Int?>(null) }
    val texting = textTab && !grid && s.photo != null
    val chosenName = stillPacks.firstOrNull { it.pack.identifier == packChoice }?.pack?.name

    MakeLayout(
        modifier = modifier,
        ratio = if (texting) 1f else s.size?.let { it.width.toFloat() / it.height } ?: 1f, keep = texting,
        shapes = if (grid || texting) null else Shapes(s.crop.aspect, s.photo != null) { pvm.setCrop(Crop(it)) },
        stage = if (grid) null else {
            { if (texting) TextStage(s.preview, s.caption, textChosen, !s.saving, { textChosen = it }, pvm::setCaption) else PhotoStage(s, pvm) }
        },
        bar = {
            if (editing) {
                MainButton("Done with this slide", { pvm.doneEditing() }, Modifier.fillMaxWidth())
            } else {
                SaveBar(
                    pack = if (edit != null) null else chosenName ?: newName.ifBlank { "New pack" },
                    onPack = { choosingPack = true },
                    note = when {
                        ready || s.saving || s.photoError != null -> null
                        grid -> if (batchN == 0) "Tick at least one slide." else if (post!!.withSound) "Pick the sound first." else "Waiting for the pictures…"
                        s.photo == null -> "Waiting for the photo…"
                        s.cutting -> "Cutting out the subject…"
                        s.sound is PhotoSound.Recording -> "Stop the recording first."
                        else -> "Waiting for the sound. Cancel it to go without."
                    },
                    problem = false,
                    button = if (s.dropsSound) "Save without sound" else if (edit != null) "Save changes" else if (grid) "Make $batchN sticker${if (batchN == 1) "" else "s"}" else if (s.silent) "Make silent" else "Make sticker",
                    enabled = ready && !s.saving,
                    busy = if (s.saving) s.savingStage ?: "Making sticker…" else null,
                    onSave = {
                        if (grid) pvm.saveBatch(packChoice, chosenName, newName, quickAdd && quickAddApplies && batchN < 3, haveInPack, emojis, vm::showSaved, vm::say)
                        else pvm.save(packChoice, newName, quickAdd && quickAddApplies, haveInPack, emojis, vm::showSaved)
                    },
                )
            }
        },
    ) {
        if (editing) {
            StageSwitch(texting, s.photo != null) { textTab = it }
            if (texting) TextPanel(s.caption, textChosen, true, { textChosen = it }, pvm::setCaption)
            else Column(verticalArrangement = Arrangement.spacedBy(Magpie.Gap)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PreviewTile(s)
                    Spacer(Modifier.width(12.dp))
                    Quiet("Drag the box to move it, pinch to resize it.", Modifier.weight(1f))
                }
                PhotoLook(s, pvm)
            }
        } else {
            if (grid) {
                BatchGrid(s, post!!, pvm)
                BatchSound(s, post, pvm, vm)
                TileRow {
                    val cut = post.selected.isNotEmpty() && post.selected.all { post.looks[it]?.removeBg == true }
                    ToggleTile(Icons.Outlined.ContentCut, "Remove background", "On all selected", cut, !s.saving && post.selected.isNotEmpty(), pvm::setRemoveBgAll, Modifier.weight(1f))
                    if (!cut) OutlineTile(s, pvm, Modifier.weight(1f))
                }
            } else {
                StageSwitch(texting, s.photo != null && !s.saving) { textTab = it }
                if (texting) {
                    TextPanel(s.caption, textChosen, !s.saving, { textChosen = it }, pvm::setCaption)
                    return@MakeLayout
                }
                post?.let { PostNote(s, it) }
                SoundPanel(s, pvm, vm)
                // The sticker as it will look, then its border and a way to swap the photo.
                Column(verticalArrangement = Arrangement.spacedBy(Magpie.Gap)) {
                    StickerPreview(s)
                    PhotoLook(s, pvm)
                    SideButton(
                        "Change photo", { photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        Modifier.fillMaxWidth(), enabled = !s.saving, icon = Icons.Outlined.PhotoLibrary,
                    )
                }
            }
            if (edit != null) EditNote(edit, animated = false) else EmojiPick(emojis, !s.saving) { emojis = it }
            // A batch of 3 or more needs no Quick add: the pack gets enough stickers on its own.
            val copies = 3 - haveInPack - batchN.coerceAtLeast(1)
            if (quickAddApplies && copies > 0) CopiesSwitch(copies, quickAdd, !s.saving) { quickAdd = it }
            val debug by Prefs.debug.collectAsStateWithLifecycle()
            val log by pvm.log.collectAsStateWithLifecycle()
            log?.let { if (debug) LiveLogPanel(it, Modifier.fillMaxWidth(), height = 220.dp) }
        }
    }

    if (choosingPack && edit == null) {
        PackSheet(
            stillPacks, animated = false, need = 1, choice = packChoice, onChoose = { packChoice = it },
            newName = newName, onNewName = { newName = it }, onClose = { choosingPack = false },
        )
    }
}

/** The photo with the crop box on top (drag to move, pinch to resize). The frame already has its shape. */
@Composable
private fun PhotoStage(s: PhotoState, pvm: PhotoSoundViewModel) {
    val photo = s.photo
    val size = s.size
    when {
        photo != null && size != null -> {
            Image(remember(photo) { photo.asImageBitmap() }, "Photo", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
            CropOverlay(s.crop, size, onChange = pvm::setCrop, modifier = Modifier.fillMaxSize())
        }
        s.photoError != null -> Quiet(s.photoError, Modifier.padding(20.dp), error = true, align = TextAlign.Center)
        else -> CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
    }
}

@Composable
private fun StickerPreview(s: PhotoState) {
    val silent = s.silent
    Row(verticalAlignment = Alignment.CenterVertically) {
        PreviewTile(s)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(if (silent) "Still sticker, no sound" else "Still sticker with sound", style = MaterialTheme.typography.titleSmall)
            Quiet(if (silent) "It goes out as a normal sticker. Add a sound if you want one." else "Goes into a still pack. Tap it to hear the sound.")
        }
    }
}

/** The sticker as it will be, small. */
@Composable
private fun PreviewTile(s: PhotoState) {
    Box(
        Modifier.size(72.dp).clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        val p = s.preview
        if (p != null) Captioned(p, s.caption, Modifier.fillMaxSize().padding(4.dp))
        if (s.photo != null && (p == null || s.cutting)) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
    }
}

/** Background and border of one picture. */
@Composable
private fun PhotoLook(s: PhotoState, pvm: PhotoSoundViewModel) {
    TileRow {
        ToggleTile(Icons.Outlined.ContentCut, "Remove background", "Cuts out the subject", s.removeBg, !s.saving, pvm::setRemoveBg, Modifier.weight(1f))
        // A cut-out always has its own outline.
        if (!s.removeBg) OutlineTile(s, pvm, Modifier.weight(1f))
    }
    if (s.removeBg) CutNote(s)
}

@Composable
private fun CutNote(s: PhotoState) {
    val model by BackgroundRemover.state.collectAsStateWithLifecycle()
    when {
        model is BackgroundRemover.ModelState.Downloading -> Quiet("Downloading the cut-out model (Google Play services)…")
        s.cutting -> Quiet("Cutting out the subject…")
        s.cutNote != null -> Quiet(s.cutNote + ". The background is kept.", error = true)
        else -> Quiet("Subject cut out on the phone.")
    }
}

@Composable
private fun OutlineTile(s: PhotoState, pvm: PhotoSoundViewModel, modifier: Modifier) =
    ToggleTile(Icons.Outlined.CropSquare, "Outline", "White border", s.outline, !s.saving, pvm::setOutline, modifier)

private fun secs(t: Double) = String.format(Locale.ROOT, "%.1f s", t)

/** Where the sound comes from (link, file, voice) and, once it's in, the clip selector. */
@Composable
private fun SoundPanel(s: PhotoState, pvm: PhotoSoundViewModel, vm: MainViewModel) {
    val ctx = LocalContext.current
    val recording = s.sound is PhotoSound.Recording
    val busy = s.sound is PhotoSound.Loading || recording || s.saving
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) pvm.soundFromFile(uri) }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) pvm.startRecording()
        else pvm.say("Magpie needs the microphone to record. Allow it in the app's settings, or use a link or a file.")
    }
    val record = {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) pvm.startRecording()
        else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    val got = s.sound as? PhotoSound.Ready
    var changing by rememberSaveable(got?.file?.path) { mutableStateOf(false) }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { GroupName("Sound") }
            if (got != null && !changing) {
                TextButton(onClick = { pvm.cancelSound() }, enabled = !s.saving) { Text("Remove") }
                TextButton(onClick = { changing = true }, enabled = !s.saving) { Text("Change") }
            }
        }
        // Once there's a sound, its clip is what matters; where it came from folds away.
        if (got == null || changing) {
            Segments(
                listOf(SoundSource.LINK to "Link", SoundSource.FILE to "File", SoundSource.VOICE to "Record"),
                chosen = s.source,
                onChoose = { pvm.setSource(it) },
                enabled = { !recording && !s.saving },
            )

            when (s.source) {
                SoundSource.LINK -> LinkInput(enabled = !busy, onGo = pvm::soundFromLink, initial = s.post?.songGuess)
                SoundSource.FILE -> SideButton(
                    "Choose audio or video",
                    { filePicker.launch(arrayOf("audio/*", "video/*")) },
                    Modifier.fillMaxWidth(), enabled = !busy, icon = Icons.Outlined.AudioFile,
                )
                SoundSource.VOICE -> {
                    val rec = s.sound as? PhotoSound.Recording
                    if (rec != null) LevelMeter(rec.level)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Quiet(
                            if (rec != null) "Recording ${secs(rec.elapsedMs / 1000.0)} of ${VoiceRecorder.MAX_MS / 1000} s"
                            else "Stops by itself at ${VoiceRecorder.MAX_MS / 1000} s.",
                            Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        if (rec != null) SideButton("Stop", { pvm.stopRecording() }, icon = Icons.Outlined.Stop)
                        else SideButton("Record", record, enabled = !busy, icon = Icons.Outlined.Mic)
                    }
                }
            }
        }

        when (val snd = s.sound) {
            is PhotoSound.Loading -> {
                Text(snd.stage, style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(
                    progress = { snd.progress ?: 0f },
                    modifier = Modifier.fillMaxWidth(),
                    drawStopIndicator = {},
                    gapSize = 0.dp,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Quiet(snd.detail.orEmpty(), Modifier.weight(1f), maxLines = 2)
                    if (snd.canCancel) TextButton(onClick = { pvm.cancelSound() }) { Text("Cancel") }
                }
            }
            is PhotoSound.Failed -> {
                Quiet(snd.message, error = true)
                if (snd.suggestUpdate) SideButton("Update yt-dlp", { vm.updateYtDlp() })
            }
            is PhotoSound.Ready -> ClipEditor(snd, pvm, s.saving)
            else -> {}
        }
    }
}

@Composable
private fun LinkInput(enabled: Boolean, onGo: (String) -> Unit, initial: String? = null) {
    val ctx = LocalContext.current
    var text by rememberSaveable(initial) { mutableStateOf(initial.orEmpty()) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text("Link or song name", maxLines = 1, overflow = TextOverflow.Ellipsis) },
        singleLine = true,
        enabled = enabled,
        trailingIcon = {
            // Reads the clipboard only when tapped (Android shows a "pasted" notice).
            IconButton(onClick = {
                val t = clipboardText(ctx).trim()
                if (t.isNotEmpty()) { text = t; onGo(text) }
            }, enabled = enabled) { Icon(Icons.Outlined.ContentPaste, "Paste and get the sound") }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    SideButton("Get the sound", { onGo(text) }, Modifier.fillMaxWidth(), enabled = enabled && text.isNotBlank())
}

@Composable
private fun LevelMeter(level: Float) {
    Box(
        Modifier.fillMaxWidth().height(10.dp).clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
    ) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(level.coerceIn(0.02f, 1f)).background(MaterialTheme.colorScheme.primary))
    }
}

/** Play the clip and trim it with the same selector (and Rust clip rules) as the video editor. */
@Composable
private fun ClipEditor(snd: PhotoSound.Ready, pvm: PhotoSoundViewModel, saving: Boolean) {
    val ctx = LocalContext.current
    val player = remember(snd.file) {
        ExoPlayer.Builder(ctx).build().apply {
            setMediaItem(MediaItem.fromUri(snd.file.toURI().toString()))
            prepare()
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    var playing by remember(snd.file) { mutableStateOf(false) }
    var playhead by remember { mutableStateOf<Double?>(null) }
    LaunchedEffect(saving) { if (saving) playing = false }
    LaunchedEffect(playing, snd.range) {
        if (!playing) {
            player.pause()
            playhead = null
            return@LaunchedEffect
        }
        player.seekTo((snd.range.start * 1000).toLong())
        player.play()
        while (true) {
            val pos = player.currentPosition / 1000.0
            playhead = pos
            if (pos >= snd.range.end || player.playbackState == Player.STATE_ENDED) {
                player.seekTo((snd.range.start * 1000).toLong())
                player.play()
            }
            delay(40)
        }
    }

    snd.title?.let {
        Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    ClipHead(playing, { playing = !playing }, snd.range, snd.origin)
    ClipSelector(
        peaks = snd.peaks,
        duration = snd.duration,
        range = snd.range,
        playhead = playhead,
        onChange = { a, b, h -> pvm.adjust(a, b, h) },
    )
}

/** Single-picture post: what happened with the sound (the post's song found, or please pick one). */
@Composable
private fun PostNote(s: PhotoState, post: PostUi) {
    val text = when {
        post.loading != null -> post.loading
        post.error != null -> null
        post.songGuess != null && s.sound !is PhotoSound.Failed ->
            "The post's song looks like \"${post.songGuess}\". Looking it up on YouTube: check the title below, or type another name or link."
        else -> "This post is a picture. Add a sound if you want one, or make it without."
    } ?: return
    Remark(text)
}

/** Carousel: every picture as a tile with a checkbox; tap the picture to crop it (default centre 1:1). */
@Composable
private fun BatchGrid(s: PhotoState, post: PostUi, pvm: PhotoSoundViewModel) {
    val ready = post.slides.filter { it.file != null }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                GroupName("${post.selected.size} selected")
                Quiet(post.loading ?: "Tap a picture to crop it, add text or cut it out.")
            }
            val allOn = ready.isNotEmpty() && ready.all { it.index in post.selected }
            TextButton(onClick = { pvm.selectAllSlides(!allOn) }, enabled = ready.isNotEmpty() && !s.saving) { Text(if (allOn) "Select none" else "Select all") }
        }
        if (post.videoSlides > 0) {
            Quiet("${post.videoSlides} video slide${if (post.videoSlides == 1) "" else "s"} skipped: stickers here are still pictures.")
        }
        post.error?.let { Quiet(it, error = true) }
        val cols = 3
        post.slides.chunked(cols).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { sl ->
                    val on = sl.index in post.selected
                    Box(
                        Modifier.weight(1f).aspectRatio(1f).clip(MaterialTheme.shapes.extraSmall)
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                        contentAlignment = Alignment.Center,
                    ) {
                        val t = sl.thumb
                        if (t != null) {
                            Image(
                                remember(t) { t.asImageBitmap() }, "Slide ${sl.index + 1}",
                                Modifier.fillMaxSize().clickable(enabled = !s.saving) { pvm.editSlide(sl.index) },
                                contentScale = ContentScale.Crop,
                            )
                        } else CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Checkbox(
                            checked = on, onCheckedChange = { pvm.toggleSlide(sl.index) }, enabled = sl.file != null && !s.saving,
                            modifier = Modifier.align(Alignment.TopStart).semantics { contentDescription = "Use slide ${sl.index + 1}" },
                        )
                        post.looks[sl.index]?.label()?.let { label ->
                            Text(
                                label,
                                Modifier.align(Alignment.BottomEnd).padding(4.dp).clip(MaterialTheme.shapes.extraSmall)
                                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.6f)).padding(horizontal = 6.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
                repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** Carousel sound: none by default; the switch adds one clip (the post's song, a link, a file or a take) to every sticker. */
@Composable
private fun BatchSound(s: PhotoState, post: PostUi, pvm: PhotoSoundViewModel, vm: MainViewModel) {
    SwitchRow(
        if (post.songGuess != null) "Add the post's song to all" else "Add a sound to all",
        if (post.songGuess != null) "\"${post.songGuess}\", looked up on YouTube. Off: no sound."
        else "One clip from a link, file or recording. Off: no sound.",
        post.withSound, !s.saving, { pvm.setWithSound(it) },
    )
    if (post.withSound) SoundPanel(s, pvm, vm)
}
