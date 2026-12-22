package app.share2stik.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Wallpaper
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.share2stik.core.Core

/**
 * What can be done to a sticker, for the whole screen: the pencil edits, a cut-out's second button puts
 * its background back, holding opens the sheet with everything else. The pencil opens the editor at
 * once when the sticker's source is stored; otherwise the sheet, which says what is still possible.
 */
class StickerActions internal constructor(private val sheet: MutableState<String?>, private val flip: MutableState<String?>, private val openEditor: (EditTarget) -> Unit, private val vm: MainViewModel) {
    fun open(entry: Core.PackEntry, s: Core.Sticker) { sheet.value = key(entry, s) }
    fun flip(entry: Core.PackEntry, s: Core.Sticker) { flip.value = key(entry, s) }
    fun edit(entry: Core.PackEntry, s: Core.Sticker) {
        if (s.editWay() == EditWay.PROJECT) openEditor(vm.target(entry, s)) else open(entry, s)
    }
}

private fun key(e: Core.PackEntry, s: Core.Sticker) = "${e.pack.identifier}/${s.id}"

private fun List<Core.PackEntry>.find(key: String?): Pair<Core.PackEntry, Core.Sticker>? {
    if (key == null) return null
    val e = firstOrNull { key.startsWith(it.pack.identifier + "/") } ?: return null
    return e.pack.stickers.firstOrNull { key(e, it) == key }?.let { e to it }
}

/** Put once per screen: it also shows the sheet and the dialogs. */
@Composable
fun rememberStickerActions(vm: MainViewModel, packs: List<Core.PackEntry>, onEditPhoto: (EditTarget) -> Unit): StickerActions {
    val sheet = rememberSaveable { mutableStateOf<String?>(null) }
    val flip = rememberSaveable { mutableStateOf<String?>(null) }
    var pickFor by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        val at = packs.find(pickFor)
        pickFor = null
        if (uri != null && at != null) vm.openAgain(vm.target(at.first, at.second, again = true), uri)
    }
    val open = { t: EditTarget -> if (t.settings?.photo != null) onEditPhoto(t) else vm.openEdit(t) }

    packs.find(sheet.value)?.let { (entry, s) ->
        StickerSheet(
            entry, s, vm,
            onEdit = { sheet.value = null; open(vm.target(entry, s)) },
            onFlip = {
                sheet.value = null
                // A copy only becomes its own sticker: there's nothing to replace or keep, so nothing to ask.
                val from = entry.pack.originalOf(s)
                if (from != null) vm.flipBackground(vm.target(entry, s), !from.cutout, keepBoth = false) else flip.value = key(entry, s)
            },
            onAgain = { sheet.value = null; vm.downloadAgain(vm.target(entry, s, again = true)) },
            onPick = {
                sheet.value = null
                pickFor = key(entry, s)
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            },
            onClose = { sheet.value = null },
        )
    }
    packs.find(flip.value)?.let { (entry, s) ->
        FlipDialog(entry, s, onClose = { flip.value = null }) { keepBoth -> flip.value = null; vm.flipBackground(vm.target(entry, s), !s.cutout, keepBoth) }
    }
    return remember(onEditPhoto) { StickerActions(sheet, flip, open, vm) }
}

/** One-tap background change: replace the sticker, or keep both next to each other. */
@Composable
private fun FlipDialog(entry: Core.PackEntry, s: Core.Sticker, onClose: () -> Unit, onGo: (keepBoth: Boolean) -> Unit) {
    val full = entry.status.free < 1
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = MaterialTheme.colorScheme.surfaceContainer, // a step under its buttons
        title = { Text(if (s.cutout) "Restore the background?" else "Remove the background?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Makes the sticker again with the same crop, clip and sound." +
                        if (full) " “${entry.pack.name}” is full, so it can only replace this one." else "",
                )
                MainButton("Replace this sticker", { onGo(false) }, Modifier.fillMaxWidth())
                SideButton("Keep both", { onGo(true) }, Modifier.fillMaxWidth(), enabled = !full)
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
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().imePadding()
                .padding(horizontal = Magpie.Edge).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StickerThumb(vm.imageFile(p.identifier, s.imageFile), p.imageDataVersion, copy = s.variantOf != null, size = 112.dp, hasSound = s.soundFile != null)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text((p.originalOf(s) ?: s).title ?: "Sticker", style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Quiet(p.name, maxLines = 1)
                }
            }
            val original = p.originalOf(s)
            if (original != null) {
                Text("A copy that fills the pack, because WhatsApp needs at least 3. Change it and it becomes its own sticker; the original stays as it is.", style = MaterialTheme.typography.bodyMedium)
                EditSection(original, onEdit, onFlip, onAgain, onPick, copy = true)
            } else {
                EditSection(s, onEdit, onFlip, onAgain, onPick)
                EmojiRow(s) { vm.setEmojis(p.identifier, s.id, it); onClose() }
                MoveRow(entry, s, vm, onClose)
            }
            TextButton(onClick = { confirmDelete = true }, modifier = Modifier.fillMaxWidth().heightIn(min = Magpie.Touch)) {
                Text("Delete sticker", color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this sticker?") },
            text = { Text(s.title ?: "Sound sticker") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onClose(); vm.deleteSticker(p.identifier, s.id) }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

/** What can still be done to the picture and the clip, by what is known about the sticker. */
@Composable
private fun EditSection(s: Core.Sticker, onEdit: () -> Unit, onFlip: () -> Unit, onAgain: () -> Unit, onPick: () -> Unit, copy: Boolean = false) {
    val wide = Modifier.fillMaxWidth()
    val again = "This sticker is from before its video was kept. "
    val then = "The app finds the old clip by its sound; " +
        (if (OldCrop.known(s)) "the old crop comes back too. " else "the old crop wasn't saved, so you set it again. ") +
        if (copy) "" else "Saving replaces this sticker."
    when (s.editWay()) {
        EditWay.PROJECT -> {
            val video = s.project?.settings?.optString("kind") != "photo"
            TileRow {
                ActionTile(Icons.Outlined.Edit, "Edit", onEdit, Modifier.weight(1f), main = true)
                if (video) ActionTile(
                    if (s.cutout) Icons.Outlined.Wallpaper else Icons.Outlined.ContentCut, if (s.cutout) "Restore background" else "Remove background", onFlip, Modifier.weight(1f),
                )
            }
        }
        EditWay.LINK -> {
            Quiet(again + "It can be downloaded again" + (if (s.cutout) " to bring the background back. " else ". ") + then)
            MainButton("Download again and edit", onAgain, wide)
            SideButton("Pick the video from the phone", onPick, wide)
        }
        EditWay.PICK -> {
            Quiet(again + "It has no link, so it can only be edited if you still have the video on the phone. " + then)
            MainButton("Pick the original video", onPick, wide)
        }
        EditWay.NONE -> Quiet(if (copy) "It can't be edited: the photo wasn't kept." else "This sticker can't be re-edited: its photo wasn't kept. You can still change its emoji or move it.")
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
            Quiet("“${p.name}” is in WhatsApp and needs at least 3 stickers, so this one has to stay.")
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
