package app.share2stik.ui

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.share2stik.core.PackFileCore

/** What's in an opened file, before anything is imported: one shared pack, or a whole backup. */
@Composable
fun PackFileScreen(vm: PackFileViewModel, s: PackFileViewModel.State.Preview) {
    BackHandler { vm.close() }
    val o = s.opened
    Scaffold(
        topBar = { ScreenBar(if (o.isBackup) "Restore a backup" else "Import a pack", onLeave = vm::close, close = true, enabled = !s.importing) },
        bottomBar = { ImportBar(vm, s) },
    ) { pad ->
        if (o.isBackup) BackupContent(vm, s, Modifier.padding(pad)) else PackContent(o.packs.first(), Modifier.padding(pad))
    }
}

@Composable
private fun ImportBar(vm: PackFileViewModel, s: PackFileViewModel.State.Preview) {
    val o = s.opened
    val plan = PackFileLogic.plan(o, s.selected, s.replace)
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = Magpie.Pane) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(Magpie.Edge), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val problem = s.error ?: if (plan.over > 0) {
                "WhatsApp allows ${o.maxPacks} packs per app and you have ${o.packsHere}. " +
                    if (o.isBackup) "Untick ${PackFileLogic.count(plan.over, "pack")}, or delete some first." else "Delete one first, then open the file again."
            } else null
            if (problem != null) Remark(problem)
            Row(horizontalArrangement = Arrangement.spacedBy(Magpie.Gap), verticalAlignment = Alignment.CenterVertically) {
                SideButton("Cancel", onClick = vm::close, enabled = !s.importing, modifier = Modifier.weight(1f).heightIn(min = Magpie.ButtonHeight))
                MainButton(
                    when {
                        s.importing -> "Importing…"
                        !o.isBackup -> "Import"
                        plan.changes == 0 -> "Restore"
                        else -> "Restore ${plan.changes}"
                    },
                    onClick = vm::import,
                    modifier = Modifier.weight(1f),
                    enabled = plan.allowed && !s.importing,
                    busy = s.importing,
                )
            }
        }
    }
}

private fun kindAndCount(p: PackFileCore.Pack) =
    "${if (p.animated) "Animated" else "Still"} · ${PackFileLogic.count(p.stickers.size, "sticker")} · ${PackFileLogic.size(p.bytes)}"

@Composable
private fun PackContent(p: PackFileCore.Pack, modifier: Modifier) {
    val player = rememberSoundPlayer()
    LazyVerticalGrid(
        GridCells.Adaptive(76.dp),
        modifier.fillMaxSize(),
        contentPadding = PaddingValues(Magpie.Edge),
        horizontalArrangement = Arrangement.spacedBy(Magpie.Gap),
        verticalArrangement = Arrangement.spacedBy(Magpie.Gap),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(p.name, style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("by ${p.publisher}", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Quiet(kindAndCount(p))
                if (p.stickers.any { it.sound != null }) Quiet("Tap a sticker to hear it.", Modifier.padding(top = 8.dp))
            }
        }
        items(p.stickers, key = { it.image.name }) { x -> Thumb(x, p.animated, player) }
    }
}

@Composable
private fun Thumb(x: PackFileCore.Sticker, animated: Boolean, player: SoundPlayer) {
    val id = x.image.path
    StickerThumb(
        file = x.image, version = 0, playing = player.playingId == id, animated = animated, copy = x.filler,
        size = 76.dp, hasSound = x.sound != null, onPlay = x.sound?.let { sound -> { player.toggle(id, sound) } },
    )
}

@Composable
private fun BackupContent(vm: PackFileViewModel, s: PackFileViewModel.State.Preview, modifier: Modifier) {
    val ctx = LocalContext.current
    val player = rememberSoundPlayer()
    val o = s.opened
    val here = o.packs.count { it.exists }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(Magpie.Edge), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            val made = o.createdAt?.let { "Made " + DateUtils.formatDateTime(ctx, it, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_MONTH) + " · " }
            Quiet("${made.orEmpty()}${PackFileLogic.count(o.packs.size, "pack")} · ${PackFileLogic.count(o.packs.sumOf { it.stickers.size }, "sticker")} · ${PackFileLogic.size(o.bytes)}", Modifier.padding(horizontal = 4.dp))
        }
        if (o.warnings.isNotEmpty()) item {
            Panel {
                Text("Not everything can be restored", style = MaterialTheme.typography.titleSmall)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    o.warnings.take(8).forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
                    if (o.warnings.size > 8) Quiet("… and ${o.warnings.size - 8} more")
                }
            }
        }
        PackFileLogic.restoreEditNote(o)?.let { note ->
            item {
                Panel {
                    Text("Editing after the restore", style = MaterialTheme.typography.titleSmall)
                    Remark(note)
                }
            }
        }
        if (here > 0) item {
            Panel {
                Text(if (here == 1) "1 pack is in the app already" else "$here packs are in the app already", style = MaterialTheme.typography.titleSmall)
                Segments(listOf(false to "Keep mine", true to "Replace"), s.replace, { vm.setReplace(it) }, enabled = { !s.importing })
                Quiet(
                    if (s.replace) "The ticked packs go back to how they were in the backup. Stickers added since then are deleted."
                    else "Those packs stay as they are; only missing packs are restored.",
                )
                if (s.replace) PackFileLogic.replaceEditNote(o, s.selected)?.let { Remark(it) }
            }
        }
        items(o.packs, key = { it.index }) { p ->
            val on = p.index in s.selected
            Panel(Modifier.toggleable(on, enabled = !s.importing, role = Role.Checkbox) { vm.toggle(p.index) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(p.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Quiet(kindAndCount(p))
                        if (p.exists && on) Text(
                            if (s.replace) "Will be replaced" else "Already here, stays as it is",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (s.replace) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Checkbox(checked = on, onCheckedChange = null, enabled = !s.importing, modifier = Modifier.padding(12.dp))
                }
                if (p.stickers.isNotEmpty()) {
                    // Three thumbnails fit at 360 dp; a full grid for ten packs would be 300 bitmaps.
                    Row(horizontalArrangement = Arrangement.spacedBy(Magpie.Gap), verticalAlignment = Alignment.CenterVertically) {
                        p.stickers.take(3).forEach { Thumb(it, p.animated, player) }
                        if (p.stickers.size > 3) Quiet("+${p.stickers.size - 3}", maxLines = 1)
                    }
                }
            }
        }
    }
}
