package app.share2stik.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import app.share2stik.Prefs
import app.share2stik.core.Core
import app.share2stik.media.Aspect
import app.share2stik.media.Crop
import app.share2stik.media.StickerImage
import app.share2stik.media.VoiceRecorder
import kotlinx.coroutines.delay
import java.util.Locale

/** v1.2 "Photo + sound": crop a photo, give it a sound, save it as a still sticker. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhotoSoundScreen(pvm: PhotoSoundViewModel, vm: MainViewModel, s: PhotoState) {
    val message by pvm.message.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(message) { message?.let { snack.showSnackbar(it); pvm.consumeMessage() } }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = { pvm.close() }, enabled = !s.saving) { Icon(Icons.Outlined.Close, "Close") } },
                title = { Text(if (s.edit != null) "Edit sticker" else "Photo + sound", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        PhotoSoundBody(pvm, vm, s, Modifier.fillMaxSize().padding(pad))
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
    val haveInPack = stillPacks.firstOrNull { it.pack.identifier == packChoice }?.status?.count ?: 0
    var quickAdd by rememberSaveable { mutableStateOf(true) }
    val quickAddApplies = s.edit == null && haveInPack < 2
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if (uri != null) pvm.open(uri) }

    Column(
        modifier.verticalScroll(rememberScrollState()).imePadding().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val post = s.post
        val editing = post?.carousel == true && post.editing != null
        val grid = s.inBatchGrid
        when {
            editing -> {
                PhotoCrop(s, pvm)
                AspectChips(s, pvm)
                Button(onClick = { pvm.doneEditing() }, modifier = Modifier.fillMaxWidth()) { Text("Done with this slide") }
            }
            grid -> {
                BatchGrid(s, post!!, pvm)
                OutlineSwitch(s.outline, !s.saving, pvm::setOutline)
                BatchSound(s, post, pvm, vm)
            }
            else -> {
            PhotoCrop(s, pvm)
            AspectChips(s, pvm)
            post?.let { PostNote(s, it) }
            // The sticker as it will look, and a way to swap the photo.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(88.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest),
                    contentAlignment = Alignment.Center,
                ) {
                    val p = s.preview
                    if (p != null) Image(remember(p) { p.asImageBitmap() }, "Sticker preview", Modifier.fillMaxSize().padding(4.dp))
                    else if (s.photo != null) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(if (s.soundOptional && s.sound is PhotoSound.None) "Still sticker, no sound" else "Still sticker with sound", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (s.soundOptional && s.sound is PhotoSound.None) "Add a sound below if you want one."
                        else "Goes into a still pack. The picture stays still, the sound plays when it's tapped.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = { photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        enabled = !s.saving,
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 0.dp),
                    ) { Text("Change photo") }
                }
            }

            OutlineSwitch(s.outline, !s.saving, pvm::setOutline)
            SoundPanel(s, pvm, vm)
            }
        }

        if (!editing) {
        // Pack
        val edit = s.edit
        if (edit != null) EditNote(edit, animated = false)
        else StillPackPicker(stillPacks, packChoice, onChoose = { packChoice = it }, newName = newName, onNewName = { newName = it })
        val batchN = if (grid) post!!.selected.size else 1
        // A batch of 3 or more needs no Quick add: the pack gets enough stickers on its own.
        if (quickAddApplies && batchN < 3) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Quick add", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "WhatsApp needs 3 stickers per pack. Fill the gap with ${2 - haveInPack} marked " +
                                "copies of this one, so you can add it now. New stickers replace them later.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(checked = quickAdd, onCheckedChange = { quickAdd = it })
                }
            }
        }

        val ready = if (grid) {
            batchN > 0 && post!!.slides.none { it.file == null && it.index in post.selected } && (!post.withSound || s.sound is PhotoSound.Ready)
        } else (s.sound is PhotoSound.Ready || s.soundOptional && s.sound is PhotoSound.None) && s.photo != null
        val chosenName = stillPacks.firstOrNull { it.pack.identifier == packChoice }?.pack?.name
        Button(
            onClick = {
                if (grid) pvm.saveBatch(packChoice, chosenName, newName, quickAdd && quickAddApplies && batchN < 3, haveInPack, vm::showSaved, vm::say)
                else pvm.save(packChoice, newName, quickAdd && quickAddApplies, haveInPack, vm::showSaved)
            },
            enabled = ready && !s.saving,
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) {
            if (s.saving) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                Spacer(Modifier.width(10.dp))
                Text(s.savingStage ?: "Making sticker…")
            } else Text(if (edit != null) "Save changes" else if (grid) "Make $batchN sticker${if (batchN == 1) "" else "s"}" else "Make sticker")
        }
        if (!ready && !s.saving && s.photoError == null) {
            Text(
                when {
                    grid -> if (batchN == 0) "Tick at least one slide." else if (post!!.withSound) "Pick the sound first." else "Waiting for the pictures…"
                    s.photo == null -> "Waiting for the photo…"
                    else -> "Pick a sound first."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val debug by Prefs.debug.collectAsStateWithLifecycle()
        val log by pvm.log.collectAsStateWithLifecycle()
        log?.let { if (debug) LiveLogPanel(it, Modifier.fillMaxWidth(), height = 220.dp) }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** The photo with the crop box on top (drag to move, pinch to resize). */
