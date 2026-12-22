package app.share2stik.ui

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import app.share2stik.media.Caption
import app.share2stik.media.StickerImage
import app.share2stik.media.TextLayer
import kotlin.math.abs

private const val SIDE = StickerImage.SIDE.toFloat()

/** A sticker picture without its words ([bare]), with the words drawn over it as they are now. */
@Composable
fun Captioned(bare: Bitmap, caption: Caption, modifier: Modifier = Modifier) = Canvas(modifier.semantics { contentDescription = "Sticker" }) { sticker(bare, caption) }

/** The 512 canvas, centred, as big as fits; returns its scale and corner. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.sticker(bare: Bitmap?, caption: Caption): Pair<Float, Offset> {
    val k = minOf(size.width, size.height) / SIDE
    val at = Offset((size.width - SIDE * k) / 2, (size.height - SIDE * k) / 2)
    drawIntoCanvas {
        val c = it.nativeCanvas
        c.save()
        c.translate(at.x, at.y)
        c.scale(k, k)
        if (bare != null) c.drawBitmap(bare, null, RectF(0f, 0f, SIDE, SIDE), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        caption.draw(c)
        c.restore()
    }
    return k to at
}

/**
 * The sticker with its texts as layers: a finger drags the one it lands on, two fingers resize it
 * (or the [chosen] one, so small texts needn't be hit). Near the middle it snaps to it.
 */
@Composable
fun TextStage(bare: Bitmap?, caption: Caption, chosen: Int?, enabled: Boolean, onChoose: (Int) -> Unit, onChange: (Caption) -> Unit) {
    val cur by rememberUpdatedState(caption)
    val sel by rememberUpdatedState(chosen)
    val choose by rememberUpdatedState(onChoose)
    val change by rememberUpdatedState(onChange)
    var centred by remember { mutableStateOf(false) }
    val line = MaterialTheme.colorScheme.primary
    Canvas(
        Modifier.fillMaxSize().padding(8.dp).semantics { contentDescription = "Sticker with its text. Drag a text to move it." }.pointerInput(enabled) {
            if (enabled) awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val k = minOf(size.width, size.height) / SIDE
                val left = (size.width - SIDE * k) / 2
                val top = (size.height - SIDE * k) / 2
                val hit = cur.at((down.position.x - left) / k, (down.position.y - top) / k)
                val i = hit ?: sel ?: return@awaitEachGesture
                if (hit != null) choose(hit)
                var l = Caption.settled(cur.layers.getOrNull(i) ?: return@awaitEachGesture)
                var travel = Offset.Zero
                var moving = false
                try {
                    while (true) {
                        val ev = awaitPointerEvent()
                        val on = ev.changes.filter { it.pressed }
                        if (on.isEmpty()) break
                        val two = on.size >= 2
                        // One finger next to every text moves nothing.
                        if (!two && hit == null) continue
                        val pan = if (two) ev.calculatePan() else on.first().positionChange()
                        travel += pan
                        if (!two && !moving && travel.getDistance() < viewConfiguration.touchSlop) continue
                        moving = true
                        l = l.copy(
                            x = (l.x + pan.x / k / SIDE).coerceIn(0f, 1f), y = (l.y + pan.y / k / SIDE).coerceIn(0f, 1f),
                            size = if (two) (l.size * ev.calculateZoom()).coerceIn(TextLayer.MIN, TextLayer.MAX) else l.size,
                        )
                        centred = abs(l.x - 0.5f) < 0.025f
                        val shown = if (centred) l.copy(x = 0.5f) else l
                        change(cur.with(i) { shown.copy(text = it.text) })
                        ev.changes.forEach { it.consume() }
                    }
                } finally {
                    centred = false
                }
            }
        },
    ) {
        val (k, at) = sticker(bare, caption)
        if (centred) drawLine(line, Offset(size.width / 2, at.y), Offset(size.width / 2, at.y + SIDE * k), 1.5.dp.toPx())
        caption.layers.getOrNull(chosen ?: -1)?.takeIf { it.text.isNotBlank() }?.let { l ->
            val b = Caption.bounds(l)
            val pad = 4.dp.toPx()
            drawRoundRect(
                line, Offset(at.x + b.left * k - pad, at.y + b.top * k - pad), Size(b.width() * k + 2 * pad, b.height() * k + 2 * pad),
                CornerRadius(8.dp.toPx()), style = Stroke(1.5.dp.toPx()),
            )
        }
    }
}

/** The words of every text on [TextStage], and the chosen one's size. */
@Composable
fun TextPanel(caption: Caption, chosen: Int?, enabled: Boolean, onChoose: (Int?) -> Unit, onChange: (Caption) -> Unit) {
    var added by remember { mutableStateOf<Int?>(null) }
    val focus = remember { FocusRequester() }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Quiet(if (caption.isEmpty) "Add a text, then drag it anywhere on the sticker." else "Drag to move it, pinch to resize it.")
        caption.layers.forEachIndexed { i, l ->
            OutlinedTextField(
                l.text, { t -> onChange(caption.with(i) { it.copy(text = Caption.typed(t)) }) },
                Modifier.fillMaxWidth().then(if (i == added) Modifier.focusRequester(focus) else Modifier).onFocusChanged { if (it.isFocused) onChoose(i) },
                enabled = enabled, singleLine = true, label = { Text("Text ${i + 1}") },
                trailingIcon = {
                    IconButton(onClick = { added = null; onChoose(null); onChange(Caption(caption.layers.filterIndexed { n, _ -> n != i })) }, enabled = enabled) { Icon(Icons.Outlined.Close, "Delete text ${i + 1}") }
                },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
            )
            if (i == chosen && l.text.isNotBlank()) Slider(
                value = Caption.drawnSize(l), onValueChange = { v -> onChange(caption.with(i) { it.copy(size = v) }) }, enabled = enabled,
                valueRange = TextLayer.MIN..TextLayer.MAX, modifier = Modifier.padding(horizontal = 4.dp).semantics { contentDescription = "Size of text ${i + 1}" },
            )
        }
        if (caption.layers.size < Caption.MAX_LAYERS) SideButton(
            if (caption.isEmpty) "Add text" else "Add another text",
            { added = caption.layers.size; onChoose(added); onChange(caption.plusLayer()) },
            Modifier.fillMaxWidth(), enabled = enabled, icon = Icons.Outlined.Add,
        )
    }
    // The keyboard comes up for a new text, and only for that.
    LaunchedEffect(added) { if (added != null) runCatching { focus.requestFocus() } }
}

/** Crop the picture, or place the words on the sticker: one stage for both. */
@Composable
fun StageSwitch(text: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) =
    Segments(listOf(false to "Crop", true to "Text"), text, onChange, enabled = { enabled })
