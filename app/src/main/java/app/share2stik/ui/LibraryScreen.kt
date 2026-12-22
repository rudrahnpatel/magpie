package app.share2stik.ui

import android.graphics.BitmapFactory
import android.media.MediaPlayer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.share2stik.core.Core
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LibraryScreen(vm: MainViewModel, onSettings: () -> Unit, onPhoto: (android.net.Uri) -> Unit = {}) {
    val packs by vm.packs.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(message) {
        message?.let { snack.showSnackbar(it); vm.consumeMessage() }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.openLocal(uri)
    }
    val pick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if (uri != null) onPhoto(uri) }
    val pickPhoto = { photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
    val addToWhatsApp = rememberAddToWhatsApp(vm)
    val player = rememberSoundPlayer()
    var menu by remember { mutableStateOf(false) }
    var about by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("share2stik") },
                actions = {
                    IconButton(onClick = pick) { Icon(Icons.Outlined.VideoLibrary, "Pick a video") }
                    IconButton(onClick = pickPhoto) { Icon(Icons.Outlined.AddPhotoAlternate, "Photo + sound") }
                    IconButton(onClick = onSettings) { Icon(Icons.Outlined.Settings, "Settings") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "More") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("New animated pack") }, onClick = { menu = false; vm.createPack(null, true) })
                            DropdownMenuItem(text = { Text("New still pack") }, onClick = { menu = false; vm.createPack(null, false) })
                            DropdownMenuItem(text = { Text("About") }, onClick = { menu = false; about = true })
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        if (packs.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(pad).padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "Share a reel or YouTube video to share2stik, or pick a video from your phone. Or put a sound on a photo.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.size(16.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                    Button(onClick = pick) { Text("Pick a video") }
                    androidx.compose.material3.FilledTonalButton(onClick = pickPhoto) { Text("Photo + sound") }
                    ImportPackButton()
                }
            }
        } else {
            LazyColumn(
                Modifier.fillMaxSize().padding(pad),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { ImportPackButton() }
                items(packs, key = { it.pack.identifier }) { entry ->
                    PackCard(
                        entry, vm, player,
                        onAdd = { addToWhatsApp(entry.pack.identifier, entry.pack.name) },
                        modifier = Modifier.animateItem(),
                    )
                }
                item { Spacer(Modifier.size(24.dp)) }
            }
        }
    }

    if (about) {
        AlertDialog(
            onDismissRequest = { about = false },
            title = { Text("share2stik") },
            text = {
                Text(
                    "Makes WhatsApp sound stickers from shared videos.\n\n" +
                        "Sticker sounds need WhatsApp 2.26.48.10 or newer.\n" +
                        "yt-dlp: ${vm.ytDlpVersion.value ?: "not read yet"}"
                )
            },
            confirmButton = { TextButton(onClick = { about = false }) { Text("OK") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
private fun PackCard(entry: Core.PackEntry, vm: MainViewModel, player: SoundPlayer, onAdd: () -> Unit, modifier: Modifier) {
    val p = entry.pack
    val st = entry.status
    var confirmDeletePack by remember { mutableStateOf(false) }
    var deleteSticker by remember { mutableStateOf<Core.Sticker?>(null) }
    var rename by remember { mutableStateOf(false) }

    Card(
        modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        shape = MaterialTheme.shapes.large,
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(p.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        buildString {
                            append(if (p.animated) "Animated · " else "Still · ")
                            append("${st.count} sticker${if (st.count == 1) "" else "s"}")
                            if (st.variants > 0) append(" · ${st.variants} filler")
                            if (p.addedToWhatsApp) append(" · in WhatsApp")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SharePackButton(entry)
                IconButton(onClick = { rename = true }) { Icon(Icons.Outlined.DriveFileRenameOutline, "Edit pack") }
                IconButton(onClick = { confirmDeletePack = true }) { Icon(Icons.Outlined.Delete, "Delete pack") }
            }
            if (p.stickers.isNotEmpty()) {
                Spacer(Modifier.size(12.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    p.stickers.forEach { s ->
                        StickerThumb(
                            file = vm.imageFile(p.identifier, s.imageFile),
                            version = p.imageDataVersion,
                            variant = s.variantOf != null,
                            playing = player.playingId == s.id,
                            modifier = Modifier.combinedClickable(
                                onClick = { s.soundFile?.let { f -> vm.soundFile(p.identifier, f)?.let { player.toggle(s.id, it) } } },
                                onLongClick = { deleteSticker = s },
                                onLongClickLabel = "Delete sticker",
                            ),
                        )
                    }
                }
                Text(
                    "Tap to play · long-press to delete",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            Spacer(Modifier.size(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onAdd, enabled = st.ready) {
                    Text(if (p.addedToWhatsApp) "Update in WhatsApp" else "Add to WhatsApp")
                }
                Spacer(Modifier.width(12.dp))
                val note = when {
                    st.needsMore > 0 -> "Add ${st.needsMore} more sound${if (st.needsMore == 1) "" else "s"} to send this pack to WhatsApp"
                    st.issues.isNotEmpty() -> st.issues.first()
                    else -> null
                }
                if (note != null) {
                    Text(
                        note,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (st.issues.isNotEmpty() && st.needsMore == 0) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    if (confirmDeletePack) {
        AlertDialog(
            onDismissRequest = { confirmDeletePack = false },
            title = { Text("Delete “${p.name}”?") },
            text = { Text("Its ${st.count} stickers are deleted here. If the pack is in WhatsApp, remove it there too.") },
            confirmButton = { TextButton(onClick = { confirmDeletePack = false; vm.deletePack(p.identifier) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDeletePack = false }) { Text("Cancel") } },
        )
    }
    deleteSticker?.let { s ->
        AlertDialog(
            onDismissRequest = { deleteSticker = null },
            title = { Text("Delete this sticker?") },
            text = { Text(s.title ?: "Sound sticker") },
            confirmButton = { TextButton(onClick = { deleteSticker = null; vm.deleteSticker(p.identifier, s.id) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleteSticker = null }) { Text("Cancel") } },
        )
    }
    if (rename) {
        var text by remember { mutableStateOf(p.name) }
        var pub by remember { mutableStateOf(if (p.publisherCustom) p.publisher else "") }
        AlertDialog(
            onDismissRequest = { rename = false },
            title = { Text("Edit pack") },
            text = {
                Column {
                    OutlinedTextField(text, { text = it }, singleLine = true, label = { Text("Name") })
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        pub, { pub = it }, singleLine = true, label = { Text("Publisher") },
                        placeholder = { Text(if (p.publisherCustom) "Settings name or pack name" else p.publisher, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        supportingText = { Text("Shown under the name in WhatsApp. Empty: the Settings name, or the pack name. Letters, digits, space and _ - . , '") },
                    )
                }
            },
            confirmButton = { TextButton(onClick = { rename = false; vm.editPack(p.identifier, text, pub) }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { rename = false }) { Text("Cancel") } },
        )
    }
}

@Composable
fun StickerThumb(file: File, version: Long, variant: Boolean, playing: Boolean, modifier: Modifier = Modifier, size: Int = 76) {
    val bmp by produceState<ImageBitmap?>(null, file, version) {
        value = withContext(Dispatchers.IO) { runCatching { BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap() }.getOrNull() }
    }
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier
            .size(size.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .then(if (playing) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape) else Modifier),
    ) {
        bmp?.let { Image(it, null, Modifier.fillMaxSize().padding(4.dp)) }
        if (playing) {
            Icon(
                Icons.AutoMirrored.Outlined.VolumeUp, "Playing",
                Modifier.align(Alignment.Center).size(28.dp).background(MaterialTheme.colorScheme.background.copy(alpha = 0.6f), RoundedCornerShape(50)).padding(4.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        if (variant) {
            Text(
                "filler",
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp)
                    .background(MaterialTheme.colorScheme.background.copy(alpha = 0.7f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 4.dp),
            )
        }
    }
}

class SoundPlayer {
    private var mp: MediaPlayer? = null
    var playingId by mutableStateOf<String?>(null)
        private set

    fun toggle(id: String, file: File) {
        val was = playingId
        stop()
        if (was == id) return
        mp = runCatching {
            MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener { stop() }
                prepare()
                start()
            }
        }.getOrNull()
        if (mp != null) playingId = id
    }

    fun stop() {
        mp?.runCatching { stop(); release() }
        mp = null
        playingId = null
    }
}

@Composable
fun rememberSoundPlayer(): SoundPlayer {
    val p = remember { SoundPlayer() }
    DisposableEffect(Unit) { onDispose { p.stop() } }
    return p
}