@Composable
private fun PhotoCrop(s: PhotoState, pvm: PhotoSoundViewModel) {
    Box(
        Modifier.fillMaxWidth().height(300.dp).clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceContainerLowest),
        contentAlignment = Alignment.Center,
    ) {
        val photo = s.photo
        val size = s.size
        when {
            photo != null && size != null -> {
                val ratio = size.width.toFloat() / size.height
                // The whole photo, letterboxed, so the crop box maps 1:1 onto it (same as the video editor).
                BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val (fw, fh) = StickerImage.fitInside(maxWidth.value, maxHeight.value, ratio)
                    Box(Modifier.size(fw.dp, fh.dp)) {
                        Image(remember(photo) { photo.asImageBitmap() }, "Photo", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                        CropOverlay(s.crop, size, onChange = pvm::setCrop, modifier = Modifier.fillMaxSize())
                    }
                }
            }
            s.photoError != null -> Text(
                s.photoError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(20.dp),
            )
            else -> CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
        }
    }
}

private fun secs(t: Double) = String.format(Locale.ROOT, "%.1f s", t)

private fun clock(t: Double): String {
    val ms = (t * 1000).toLong()
    return String.format(Locale.ROOT, "%d:%02d.%d", ms / 60000, (ms / 1000) % 60, (ms % 1000) / 100)
}

