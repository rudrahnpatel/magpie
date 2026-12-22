package app.share2stik.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddReaction
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.share2stik.core.Core

/** One pack: all its stickers, and what can be done to the pack as a whole. */
@Composable
fun PackScreen(vm: MainViewModel, e: Core.PackEntry, onBack: () -> Unit, onEditPhoto: (EditTarget) -> Unit, files: PackFileViewModel = viewModel()) {
    val packs by vm.packs.collectAsStateWithLifecycle()
    val p = e.pack
    val snack = rememberMessages(vm)
    val send = rememberAddToWhatsApp(vm)
    val player = rememberSoundPlayer()
    val actions = rememberStickerActions(vm, packs, onEditPhoto)
    var editing by rememberSaveable { mutableStateOf(false) }
    var tagging by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        topBar = { ScreenBar(p.name, onBack, subtitle = packLine(e)) },
        bottomBar = {
            val note = packNote(e.status)
            val low = LocalConfiguration.current.screenHeightDp < 480
            if (e.status.ready || note != null) Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = Magpie.Pane) {
                if (low) Row(
                    Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)).padding(horizontal = Magpie.Edge, vertical = 8.dp),
                    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
                ) {
                    if (p.addedToWhatsApp) InWhatsApp()
                    PackNote(e.status, Modifier.weight(1f))
                    if (e.status.ready) SendButton(p.addedToWhatsApp, { send(p.identifier, p.name) })
                } else Column(
                    Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)).padding(Magpie.Edge),
                    Arrangement.spacedBy(10.dp),
                ) {
                    if (p.addedToWhatsApp) InWhatsApp()
                    if (note != null) PackNote(e.status)
                    if (e.status.ready) SendButton(p.addedToWhatsApp, { send(p.identifier, p.name) }, Modifier.fillMaxWidth())
                }
            }
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        LazyVerticalGrid(
            GridCells.Adaptive(TILE), Modifier.fillMaxSize().padding(pad), contentPadding = PaddingValues(Magpie.Edge),
            horizontalArrangement = Arrangement.spacedBy(Magpie.Gap), verticalArrangement = Arrangement.spacedBy(Magpie.Gap),
        ) {
            item(key = "actions", span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.padding(bottom = 8.dp), Arrangement.spacedBy(Magpie.Gap)) {
                    TileRow {
                        ActionTile(Icons.Outlined.Share, "Share as a file", { files.sharePack(p.identifier, p.name) }, Modifier.weight(1f), enabled = e.status.ready)
                        ActionTile(Icons.Outlined.DriveFileRenameOutline, "Name and publisher", { editing = true }, Modifier.weight(1f))
                        ActionTile(Icons.Outlined.Delete, "Delete pack", { deleting = true }, Modifier.weight(1f))
                    }
                    if (p.stickers.isNotEmpty()) SideButton("Tag stickers with emoji", { tagging = true }, Modifier.fillMaxWidth(), icon = Icons.Outlined.AddReaction)
                }
            }
            items(p.stickers, key = { it.id }) { s -> StickerTile(e, s, vm, player, actions, Modifier.animateItem()) }
            item(key = "hint", span = { GridItemSpan(maxLineSpan) }) {
                Quiet(if (p.stickers.isEmpty()) "Empty. Choose this pack when you make a sticker." else "The pencil edits a sticker, changes its emoji, moves it or deletes it.", Modifier.padding(4.dp))
            }
        }
    }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("Delete “${p.name}”?") },
        text = {
            Text(
                "This deletes the pack and its stickers (${e.status.count}) from Magpie." +
                    if (p.addedToWhatsApp) " It stays in WhatsApp until you remove it there." else "",
            )
        },
        confirmButton = { TextButton(onClick = { deleting = false; onBack(); vm.deletePack(p.identifier) }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } },
    )
    if (tagging) TagSheet(p, vm) { tagging = false }
    if (editing) EditPackDialog(p, { editing = false }) { name, publisher -> editing = false; vm.editPack(p.identifier, name, publisher) }
}

@Composable
private fun EditPackDialog(p: Core.Pack, onClose: () -> Unit, onSave: (String, String) -> Unit) {
    var name by rememberSaveable { mutableStateOf(p.name) }
    var publisher by rememberSaveable { mutableStateOf(if (p.publisherCustom) p.publisher else "") }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Name and publisher") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Name") })
                OutlinedTextField(
                    publisher, { publisher = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Publisher") },
                    placeholder = { Text(if (p.publisherCustom) "From Settings, or the pack name" else p.publisher, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingText = { Text("WhatsApp shows it under the name. Empty: the one in Settings, or the pack name. Use letters, digits, space and _ - . , '") },
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(name, publisher) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}
