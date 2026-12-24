package app.share2stik.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyHorizontalGrid
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.unit.toSize
import app.share2stik.core.Core
import app.share2stik.media.BatchPlan.PACK_MAX

/** Which packs to rearrange together: two or more of one kind. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArrangeSheet(packs: List<Core.PackEntry>, onClose: () -> Unit, onGo: (List<String>) -> Unit) {
    var chosen by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val kind = packs.firstOrNull { it.pack.identifier in chosen }?.pack?.animated
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = Magpie.Edge).padding(bottom = 16.dp)) {
            Text("Arrange which packs?", Modifier.padding(start = 4.dp, bottom = 2.dp), style = MaterialTheme.typography.headlineSmall)
            Quiet("Choose two or more of the same kind: WhatsApp doesn't mix animated and still.", Modifier.padding(start = 4.dp, bottom = 8.dp))
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                packs.forEach { e ->
                    val id = e.pack.identifier
                    val on = id in chosen
                    val fits = kind == null || kind == e.pack.animated
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(MaterialTheme.shapes.medium)
                            .toggleable(on, enabled = fits, role = Role.Checkbox) { chosen = if (on) chosen - id else chosen + id }
                            .alpha(if (fits) 1f else 0.5f).padding(horizontal = 4.dp, vertical = 6.dp),
                        Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
                    ) {
                        Checkbox(on, onCheckedChange = null, Modifier.padding(8.dp), enabled = fits)
                        Column(Modifier.weight(1f)) {
                            Text(e.pack.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Quiet(packLine(e), maxLines = 1)
                        }
                    }
                }
            }
            MainButton(
                if (chosen.size < 2) "Choose at least 2 packs" else "Arrange ${chosen.size} packs",
                {
                    val go = packs.map { it.pack.identifier }.filter { it in chosen }
                    // Home is left with the sheet still open, which would keep the ticks for the next time.
                    chosen = emptyList()
                    onGo(go)
                },
                Modifier.fillMaxWidth().padding(top = 12.dp), enabled = chosen.size >= 2,
            )
        }
    }
}

/** One more pack for the arrange screen: one of the [others] of its kind, or a new one. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddPackSheet(others: List<Core.PackEntry>, animated: Boolean, full: Boolean, onAdd: (String) -> Unit, onMake: (String) -> Unit, onClose: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().imePadding().padding(horizontal = Magpie.Edge).padding(bottom = 16.dp),
            Arrangement.spacedBy(Magpie.Gap),
        ) {
            Text("Add a pack", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.headlineSmall)
            others.forEach { e ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .clickable(onClickLabel = "Add ${e.pack.name}", role = Role.Button) { onAdd(e.pack.identifier) }.padding(horizontal = Magpie.Pad, vertical = 8.dp),
                    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(e.pack.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Quiet(packLine(e), maxLines = 1)
                    }
                    Icon(Icons.Outlined.Add, null, tint = MaterialTheme.colorScheme.primary)
                }
            }
            if (full) Quiet("WhatsApp allows $MAX_PACKS packs per app, so there's no room for a new one.", Modifier.padding(4.dp))
            else {
                GroupName(if (others.isEmpty()) "A new ${if (animated) "animated" else "still"} pack" else "Or a new one")
                OutlinedTextField(name, { name = it.take(60) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Name (optional)") })
                MainButton("Make pack", { onMake(name) }, Modifier.fillMaxWidth())
            }
        }
    }
}

/** What the arrange screen draws on: a scrolling list per pack, and where it is on the screen. */
private class LaneView {
    val grid = LazyGridState()
    var at: LayoutCoordinates? = null
}

/** The sticker under the finger. [grip]: where in its tile the finger holds it. */
private class Held(val id: String, val grip: Offset, val side: Float)

/**
 * The draft and the drag. The finger is followed by the whole area, not by the tile it took: a tile
 * that moves to another list is a new one there, and the old one's gesture would end.
 * All positions are in the area's own pixels.
 */
@Stable
private class Arranger(lanes: List<Lane>) {
    var lanes by mutableStateOf(lanes)
    var held by mutableStateOf<Held?>(null)
        private set
    var finger by mutableStateOf(Offset.Zero)
        private set
    /** Scrolls the packs themselves when they lie under each other. */
    val stack = ScrollState(0)
    var area: LayoutCoordinates? = null
    private val views = HashMap<String, LaneView>()
    private var before = lanes
    private var start = Offset.Zero
    private var moved = false