/** Where the sound comes from (link, file, voice) and, once it's in, the clip selector. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SoundPanel(s: PhotoState, pvm: PhotoSoundViewModel, vm: MainViewModel) {
    val ctx = LocalContext.current
    val recording = s.sound is PhotoSound.Recording
    val busy = s.sound is PhotoSound.Loading || recording || s.saving
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) pvm.soundFromFile(uri) }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) pvm.startRecording()
        else pvm.say("share2stik needs the microphone to record. Allow it in the app's settings, or use a link or a file.")
    }
    val record = {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) pvm.startRecording()
        else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Sound", style = MaterialTheme.typography.titleSmall)
            val sources = listOf(
                Triple(SoundSource.LINK, "Link", Icons.Outlined.Link),
                Triple(SoundSource.FILE, "File", Icons.Outlined.AudioFile),
                Triple(SoundSource.VOICE, "Record", Icons.Outlined.Mic),
            )
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                sources.forEachIndexed { i, (src, label, icon) ->
                    SegmentedButton(
                        selected = s.source == src,
                        onClick = { pvm.setSource(src) },
                        shape = SegmentedButtonDefaults.itemShape(i, sources.size),
                        enabled = !recording && !s.saving,
                        icon = { Icon(icon, null, Modifier.size(18.dp)) },
                    ) { Text(label, maxLines = 1) }
                }
            }

            when (s.source) {
                SoundSource.LINK -> LinkInput(enabled = !busy, onGo = pvm::soundFromLink, initial = s.post?.songGuess)
                SoundSource.FILE -> {
                    FilledTonalButton(
                        onClick = { filePicker.launch(arrayOf("audio/*", "video/*")) },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Choose an audio or video file") }
                }
                SoundSource.VOICE -> {
                    val rec = s.sound as? PhotoSound.Recording
                    if (rec != null) {
                        LevelMeter(rec.level)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Recording ${secs(rec.elapsedMs / 1000.0)} of ${VoiceRecorder.MAX_MS / 1000} s",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Button(onClick = { pvm.stopRecording() }) {
                                Icon(Icons.Outlined.Stop, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Stop")
                            }
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Up to ${VoiceRecorder.MAX_MS / 1000} s. It stops by itself at the limit.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            FilledTonalButton(onClick = record, enabled = !busy) {
                                Icon(Icons.Outlined.Mic, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Record")
                            }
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
                        Text(
                            snd.detail.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (snd.canCancel) TextButton(onClick = { pvm.cancelSound() }) { Text("Cancel") }
                    }
                }
                is PhotoSound.Failed -> {
                    Text(snd.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    if (snd.suggestUpdate) FilledTonalButton(onClick = { vm.updateYtDlp() }) { Text("Update yt-dlp") }
                }
                is PhotoSound.Ready -> ClipEditor(snd, pvm, s.saving)
                else -> {}
            }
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
        label = { Text("Reel or YouTube link, or a song name") },
        singleLine = true,
        enabled = enabled,
        trailingIcon = {
            // Reads the clipboard only when tapped (Android shows a "pasted" notice).
            IconButton(onClick = {
                val clip = ctx.getSystemService(ClipboardManager::class.java)?.primaryClip
                val t = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
                if (t.isNotBlank()) { text = t.trim(); onGo(text) }
            }, enabled = enabled) { Icon(Icons.Outlined.ContentPaste, "Paste and get the sound") }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    FilledTonalButton(onClick = { onGo(text) }, enabled = enabled && text.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
        Text("Get the sound")
    }
}

@Composable
private fun LevelMeter(level: Float) {
    Box(
        Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp))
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
    Row(verticalAlignment = Alignment.CenterVertically) {
        FilledTonalButton(onClick = { playing = !playing }) {
            Icon(if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, null)
            Spacer(Modifier.width(6.dp))
            Text(if (playing) "Stop" else "Play clip")
        }
        Spacer(Modifier.weight(1f))
        Column(horizontalAlignment = Alignment.End) {
            Text(secs(snd.range.length), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            Text(
                "${clock(snd.origin + snd.range.start)} – ${clock(snd.origin + snd.range.end)} · max ${Core.limits.maxClipS.toInt()} s",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    ClipSelector(
        peaks = snd.peaks,
        duration = snd.duration,
        range = snd.range,
        playhead = playhead,
        onChange = { a, b, h -> pvm.adjust(a, b, h) },
    )
}

/** Still packs as chips (a still sticker can't go into an animated pack), plus "New pack". */
@Composable
private fun StillPackPicker(
    packs: List<Core.PackEntry>,
    choice: String?,
    onChoose: (String?) -> Unit,
    newName: String,
    onNewName: (String) -> Unit,
) {
    val chosen = packs.firstOrNull { it.pack.identifier == choice }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Save to still pack", style = MaterialTheme.typography.titleSmall)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            packs.forEach { e ->
                val full = e.status.free < 1
                FilterChip(
                    selected = e.pack.identifier == choice,
                    onClick = { onChoose(e.pack.identifier) },
                    enabled = !full,
                    label = { Text("${e.pack.name} (${e.status.count})", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
            FilterChip(
                selected = chosen == null,
                onClick = { onChoose(null) },
                leadingIcon = { Icon(Icons.Outlined.Add, null, Modifier.size(18.dp)) },
                label = { Text("New pack") },
            )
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

@Composable
private fun AspectChips(s: PhotoState, pvm: PhotoSoundViewModel) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Aspect.entries.forEach { a ->
            FilterChip(selected = s.crop.aspect == a, onClick = { pvm.setCrop(Crop(a)) }, label = { Text(a.label) }, enabled = s.photo != null)
        }
    }
}

/** Single-picture post: what happened with the sound (the post's song found, or please pick one). */
@Composable
private fun PostNote(s: PhotoState, post: PostUi) {
    val text = when {
        post.loading != null -> post.loading
        post.error != null -> null
        post.songGuess != null && s.sound !is PhotoSound.Failed ->
            "The post's song looks like \"${post.songGuess}\". Looking it up on YouTube: check the title below, or type another name or link."
        else -> "This post has no video. Pick a sound: Link / File / Record."
    } ?: return
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.large) {
        Text(text, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

/** Carousel: every picture as a tile with a checkbox; tap the picture to crop it (default centre 1:1). */
@Composable
private fun BatchGrid(s: PhotoState, post: PostUi, pvm: PhotoSoundViewModel) {
    val ready = post.slides.filter { it.file != null }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${post.selected.size} selected", style = MaterialTheme.typography.titleSmall)
                Text(
                    post.loading ?: "Tap a picture to crop it (default: centre square).",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val allOn = ready.isNotEmpty() && ready.all { it.index in post.selected }
            TextButton(onClick = { pvm.selectAllSlides(!allOn) }, enabled = ready.isNotEmpty() && !s.saving) { Text(if (allOn) "Select none" else "Select all") }
        }
        if (post.videoSlides > 0) {
            Text(
                "${post.videoSlides} video slide${if (post.videoSlides == 1) "" else "s"} skipped: stickers here are still pictures.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        post.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        val cols = 3
        post.slides.chunked(cols).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { sl ->
                    val on = sl.index in post.selected
                    Box(
                        Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(12.dp))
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
                            modifier = Modifier.align(Alignment.TopStart),
                        )
                        if (post.crops.containsKey(sl.index)) {
                            Text(
                                post.crops[sl.index]!!.aspect.label,
                                Modifier.align(Alignment.BottomEnd).padding(4.dp).clip(RoundedCornerShape(6.dp))
                                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.6f)).padding(horizontal = 6.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall, color = androidx.compose.ui.graphics.Color.White,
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
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (post.songGuess != null) "Add the post's song to all" else "Add a sound to all", style = MaterialTheme.typography.titleSmall)
                Text(
                    if (post.songGuess != null) "\"${post.songGuess}\": looked up on YouTube. Off = plain still stickers without sound."
                    else "Off = plain still stickers without sound. On: one clip from a link, a file or a recording goes on every sticker.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            Switch(checked = post.withSound, onCheckedChange = { pvm.setWithSound(it) }, enabled = !s.saving)
        }
    }
    if (post.withSound) SoundPanel(s, pvm, vm)
}
