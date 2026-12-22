package app.share2stik.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CropFree
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.share2stik.media.Aspect

/* The parts every screen is built from, so a control looks and behaves the same everywhere. */

/** The bar at the top of a screen inside the app. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScreenBar(title: String, onLeave: () -> Unit, close: Boolean = false, enabled: Boolean = true, subtitle: String? = null, actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(
        navigationIcon = {
            IconButton(onClick = onLeave, enabled = enabled) {
                if (close) Icon(Icons.Outlined.Close, "Close") else Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back")
            }
        },
        title = {
            Column {
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) Quiet(subtitle, maxLines = 1)
            }
        },
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
    )
}

/** Secondary text. */
@Composable
fun Quiet(text: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE, error: Boolean = false, align: TextAlign? = null) = Text(
    text, modifier, style = MaterialTheme.typography.bodySmall, maxLines = maxLines, overflow = TextOverflow.Ellipsis, textAlign = align,
    color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
)

/** The one thing to do on a screen. */
@Composable
fun MainButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false, icon: ImageVector? = null) =
    TextualButton(text, onClick, modifier, enabled, busy, icon, main = true)

/** Any other button. */
@Composable
fun SideButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false, icon: ImageVector? = null) =
    TextualButton(text, onClick, modifier, enabled, busy, icon, main = false)

@Composable
private fun TextualButton(text: String, onClick: () -> Unit, modifier: Modifier, enabled: Boolean, busy: Boolean, icon: ImageVector?, main: Boolean) {
    val c = MaterialTheme.colorScheme
    Button(
        onClick, modifier.heightIn(min = if (main) Magpie.ButtonHeight else Magpie.Touch), enabled = enabled, shape = MaterialTheme.shapes.medium,
        colors = if (main) ButtonDefaults.buttonColors(disabledContainerColor = c.surfaceContainerHigh, disabledContentColor = c.onSurfaceVariant)
        else ButtonDefaults.buttonColors(c.surfaceContainerHigh, c.onSurface, c.surfaceContainerHigh.copy(alpha = 0.5f), c.onSurface.copy(alpha = 0.45f)),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = if (main) c.onSurfaceVariant else c.primary)
        else if (icon != null) Icon(icon, null, Modifier.size(20.dp))
        if (busy || icon != null) Spacer(Modifier.width(8.dp))
        Text(text, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
}

/** A tile that does something: icon over a word. Tiles of one row share a height ([TileRow]). */
@Composable
fun ActionTile(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, main: Boolean = false, wide: Boolean = false) {
    val c = MaterialTheme.colorScheme
    val ink = if (main) c.onPrimaryContainer else c.onSurface
    val box = modifier.fillMaxHeight().clip(MaterialTheme.shapes.medium).background(if (main) c.primaryContainer else c.surfaceContainerHigh)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).alpha(if (enabled) 1f else 0.4f)
    if (wide) Row(box.heightIn(min = Magpie.Touch).padding(horizontal = 12.dp), Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(22.dp), tint = ink)
        Text(label, style = MaterialTheme.typography.labelLarge, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
    } else Column(box.heightIn(min = 66.dp).padding(horizontal = 6.dp, vertical = 10.dp), Arrangement.spacedBy(5.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Icon(icon, null, Modifier.size(24.dp), tint = ink)
        Text(label, style = MaterialTheme.typography.labelMedium, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
}

@Composable
fun TileRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) =
    Row(modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(Magpie.Gap), content = content)

/** An on/off tile; teal while it's on. */
@Composable
fun ToggleTile(icon: ImageVector, title: String, caption: String, on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val ink = if (on) c.onPrimaryContainer else c.onSurface
    Column(
        modifier.fillMaxHeight().clip(MaterialTheme.shapes.medium).background(if (on) c.primaryContainer else c.surfaceContainerHigh)
            .toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = onChange).alpha(if (enabled) 1f else 0.5f)
            .padding(horizontal = Magpie.Pad, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(22.dp), tint = ink)
            Spacer(Modifier.weight(1f))
            Text(if (on) "On" else "Off", style = MaterialTheme.typography.labelMedium, color = if (on) ink else c.onSurfaceVariant)
        }
        Text(title, style = MaterialTheme.typography.titleSmall, color = ink)
        Text(caption, style = MaterialTheme.typography.bodySmall, color = if (on) ink else c.onSurfaceVariant)
    }
}