    /** Two packs stand side by side and run down; more lie under each other and run to the right. */
    val rows get() = lanes.size > 2

    fun view(l: Lane) = views.getOrPut(l.pack) { LaneView() }

    private fun boxOf(l: Lane): Rect? {
        val a = area?.takeIf { it.isAttached } ?: return null
        return view(l).at?.takeIf { it.isAttached }?.let { a.localBoundingBoxOf(it, clipBounds = false) }
    }

    fun grab(p: Offset): Boolean {
        val l = lanes.firstOrNull { boxOf(it)?.contains(p) == true } ?: return false
        val at = p - boxOf(l)!!.topLeft
        val item = view(l).grid.layoutInfo.visibleItemsInfo.firstOrNull { Rect(it.offset.toOffset(), it.size.toSize()).contains(at) } ?: return false
        val id = (item.key as? String)?.takeIf { it in l.stickers } ?: return false
        before = lanes
        start = p
        finger = p
        moved = false
        held = Held(id, at - item.offset.toOffset(), item.size.width.toFloat())
        return true
    }

    fun drag(p: Offset, slop: Float) {
        finger = p
        // A finger that only rests on a sticker near an edge doesn't mean to scroll or move.
        if (!moved && (p - start).getDistance() < slop) return
        moved = true
        follow()
    }

    fun drop() { held = null }

    fun cancel() {
        if (held != null) lanes = before
        held = null
    }

    /** The lane under the finger, or the closest one. */
    private fun laneUnder(): Int? = lanes.indices.filter { boxOf(lanes[it]) != null }.minByOrNull {
        val b = boxOf(lanes[it])!!
        if (rows) maxOf(b.top - finger.y, finger.y - b.bottom, 0f) else maxOf(b.left - finger.x, finger.x - b.right, 0f)
    }

    /** Puts the held sticker where the finger is; the others make room. */
    private fun follow() {
        val id = held?.id ?: return
        val i = laneUnder() ?: return
        val box = boxOf(lanes[i]) ?: return
        val info = view(lanes[i]).grid.layoutInfo
        val p = finger - box.topLeft
        val slot = Arrange.slotAt(
            Offset(p.x.coerceIn(0f, maxOf(0f, box.width - 1)), p.y.coerceIn(0f, maxOf(0f, box.height - 1))),
            info.visibleItemsInfo.map { it.index to Rect(it.offset.toOffset(), it.size.toSize()) }, info.totalItemsCount, rows, inside = id in lanes[i].stickers,
        ) ?: return
        put(id, i, slot)
    }

    fun put(id: String, lane: Int, index: Int) {
        val next = Arrange.place(lanes, id, lane, index)
        if (next == lanes) return
        // A list keeps the first sticker it shows in its place, so one put before it would be out of sight.
        for (i in lanes.indices) if (next[i] != lanes[i]) view(lanes[i]).grid.let { it.requestScrollToItem(it.firstVisibleItemIndex, it.firstVisibleItemScrollOffset) }
        lanes = next
    }

    /** One frame of scrolling while the finger is near an end of a list; [step]: the most pixels it may go. */
    fun scroll(step: Float, zone: Float) {
        if (held == null || !moved) return
        val i = laneUnder() ?: return
        val b = boxOf(lanes[i]) ?: return
        val along = if (rows) Arrange.pull(finger.x, b.left, b.right, zone) else Arrange.pull(finger.y, b.top, b.bottom, zone)
        if (along != 0f) view(lanes[i]).grid.dispatchRawDelta(along * step)
        if (rows) {
            val down = Arrange.pull(finger.y, 0f, area?.size?.height?.toFloat() ?: 0f, zone)
            if (down != 0f) stack.dispatchRawDelta(down * step)
        }
        // On every frame: the lists are only where they scrolled to in the next one.
        follow()
    }

    companion object {
        /** Each lane as its pack's id followed by its stickers'. */
        val Saver = Saver<Arranger, ArrayList<ArrayList<String>>>(
            save = { a -> a.lanes.mapTo(ArrayList()) { l -> arrayListOf(l.pack).apply { addAll(l.stickers) } } },
            restore = { s -> Arranger(s.map { Lane(it.first(), it.drop(1)) }) },
        )
    }
}

