package app.share2stik.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.share2stik.core.Core
import app.share2stik.media.Aspect
import app.share2stik.media.StickerImage

/** The crop shapes beside or under the picture. */
class Shapes(val chosen: Aspect, val enabled: Boolean, val onChoose: (Aspect) -> Unit)

/**
 * The frame of every screen that makes a sticker. The picture ([stage], [ratio] wide by high) stays at
 * the top and [bar], with the button that finishes, at the bottom; only the settings between them
 * scroll. A tall picture has the shapes at its side, where there's room anyway. On a phone lying on
 * its side the picture is on the left. [stage] null: a screen without one. [keep]: the picture shrinks
 * instead of leaving while the keyboard is up, for typing that shows on it.
 */
@Composable
fun MakeLayout(
    modifier: Modifier,
    ratio: Float,
    shapes: Shapes?,
    stage: (@Composable BoxScope.() -> Unit)?,
    bar: @Composable ColumnScope.() -> Unit,
    keep: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    // With the keyboard up there's room for the field being typed in, not for the picture too.
    val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    BoxWithConstraints(modifier.fillMaxSize()) {
        val all = maxHeight
        if (maxWidth > all && maxWidth >= 600.dp && stage != null) Row {
            Box(Modifier.weight(0.42f).fillMaxHeight().padding(start = Magpie.Edge, end = 8.dp, bottom = 12.dp)) { Stage(ratio, shapes, all, side = true, stage) }
            Pane(Modifier.weight(0.58f).fillMaxHeight(), bar, content)
        } else Column {
            if (stage != null && (keep || !typing)) Box(Modifier.padding(start = Magpie.Edge, end = Magpie.Edge, bottom = 12.dp)) { Stage(ratio, shapes, all * if (typing) 0.2f else 0.44f, side = ratio < 0.85f, stage) }
            Pane(Modifier.weight(1f).fillMaxWidth(), bar, content)
        }
    }
}

@Composable
private fun Stage(ratio: Float, shapes: Shapes?, limit: androidx.compose.ui.unit.Dp, side: Boolean, stage: @Composable BoxScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val picker = if (shapes == null) 0.dp else if (side) 72.dp else 52.dp
        val w = maxWidth - if (side) picker else 0.dp
        val h = minOf(w / ratio, limit - if (side) 0.dp else picker).coerceAtLeast(140.dp)
        val frame: @Composable (Modifier) -> Unit = { m ->
            Box(m.height(h).clip(MaterialTheme.shapes.large).background(MaterialTheme.colorScheme.surfaceContainerLowest), Alignment.Center) {
                // The whole frame, letterboxed (never filled or cropped), so a crop box maps 1:1 onto it.
                BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val (fw, fh) = StickerImage.fitInside(maxWidth.value, maxHeight.value, ratio)
                    Box(Modifier.size(fw.dp, fh.dp), Alignment.Center, content = stage)
                }
            }
        }
        if (shapes == null) frame(Modifier.fillMaxWidth())
        else if (side) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            frame(Modifier.weight(1f))
            ShapePicker(shapes.chosen, shapes.onChoose, Modifier.height(h), down = true, enabled = shapes.enabled)
        } else Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            frame(Modifier.fillMaxWidth())
            ShapePicker(shapes.chosen, shapes.onChoose, down = false, enabled = shapes.enabled)
        }
    }
}

@Composable
private fun Pane(modifier: Modifier, bar: @Composable ColumnScope.() -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    Surface(modifier, color = MaterialTheme.colorScheme.surfaceContainerLow, shape = Magpie.Pane) {
        Column(Modifier.imePadding()) {
            Column(
                Modifier.weight(1f).fillMaxWidth().scrollStateBar(scroll, MaterialTheme.colorScheme.outline).verticalScroll(scroll)
                    .padding(horizontal = Magpie.Edge).padding(top = 16.dp, bottom = 20.dp),
                Arrangement.spacedBy(Magpie.Group), content = content,
            )
            Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = Magpie.Edge, vertical = 12.dp), Arrangement.spacedBy(8.dp), content = bar)
            }
        }
    }
}