/** A titled switch; the whole row toggles it. */
@Composable
fun SwitchRow(title: String, caption: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().heightIn(min = Magpie.Touch).toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Quiet(caption)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** One of a few: all of them in view, the chosen one teal. */
@Composable
fun <T> Segments(options: List<Pair<T, String>>, chosen: T?, onChoose: (T) -> Unit, modifier: Modifier = Modifier, enabled: (T) -> Boolean = { true }, icon: ((T) -> ImageVector)? = null) {
    val c = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth().height(IntrinsicSize.Min).clip(MaterialTheme.shapes.medium).background(c.surfaceContainerLowest).selectableGroup()) {
        options.forEach { (v, label) ->
            val on = v == chosen
            Row(
                Modifier.weight(1f).fillMaxHeight().heightIn(min = Magpie.Touch).padding(4.dp).clip(MaterialTheme.shapes.small)
                    .background(if (on) c.primaryContainer else Color.Transparent)
                    .selectable(on, enabled = enabled(v), role = Role.RadioButton) { onChoose(v) }.padding(horizontal = 6.dp, vertical = 6.dp),
                Arrangement.Center, Alignment.CenterVertically,
            ) {
                val ink = (if (on) c.onPrimaryContainer else c.onSurfaceVariant).copy(alpha = if (enabled(v)) 1f else 0.4f)
                if (icon != null) { Icon(icon(v), null, Modifier.size(18.dp), tint = ink); Spacer(Modifier.width(6.dp)) }
                Text(label, style = MaterialTheme.typography.labelMedium, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            }
        }
    }
}

/** The crop's shape, each drawn as what it is: down the side of a tall picture, or along under a wide one. */
@Composable
fun ShapePicker(chosen: Aspect, onChoose: (Aspect) -> Unit, modifier: Modifier = Modifier, down: Boolean, enabled: Boolean = true) {
    if (down) Column(modifier.width(64.dp).selectableGroup(), Arrangement.SpaceBetween) {
        Aspect.entries.forEach { ShapeCell(it, it == chosen, enabled, Modifier.fillMaxWidth().weight(1f)) { onChoose(it) } }
    } else Row(modifier.fillMaxWidth().selectableGroup(), Arrangement.spacedBy(4.dp)) {
        Aspect.entries.forEach { ShapeCell(it, it == chosen, enabled, Modifier.weight(1f).height(Magpie.Touch)) { onChoose(it) } }
    }
}

@Composable
private fun ShapeCell(a: Aspect, on: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val ink = if (on) c.onPrimaryContainer else c.onSurfaceVariant
    Column(
        modifier.padding(vertical = 1.dp).clip(MaterialTheme.shapes.small).background(if (on) c.primaryContainer else Color.Transparent)
            .selectable(on, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        Arrangement.spacedBy(3.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
    ) {
        val r = a.ratio
        Box(Modifier.size(18.dp), Alignment.Center) {
            if (r == null) Icon(Icons.Outlined.CropFree, null, Modifier.size(18.dp), tint = ink)
            else Box(Modifier.size((16 * minOf(1f, r)).dp, (16 / maxOf(1f, r)).dp).border(1.5.dp, ink, RoundedCornerShape(3.dp)))
        }
        Text(a.label, style = MaterialTheme.typography.labelSmall, color = ink, maxLines = 1)
    }
}

/** A tile that holds related things. */
@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

/** Something the app wants to say on a screen: a line at its side, no coloured box. */
@Composable
fun Remark(text: String, modifier: Modifier = Modifier) {
    val line = MaterialTheme.colorScheme.outline
    Text(
        text,
        modifier.fillMaxWidth().drawWithContent { drawContent(); drawRoundRect(line, size = Size(3.dp.toPx(), size.height), cornerRadius = CornerRadius(2.dp.toPx())) }
            .padding(start = 14.dp, top = 2.dp, bottom = 2.dp),
        style = MaterialTheme.typography.bodyMedium,
    )
}

/** Slim themed scrollbar for a verticalScroll column: 4 dp thumb, quiet colour, no track. Apply before verticalScroll. */
fun Modifier.scrollStateBar(state: ScrollState, color: Color): Modifier = drawWithContent {
    drawContent()
    val max = state.maxValue
    if (max <= 0 || max == Int.MAX_VALUE) return@drawWithContent
    val viewport = size.height
    val thumbH = (viewport * viewport / (viewport + max)).coerceAtLeast(24.dp.toPx())
    val y = (viewport - thumbH) * (state.value.toFloat() / max)
    val w = 4.dp.toPx()
    drawRoundRect(
        color.copy(alpha = if (state.isScrollInProgress) 0.8f else 0.35f),
        topLeft = Offset(size.width - w - 3.dp.toPx(), y), size = Size(w, thumbH), cornerRadius = CornerRadius(w / 2),
    )
}
