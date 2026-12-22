package app.share2stik.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Wallpaper
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.share2stik.core.Core

private const val GAP = 8
/** Two 48 dp buttons side by side; three tiles fit a pack card on a 360 dp phone. */
private const val MIN_TILE = 96

/** Tiles per row and their side for a grid [width] dp wide: as many as fit at [MIN_TILE], stretched to fill it. */
internal fun stickerTiles(width: Int): Pair<Int, Int> {
    val n = ((width + GAP) / (MIN_TILE + GAP)).coerceAtLeast(1)
    return n to (width - GAP * (n - 1)) / n
}

/**
 * A pack's stickers: tap plays, the pencil edits, a cut-out's second button puts its background
 * back, long-press opens the sheet with everything else. The pencil opens the editor at once when
 * the sticker's source is stored; otherwise the sheet, which says what is still possible.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun StickerGrid(entry: Core.PackEntry, vm: MainViewModel, player: SoundPlayer, onEditPhoto: (EditTarget) -> Unit) {
    val p = entry.pack
    var sheet by rememberSaveable { mutableStateOf<String?>(null) }
    var flip by rememberSaveable { mutableStateOf<String?>(null) }
    var pickFor by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        val s = p.stickers.firstOrNull { it.id == pickFor }
        pickFor = null
        if (uri != null && s != null) vm.openAgain(vm.target(entry, s, again = true), uri)
    }
    val open = { t: EditTarget -> if (t.settings?.photo != null) onEditPhoto(t) else vm.openEdit(t) }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val (cols, side) = stickerTiles(maxWidth.value.toInt())
        Column(verticalArrangement = Arrangement.spacedBy(GAP.dp)) {
            p.stickers.chunked(cols).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(GAP.dp)) {
                    row.forEach { s ->
                        // A filler is a copy: its buttons act on the sticker it copies.
                        val real = p.stickers.firstOrNull { it.id == s.variantOf } ?: s
                        Box(Modifier.size(side.dp)) {
                            StickerThumb(
                                file = vm.imageFile(p.identifier, s.imageFile),
                                version = p.imageDataVersion,
                                variant = s.variantOf != null,
                                playing = player.playingId == s.id,
                                size = side,
                                modifier = Modifier.combinedClickable(
                                    onClick = { s.soundFile?.let { f -> vm.soundFile(p.identifier, f)?.let { player.toggle(s.id, it) } } },
                                    onLongClick = { sheet = s.id },
                                    onLongClickLabel = "Emoji, pack, delete",
                                ),
                            )
                            if (real.cutout && real.editWay() == EditWay.PROJECT) {
                                TileButton(Icons.Outlined.Wallpaper, "Restore background", Alignment.BottomStart, Modifier.align(Alignment.BottomStart)) {
                                    player.stop()
                                    flip = real.id
                                }
                            }
                            TileButton(Icons.Outlined.Edit, "Edit sticker", Alignment.BottomEnd, Modifier.align(Alignment.BottomEnd)) {
                                player.stop()
                                if (real.editWay() == EditWay.PROJECT) open(vm.target(entry, real)) else sheet = real.id
                            }
                        }
                    }
                }
            }
        }
    }
    Text(
        "Tap to play · hold for emoji, pack and delete",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 6.dp),
    )

    p.stickers.firstOrNull { it.id == sheet }?.let { s ->
        StickerSheet(
            entry, s, vm,
            onEdit = { sheet = null; open(vm.target(entry, s)) },
            onFlip = { sheet = null; flip = s.id },
            onAgain = { sheet = null; vm.downloadAgain(vm.target(entry, s, again = true)) },
            onPick = {
                sheet = null
                pickFor = s.id
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            },
            onClose = { sheet = null },
        )
    }
    p.stickers.firstOrNull { it.id == flip }?.let { s ->
        FlipDialog(entry, s, onClose = { flip = null }) { keepBoth -> flip = null; vm.flipBackground(vm.target(entry, s), !s.cutout, keepBoth) }
    }
}

/** A 48 dp touch target in a tile's corner around a smaller round badge. */
@Composable
private fun TileButton(icon: ImageVector, label: String, corner: Alignment, modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.size(48.dp).clickable(onClickLabel = label, role = Role.Button, onClick = onClick), contentAlignment = corner) {
        Icon(
            icon, label,
            Modifier.padding(5.dp).size(28.dp).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.82f), CircleShape).padding(6.dp),
            tint = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** One-tap background change: replace the sticker, or keep both next to each other. */
@Composable
private fun FlipDialog(entry: Core.PackEntry, s: Core.Sticker, onClose: () -> Unit, onGo: (keepBoth: Boolean) -> Unit) {
    val full = entry.status.free < 1
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (s.cutout) "Restore the background?" else "Remove the background?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Makes the sticker again with the same crop, clip and sound." +
                        if (full) " “${entry.pack.name}” is full, so it can only replace this one." else "",
                )
                Button(onClick = { onGo(false) }, modifier = Modifier.fillMaxWidth()) { Text("Replace this sticker") }
                FilledTonalButton(onClick = { onGo(true) }, enabled = !full, modifier = Modifier.fillMaxWidth()) { Text("Keep both") }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}

