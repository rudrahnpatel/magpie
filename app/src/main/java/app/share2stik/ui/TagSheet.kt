package app.share2stik.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.share2stik.core.Core

/** The pack's stickers that can carry emoji of their own; a copy takes its original's. */
fun taggable(p: Core.Pack): List<Core.Sticker> = p.stickers.filter { p.originalOf(it) == null }

fun untagged(p: Core.Pack): List<String> = taggable(p).filter { pickedEmojis(it.emojis).isEmpty() }.map { it.id }

/**
 * Emoji for many stickers at once. It opens with every sticker that has none chosen; after a save it
 * stays open with the ones still left, so a pack can be tagged in groups.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TagSheet(p: Core.Pack, vm: MainViewModel, onClose: () -> Unit) {
    val all = taggable(p)
    var chosen by rememberSaveable { mutableStateOf(untagged(p)) }
    var picked by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val targets = all.filter { it.id in chosen }
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = Magpie.Edge).padding(bottom = 16.dp), Arrangement.spacedBy(12.dp)) {
            EmojiPick(picked, enabled = true) { picked = it }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Quiet("Tap the stickers that get it.", Modifier.weight(1f))
                val every = targets.size == all.size
                TextButton(onClick = { chosen = if (every) emptyList() else all.map { it.id } }) { Text(if (every) "Choose none" else "Choose all") }
            }
            FlowRow(
                Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Magpie.Gap), verticalArrangement = Arrangement.spacedBy(Magpie.Gap),
            ) {
                all.forEach { s -> TagTile(p, s, vm, s.id in chosen) { chosen = if (s.id in chosen) chosen - s.id else chosen + s.id } }
            }
            if (picked.isNotEmpty() && targets.any { pickedEmojis(it.emojis).isNotEmpty() }) Quiet("Replaces the emoji the chosen stickers have now.")
            MainButton(
                when {
                    targets.isEmpty() -> "Choose stickers"
                    picked.isEmpty() -> "Pick an emoji"
                    else -> "Set ${picked.joinToString("")} on ${targets.size} sticker${if (targets.size == 1) "" else "s"}"
                },
                {
                    val ids = targets.map { it.id }
                    vm.setEmojis(p.identifier, ids, picked)
                    chosen = untagged(p) - ids.toSet()
                    picked = emptyList()
                },
                Modifier.fillMaxWidth(), enabled = targets.isNotEmpty() && picked.isNotEmpty(),
            )
        }
    }
}

@Composable
private fun TagTile(p: Core.Pack, s: Core.Sticker, vm: MainViewModel, on: Boolean, onToggle: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    val name = s.title ?: "Sticker"
    Column(
        Modifier.clip(shape).background(if (on) c.primaryContainer else c.surfaceContainerHigh).border(2.dp, if (on) c.primary else Color.Transparent, shape)
            .toggleable(on, role = Role.Checkbox) { onToggle() }.semantics(mergeDescendants = true) { contentDescription = name }.padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        StickerPicture(vm.imageFile(p.identifier, s.imageFile), p.imageDataVersion, moving = false, Modifier.size(64.dp))
        Text(pickedEmojis(s.emojis).joinToString("").ifEmpty { "–" }, style = MaterialTheme.typography.labelMedium, color = if (on) c.onPrimaryContainer else c.onSurfaceVariant, maxLines = 1)
    }
}
