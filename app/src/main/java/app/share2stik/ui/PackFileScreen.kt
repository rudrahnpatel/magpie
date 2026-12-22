package app.share2stik.ui

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.share2stik.core.PackFileCore

/** What's in an opened file, before anything is imported: one shared pack, or a whole backup. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PackFileScreen(vm: PackFileViewModel, s: PackFileViewModel.State.Preview) {
    BackHandler { vm.close() }
    val o = s.opened
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = vm::close, enabled = !s.importing) { Icon(Icons.Outlined.Close, "Cancel") } },
                title = { Text(if (o.isBackup) "Restore a backup" else "Import a pack", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        bottomBar = { ImportBar(vm, s) },
    ) { pad ->
        if (o.isBackup) BackupContent(vm, s, Modifier.padding(pad)) else PackContent(o.packs.first(), Modifier.padding(pad))
    }
}

@Composable
private fun ImportBar(vm: PackFileViewModel, s: PackFileViewModel.State.Preview) {
    val o = s.opened
    val plan = PackFileLogic.plan(o, s.selected, s.replace)
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val problem = s.error ?: if (plan.over > 0) {
                "WhatsApp allows ${o.maxPacks} packs per app and you have ${o.packsHere}. " +
                    if (o.isBackup) "Untick ${PackFileLogic.count(plan.over, "pack")}, or delete some first." else "Delete one first, then open the file again."
            } else null
            if (problem != null) Text(problem, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = vm::close, enabled = !s.importing, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Cancel", maxLines = 1) }
                Button(onClick = vm::import, enabled = plan.allowed && !s.importing, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text(
                        when {
                            s.importing -> "Importing…"
                            !o.isBackup -> "Import"
                            plan.changes == 0 -> "Restore"
                            else -> "Restore ${plan.changes}"
                        },
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private fun kindAndCount(p: PackFileCore.Pack) =
    "${if (p.animated) "Animated" else "Still"} · ${PackFileLogic.count(p.stickers.size, "sticker")} · ${PackFileLogic.size(p.bytes)}"

@Composable
private fun Quiet(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun PackContent(p: PackFileCore.Pack, modifier: Modifier) {
    val player = rememberSoundPlayer()
    LazyVerticalGrid(
        GridCells.Adaptive(76.dp),
        modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(p.name, style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("by ${p.publisher}", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Quiet(kindAndCount(p))
                if (p.stickers.any { it.sound != null }) Quiet("Tap a sticker to hear it.", Modifier.padding(top = 8.dp))
            }
        }
        items(p.stickers, key = { it.image.name }) { x -> Thumb(x, player) }
    }
}

@Composable
private fun Thumb(x: PackFileCore.Sticker, player: SoundPlayer) {
    val id = x.image.path
    StickerThumb(
        file = x.image, version = 0, variant = x.filler, playing = player.playingId == id,
        modifier = Modifier.clickable(enabled = x.sound != null, onClickLabel = "Play the sound") { x.sound?.let { player.toggle(id, it) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BackupContent(vm: PackFileViewModel, s: PackFileViewModel.State.Preview, modifier: Modifier) {
    val ctx = LocalContext.current
    val player = rememberSoundPlayer()
    val o = s.opened
    val here = o.packs.count { it.exists }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            val made = o.createdAt?.let { "Made " + DateUtils.formatDateTime(ctx, it, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_MONTH) + " · " }
            Quiet("${made.orEmpty()}${PackFileLogic.count(o.packs.size, "pack")} · ${PackFileLogic.count(o.packs.sumOf { it.stickers.size }, "sticker")} · ${PackFileLogic.size(o.bytes)}", Modifier.padding(horizontal = 4.dp))
        }
        if (o.warnings.isNotEmpty()) item {
            Panel {
                Text("Not everything can be restored", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
                o.warnings.take(8).forEach { Quiet("• $it") }
                if (o.warnings.size > 8) Quiet("… and ${o.warnings.size - 8} more")
            }
        }
        PackFileLogic.restoreEditNote(o)?.let { note ->
            item {
                Panel {
                    Text("Editing after the restore", style = MaterialTheme.typography.titleSmall)
                    Quiet(note)
                }
            }
        }
        if (here > 0) item {
            Panel {
                Text(if (here == 1) "1 pack is in the app already" else "$here packs are in the app already", style = MaterialTheme.typography.titleSmall)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    listOf("Keep mine" to false, "Replace" to true).forEachIndexed { i, (label, value) ->
                        SegmentedButton(
                            selected = s.replace == value, onClick = { vm.setReplace(value) }, enabled = !s.importing,
                            shape = SegmentedButtonDefaults.itemShape(i, 2), modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(label, maxLines = 1) }
                    }
                }
                Quiet(
                    if (s.replace) "The ticked packs go back to how they were in the backup. Stickers added since then are deleted."
                    else "Those packs stay as they are; only missing packs are restored.",
                )
                if (s.replace) PackFileLogic.replaceEditNote(o, s.selected)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }
        items(o.packs, key = { it.index }) { p ->
            val on = p.index in s.selected
            Panel(Modifier.toggleable(on, enabled = !s.importing, role = Role.Checkbox) { vm.toggle(p.index) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(p.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Quiet(kindAndCount(p))
                        if (p.exists && on) Text(
                            if (s.replace) "Will be replaced" else "Already here, stays as it is",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (s.replace) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Checkbox(checked = on, onCheckedChange = null, enabled = !s.importing, modifier = Modifier.padding(12.dp))
                }
                if (p.stickers.isNotEmpty()) {
                    Spacer(Modifier.size(4.dp))
                    // Three thumbnails fit at 360 dp; a full grid for ten packs would be 300 bitmaps.
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        p.stickers.take(3).forEach { Thumb(it, player) }
                        if (p.stickers.size > 3) Quiet("+${p.stickers.size - 3}")
                    }
                }
            }
        }
    }
}

@Composable
private fun Panel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large) {
        Column(modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) { content() }
    }
}