/** Everything about one sticker that isn't the editor itself. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StickerSheet(
    entry: Core.PackEntry, s: Core.Sticker, vm: MainViewModel,
    onEdit: () -> Unit, onFlip: () -> Unit, onAgain: () -> Unit, onPick: () -> Unit, onClose: () -> Unit,
) {
    val p = entry.pack
    var confirmDelete by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().imePadding()
                .padding(horizontal = 20.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StickerThumb(vm.imageFile(p.identifier, s.imageFile), p.imageDataVersion, s.variantOf != null, false, size = 72)
                Spacer(Modifier.width(12.dp))
                Text(s.title ?: "Sticker", style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (p.stickers.any { it.id == s.variantOf }) {
                Note("A filler: a copy that makes up the 3 stickers WhatsApp needs. It changes with its original and gives way to new stickers.")
            } else {
                EditSection(s, onEdit, onFlip, onAgain, onPick)
                EmojiRow(s) { vm.setEmojis(p.identifier, s.id, it); onClose() }
                MoveRow(entry, s, vm, onClose)
            }
            OutlinedButton(onClick = { confirmDelete = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Delete sticker", color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this sticker?") },
            text = { Text(s.title ?: "Sound sticker") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onClose(); vm.deleteSticker(p.identifier, s.id) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** What can still be done to the picture and the clip, by what is known about the sticker. */
@Composable
private fun EditSection(s: Core.Sticker, onEdit: () -> Unit, onFlip: () -> Unit, onAgain: () -> Unit, onPick: () -> Unit) {
    val wide = Modifier.fillMaxWidth()
    val again = "This sticker is from before its video was kept. "
    val then = "The app finds the old clip by its sound; " +
        (if (OldCrop.known(s)) "the old crop comes back too. " else "the old crop wasn't saved, so you set it again. ") +
        "Saving replaces this sticker."
    when (s.editWay()) {
        EditWay.PROJECT -> {
            Button(onEdit, wide) { Text("Edit") }
            if (s.project?.settings?.optString("kind") != "photo") {
                FilledTonalButton(onFlip, wide) { Text(if (s.cutout) "Restore background" else "Remove background") }
            }
        }
        EditWay.LINK -> {
            Note(again + "It can be downloaded again" + (if (s.cutout) " to bring the background back. " else ". ") + then)
            Button(onAgain, wide) { Text("Download again and edit") }
            FilledTonalButton(onPick, wide) { Text("Pick the video from the phone") }
        }
        EditWay.PICK -> {
            Note(again + "It has no link, so it can only be edited if you still have the video on the phone. " + then)
            Button(onPick, wide) { Text("Pick the original video") }
        }
        EditWay.NONE -> Note("This sticker can't be re-edited: its photo wasn't kept. You can still change its emoji or move it.")
    }
}

private object OldCrop {
    fun known(s: Core.Sticker) = app.share2stik.media.OldMake.of(s.encode).crop != null
}

@Composable
private fun EmojiRow(s: Core.Sticker, onSave: (List<String>) -> Unit) {
    var text by remember(s.id) { mutableStateOf(s.emojis.joinToString("")) }
    val parsed = remember(text) { parseEmojis(text) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            text, { text = it.take(60) }, Modifier.weight(1f), singleLine = true, label = { Text("Emoji") },
            supportingText = { Text(if (parsed.isEmpty()) "Type 1 to 3 emoji" else "WhatsApp finds it by ${parsed.joinToString(" ")}") },
        )
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = { onSave(parsed) }, enabled = parsed.isNotEmpty() && parsed != s.emojis) { Text("Save") }
    }
}

/** The other packs of the same kind; the sticker can't leave a WhatsApp pack that would fall below 3. */
@Composable
private fun MoveRow(entry: Core.PackEntry, s: Core.Sticker, vm: MainViewModel, onDone: () -> Unit) {
    val p = entry.pack
    val others = vm.packs.value.filter { it.pack.animated == p.animated && it.pack.identifier != p.identifier }
    Column {
        Text("Move to another ${if (p.animated) "animated" else "still"} pack", style = MaterialTheme.typography.titleSmall)
        if (vm.target(entry, s).mustStay) {
            Note("“${p.name}” is in WhatsApp and needs at least 3 stickers, so this one has to stay.")
        } else {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                others.forEach { e ->
                    FilterChip(
                        selected = false, enabled = e.status.free > 0,
                        onClick = { vm.moveSticker(p.identifier, s.id, e.pack.identifier, p.animated); onDone() },
                        label = { Text("${e.pack.name} (${e.status.count})", maxLines = 1) },
                    )
                }
                FilterChip(
                    selected = false,
                    onClick = { vm.moveSticker(p.identifier, s.id, null, p.animated); onDone() },
                    leadingIcon = { Icon(Icons.Outlined.Add, null, Modifier.size(18.dp)) },
                    label = { Text("New pack") },
                )
            }
        }
    }
}