/** The name over a group of controls. */
@Composable
fun GroupName(text: String) = Text(text, style = MaterialTheme.typography.titleMedium)

/**
 * The end of a make screen: which pack ([pack], null = it has no choice) and the button. While
 * [busy] says what's being done, the button takes the whole width.
 */
@Composable
fun SaveBar(pack: String?, onPack: () -> Unit, note: String?, problem: Boolean, button: String, enabled: Boolean, busy: String?, onSave: () -> Unit) {
    if (note != null) Quiet(note, error = problem)
    Row(horizontalArrangement = Arrangement.spacedBy(Magpie.Gap), verticalAlignment = Alignment.CenterVertically) {
        if (pack != null && busy == null) Row(
            Modifier.weight(0.46f).heightIn(min = Magpie.ButtonHeight).clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .clickable(onClickLabel = "Pack: $pack. Change", role = Role.Button, onClick = onPack).padding(start = 14.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Save in", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                Text(pack, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(Icons.Outlined.ExpandMore, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        MainButton(busy ?: button, onSave, Modifier.weight(0.54f), enabled = enabled && busy == null, busy = busy != null)
    }
}

/** Where a new sticker goes: the packs of its kind with [need] free places, or a new one. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PackSheet(
    packs: List<Core.PackEntry>, animated: Boolean, need: Int, choice: String?, onChoose: (String?) -> Unit,
    newName: String, onNewName: (String) -> Unit, onClose: () -> Unit,
) {
    val kind = if (animated) "animated" else "still"
    // Picking a pack is the whole job; a new one may still want a name.
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().imePadding().padding(horizontal = Magpie.Edge).padding(bottom = 16.dp)) {
            Text("Save in which pack?", Modifier.padding(start = 4.dp, bottom = 2.dp), style = MaterialTheme.typography.headlineSmall)
            Quiet("Only $kind packs: WhatsApp doesn't mix the two kinds.", Modifier.padding(start = 4.dp, bottom = 8.dp))
            packs.forEach { e ->
                val full = e.status.free < need
                PackRow(e.pack.name, if (full) "Full" else packLine(e).substringAfter(" · "), e.pack.identifier == choice, !full) { onChoose(e.pack.identifier); onClose() }
            }
            PackRow("New pack", null, choice == null, true) { onChoose(null) }
            if (choice == null) {
                OutlinedTextField(
                    newName, { onNewName(it.take(60)) }, Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 12.dp),
                    label = { Text("Name (optional)") }, placeholder = { Text("My sounds ${packs.size + 1}") }, singleLine = true,
                )
                MainButton("Use a new pack", onClose, Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun PackRow(name: String, line: String?, on: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(MaterialTheme.shapes.medium).selectable(on, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .alpha(if (enabled) 1f else 0.5f).padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(on, onClick = null, Modifier.padding(8.dp))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (line != null) Quiet(line, maxLines = 1)
        }
    }
}

internal fun packLine(e: Core.PackEntry): String {
    val real = e.status.count - e.status.variants
    return (if (e.pack.animated) "Animated · " else "Still · ") + (if (real == 1) "1 sticker" else "$real stickers") +
        when (e.status.variants) { 0 -> ""; 1 -> " + 1 copy"; else -> " + ${e.status.variants} copies" }
}

/** Quick add: the switch that fills a pack up to WhatsApp's 3 with [n] copies of the new sticker. */
@Composable
fun CopiesSwitch(n: Int, on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) = SwitchRow(
    if (n == 1) "Add 1 copy to fill the pack" else "Add $n copies to fill the pack",
    "WhatsApp only takes packs of 3 or more. With copies you can send this one now; your next stickers replace them.",
    on, enabled, onChange,
)

/** A labelled fold for settings that are rarely changed; [now] says what they are set to. */
@Composable
fun Fold(title: String, now: String, content: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = Magpie.Touch).clip(MaterialTheme.shapes.small)
                .clickable(onClickLabel = if (open) "Hide" else "Show", role = Role.Button) { open = !open },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Quiet(now)
            }
            Text(if (open) "Done" else "Change", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        if (open) Column(Modifier.padding(top = 8.dp), Arrangement.spacedBy(8.dp), content = content)
    }
}