/** Hold, then drag. After the hold every move is taken before the lists see it, so none of them scrolls along. */
private suspend fun PointerInputScope.holdAndDrag(arr: Arranger, enabled: () -> Boolean, onGrab: () -> Unit) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false)
    val hold = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
    if (!enabled() || !arr.grab(hold.position)) return@awaitEachGesture
    onGrab()
    var done = false
    try {
        while (!done) {
            val e = awaitPointerEvent(PointerEventPass.Initial)
            val c = e.changes.firstOrNull { it.id == down.id } ?: break
            // Android took the gesture away: it ends as a release that is used up already.
            if (!c.pressed && c.isConsumed) break
            e.changes.forEach { it.consume() }
            if (c.pressed) arr.drag(c.position, viewConfiguration.touchSlop) else { arr.drop(); done = true }
        }
    } finally {
        if (!done) arr.cancel()
    }
}

/**
 * Several [packs] of one kind on one screen; stickers are dragged to another place or another pack, and
 * more of [every] pack can join them ([onAdd]). Nothing is stored before Save, except a pack made here:
 * it goes again when the draft does.
 */
@Composable
fun ArrangeScreen(vm: MainViewModel, packs: List<Core.PackEntry>, every: List<Core.PackEntry>, onAdd: (String) -> Unit, onClose: () -> Unit) {
    val arr = rememberSaveable(saver = Arranger.Saver) { Arranger(Arrange.lanes(packs)) }
    LaunchedEffect(packs) { arr.lanes = Arrange.renew(arr.lanes, packs) }
    val snack = rememberMessages(vm)
    val player = rememberSoundPlayer()
    var saving by remember { mutableStateOf(false) }
    var leaving by rememberSaveable { mutableStateOf(false) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var made by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val changed = arr.lanes != Arrange.lanes(packs) || made.isNotEmpty()
    val problem = if (changed) Arrange.problem(arr.lanes, packs) else null
    val leave: () -> Unit = {
        when {
            saving -> {}
            changed -> leaving = true
            else -> onClose()
        }
    }
    BackHandler(onBack = leave)

    Scaffold(
        topBar = {
            ScreenBar("Arrange packs", leave, close = true, enabled = !saving) {
                IconButton(onClick = { player.stop(); adding = true }, enabled = !saving) { Icon(Icons.Outlined.Add, "Add a pack") }
            }
        },
        bottomBar = {
            val note = problem ?: if (changed) "Nothing changes in your packs until you save." else "Hold a sticker, then drag it. Tap one to hear it."
            val save = @Composable { m: Modifier ->
                MainButton(if (saving) "Saving…" else "Save", {
                    player.stop()
                    saving = true
                    vm.arrange(arr.lanes, packs) { ok -> saving = false; if (ok) onClose() }
                }, m, enabled = changed && problem == null && !saving && arr.held == null, busy = saving)
            }
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = Magpie.Pane) {
                val inset = Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                if (LocalConfiguration.current.screenHeightDp < 480) Row(inset.padding(horizontal = Magpie.Edge, vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    Quiet(note, Modifier.weight(1f), error = problem != null)
                    save(Modifier)
                } else Column(inset.padding(Magpie.Edge), Arrangement.spacedBy(10.dp)) {
                    Quiet(note, error = problem != null)
                    save(Modifier.fillMaxWidth())
                }
            }
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad -> Lanes(arr, packs, vm, player, enabled = !saving, Modifier.fillMaxSize().padding(pad)) }

    if (adding) AddPackSheet(
        others(every, packs), packs.first().pack.animated, full = every.size >= MAX_PACKS,
        onAdd = { adding = false; onAdd(it) },
        onMake = { name -> adding = false; vm.createPack(name.trim().ifEmpty { null }, packs.first().pack.animated) { made = made + it; onAdd(it) } },
        onClose = { adding = false },
    )
    if (leaving) AlertDialog(
        onDismissRequest = { leaving = false },
        title = { Text("Leave without saving?") },
        text = { Text("The stickers go back to where they were" + if (made.isEmpty()) "." else ", and the pack${if (made.size == 1) "" else "s"} you made here " + (if (made.size == 1) "is" else "are") + " deleted.") },
        confirmButton = { TextButton(onClick = {
            leaving = false
            onClose()
            // Unless a sticker was saved into it from elsewhere meanwhile.
            every.filter { it.pack.identifier in made && it.pack.stickers.isEmpty() }.forEach { vm.deletePack(it.pack.identifier) }
        }) { Text("Leave", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { leaving = false }) { Text("Keep arranging") } },
    )
}

/** What [AddPackSheet] offers next to [here]: the other packs of the same kind. */
private fun others(every: List<Core.PackEntry>, here: List<Core.PackEntry>) =
    every.filter { e -> e.pack.animated == here.first().pack.animated && here.none { it.pack.identifier == e.pack.identifier } }

/** A sticker and the pack its files are in: that stays the old one until the draft is saved. */
private class Placed(val entry: Core.PackEntry, val sticker: Core.Sticker)

@Composable
private fun Lanes(arr: Arranger, packs: List<Core.PackEntry>, vm: MainViewModel, player: SoundPlayer, enabled: Boolean, modifier: Modifier) {
    val all = remember(packs) { packs.flatMap { e -> e.pack.own().map { it.id to Placed(e, it) } }.toMap() }
    val touch = LocalHapticFeedback.current
    val canGrab = rememberNow(enabled)
    val density = LocalDensity.current
    val holding = arr.held != null
    // A pack that joins comes last: show it.
    var shown by remember { mutableStateOf(arr.lanes.size) }
    LaunchedEffect(arr.lanes.size) {
        if (arr.lanes.size > shown) { withFrameNanos {}; withFrameNanos {}; arr.stack.animateScrollTo(arr.stack.maxValue) }
        shown = arr.lanes.size
    }
    LaunchedEffect(holding) {
        if (!holding) return@LaunchedEffect
        val (zone, speed) = with(density) { 56.dp.toPx() to 900.dp.toPx() }
        var last = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            arr.scroll(speed * ((now - last) / 1e9f).coerceAtMost(0.05f), zone)
            last = now
        }
    }
    Box(
        modifier.onGloballyPositioned { arr.area = it }.pointerInput(arr) {
            holdAndDrag(arr, canGrab) { player.stop(); touch.performHapticFeedback(HapticFeedbackType.LongPress) }
        },
    ) {
        val lane: @Composable (Lane, Modifier) -> Unit = { l, m -> packs.firstOrNull { it.pack.identifier == l.pack }?.let { LaneBox(arr, l, it, packs, all, vm, player, enabled, m) } }
        if (arr.rows) Column(Modifier.fillMaxSize().verticalScroll(arr.stack).padding(Magpie.Edge), Arrangement.spacedBy(Magpie.Gap)) {
            arr.lanes.forEach { lane(it, Modifier.fillMaxWidth()) }
        } else Row(Modifier.fillMaxSize().padding(horizontal = Magpie.Edge, vertical = Magpie.Gap), Arrangement.spacedBy(Magpie.Gap)) {
            arr.lanes.forEach { lane(it, Modifier.weight(1f).fillMaxHeight()) }
        }
        arr.held?.let { h ->
            all[h.id]?.let { x ->
                val shape = shapeOf(x.sticker)
                Picture(
                    x, vm, moving = false,
                    // A little bigger than its place, so it shows from under the finger.
                    Modifier.offset { (arr.finger - h.grip * LIFT).round() }.size(with(density) { (h.side * LIFT).toDp() })
                        .shadow(12.dp, shape).clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHighest).border(2.dp, MaterialTheme.colorScheme.primary, shape),
                )
            }
        }
    }
}

private const val LIFT = 1.15f

/** [value] as it is when asked, for a gesture that outlives many recompositions. */
@Composable
private fun rememberNow(value: Boolean): () -> Boolean {
    val now = remember { mutableStateOf(value) }
    now.value = value
    return remember { { now.value } }
}

@Composable
private fun LaneBox(
    arr: Arranger, l: Lane, e: Core.PackEntry, packs: List<Core.PackEntry>, all: Map<String, Placed>, vm: MainViewModel, player: SoundPlayer, enabled: Boolean, modifier: Modifier,
) {
    val c = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.large
    val target = arr.held?.id in l.stickers
    val view = arr.view(l)
    Column(
        modifier.clip(shape).background(c.surfaceContainerLow).border(2.dp, if (target) c.primary else Color.Transparent, shape).padding(Magpie.Gap),
        Arrangement.spacedBy(Magpie.Gap),
    ) {
        val name = @Composable { m: Modifier -> Text(e.pack.name, m, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        val count = @Composable {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                val copies = Arrange.copies(l, packs)
                Quiet(
                    "${l.stickers.size} of ${PACK_MAX}" + when (copies) { 0 -> ""; 1 -> " + 1 copy"; else -> " + $copies copies" },
                    maxLines = 1, error = l.stickers.size > PACK_MAX,
                )
                if (e.pack.addedToWhatsApp) WhatsAppTick("In WhatsApp")
            }
        }
        if (arr.rows) Row(Modifier.padding(horizontal = 6.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) { name(Modifier.weight(1f)); count() }
        else Column(Modifier.padding(horizontal = 6.dp).padding(top = 2.dp)) { name(Modifier); count() }

        Box(if (arr.rows) Modifier.fillMaxWidth().height(ROW) else Modifier.fillMaxWidth().weight(1f)) {
            val tile: @Composable (String, Modifier) -> Unit = { id, m -> all[id]?.let { Tile(arr, l, it, packs, vm, player, enabled, m) } }
            val grid = Modifier.fillMaxSize().onGloballyPositioned { view.at = it }
            val gap = Arrangement.spacedBy(Magpie.Gap)
            if (arr.rows) LazyHorizontalGrid(GridCells.Fixed(1), grid, view.grid, horizontalArrangement = gap, verticalArrangement = gap) {
                items(l.stickers, key = { it }) { tile(it, Modifier.animateItem().size(ROW)) }
            } else LazyVerticalGrid(GridCells.Adaptive(64.dp), grid, view.grid, horizontalArrangement = gap, verticalArrangement = gap) {
                items(l.stickers, key = { it }) { tile(it, Modifier.animateItem().fillMaxWidth().aspectRatio(1f)) }
            }
            if (l.stickers.isEmpty()) Quiet("Empty. Drag stickers here.", Modifier.align(Alignment.Center).padding(8.dp), align = TextAlign.Center)
        }
    }
}

/** A sticker's side where the packs lie under each other. */
private val ROW = 80.dp

private fun shapeOf(s: Core.Sticker) = if (s.soundFile != null) Magpie.Talking else Magpie.Silent

@Composable
private fun Picture(x: Placed, vm: MainViewModel, moving: Boolean, modifier: Modifier) {
    val p = x.entry.pack
    StickerPicture(vm.imageFile(p.identifier, x.sticker.imageFile), p.imageDataVersion, moving, modifier.padding(6.dp))
}

@Composable
private fun Tile(arr: Arranger, l: Lane, x: Placed, packs: List<Core.PackEntry>, vm: MainViewModel, player: SoundPlayer, enabled: Boolean, modifier: Modifier) {
    val c = MaterialTheme.colorScheme
    val s = x.sticker
    val shape = shapeOf(s)
    val playing = player.playingId == s.id
    val held = arr.held?.id == s.id
    val at = l.stickers.indexOf(s.id)
    // The same moves without dragging, for TalkBack and switch access.
    val moves = if (!enabled) emptyList() else buildList {
        val here = arr.lanes.indexOfFirst { it.pack == l.pack }
        fun move(label: String, lane: Int, index: Int) = add(CustomAccessibilityAction(label) { arr.put(s.id, lane, index); true })
        if (at > 0) move("Move earlier", here, at - 1)
        if (at < l.stickers.size - 1) move("Move later", here, at + 1)
        arr.lanes.forEachIndexed { i, o -> if (i != here) move("Move to ${packs.firstOrNull { it.pack.identifier == o.pack }?.pack?.name}", i, o.stickers.size) }
    }
    Picture(
        x, vm, moving = playing && x.entry.pack.animated,
        modifier.clip(shape).background(c.surfaceContainerHigh)
            .then(if (playing || held) Modifier.border(2.dp, c.primary, shape) else Modifier)
            .semantics(mergeDescendants = true) { contentDescription = s.title ?: "Sticker"; customActions = moves }
            .then(
                s.soundFile?.let { f ->
                    Modifier.clickable(onClickLabel = if (playing) "Stop" else "Play", role = Role.Button) { vm.soundFile(x.entry.pack.identifier, f)?.let { player.toggle(s.id, it) } }
                } ?: Modifier,
            )
            .alpha(if (held) 0.25f else 1f),
    )
}
