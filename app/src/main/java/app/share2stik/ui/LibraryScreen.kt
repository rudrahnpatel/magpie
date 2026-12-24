package app.share2stik.ui

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.SmartDisplay
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.share2stik.R
import app.share2stik.core.Core

/** Home: every pack as a shelf of its stickers, and the ways to make a new one at the bottom. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    vm: MainViewModel, onSettings: () -> Unit, onOpenPack: (String) -> Unit, onArrange: (List<String>) -> Unit, onPhoto: (Uri) -> Unit, onEditPhoto: (EditTarget) -> Unit,
) {
    val packs by vm.packs.collectAsStateWithLifecycle()
    val snack = rememberMessages(vm)
    val addToWhatsApp = rememberAddToWhatsApp(vm)
    val player = rememberSoundPlayer()
    val actions = rememberStickerActions(vm, packs, onEditPhoto)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (packs.isNotEmpty()) { MagpieMark(48.dp); Spacer(Modifier.width(10.dp)) }
                        Text("Magpie", style = MaterialTheme.typography.headlineLarge)
                    }
                },
                actions = { IconButton(onClick = onSettings) { Icon(Icons.Outlined.Settings, "Settings") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        bottomBar = { CreateDock(vm, onPhoto) },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        if (packs.isEmpty()) EmptyLibrary(Modifier.padding(pad))
        else LazyColumn(Modifier.fillMaxSize().padding(pad), contentPadding = PaddingValues(bottom = 4.dp)) {
            item(key = "head") { PacksHead(vm, packs) { player.stop(); onArrange(it) } }
            items(packs, key = { it.pack.identifier }) { e ->
                Shelf(
                    e, vm, player, actions, onOpen = { player.stop(); onOpenPack(e.pack.identifier) },
                    onSend = { addToWhatsApp(e.pack.identifier, e.pack.name) }, Modifier.animateItem(),
                )
            }
        }
    }
}

/** Shows the app's messages in a snackbar. */
@Composable
fun rememberMessages(vm: MainViewModel): SnackbarHostState {
    val message by vm.message.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(message) { message?.let { snack.showSnackbar(it); vm.consumeMessage() } }
    return snack
}

/** The bird, white and teal; its black is the dark surface behind it, so it's never tinted. */
@Composable
fun MagpieMark(size: Dp, modifier: Modifier = Modifier) = Image(painterResource(R.drawable.magpie_mark), null, modifier.size(size))

@Composable
private fun PacksHead(vm: MainViewModel, packs: List<Core.PackEntry>, onArrange: (List<String>) -> Unit) {
    var asking by rememberSaveable { mutableStateOf(false) }
    var arranging by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = Magpie.Edge).padding(bottom = 10.dp), Arrangement.spacedBy(Magpie.Gap)) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), Arrangement.spacedBy(Magpie.Gap), Alignment.CenterVertically) {
            SideButton("New pack", { asking = true }, Modifier.weight(1f).fillMaxHeight(), icon = Icons.Outlined.Add)
            ImportPackButton(Modifier.weight(1f).fillMaxHeight())
        }
        if (Arrange.possible(packs)) SideButton("Move stickers between packs", { arranging = true }, Modifier.fillMaxWidth(), icon = Icons.Outlined.SwapHoriz)
    }
    if (arranging) ArrangeSheet(packs, onClose = { arranging = false }) { arranging = false; onArrange(it) }
    if (asking) NewPackDialog(onClose = { asking = false }) { name, animated -> asking = false; vm.createPack(name.trim().ifEmpty { null }, animated) }
}

@Composable
private fun NewPackDialog(onClose: () -> Unit, onMake: (String, Boolean) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var animated by rememberSaveable { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("New pack") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                OutlinedTextField(name, { name = it.take(60) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Name (optional)") })
                Segments(listOf(true to "Animated", false to "Still"), animated, { animated = it })
                Quiet("A WhatsApp pack holds one kind only.")
            }
        },
        confirmButton = { TextButton(onClick = { onMake(name, animated) }) { Text("Make pack") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}

/** What stands between a pack and WhatsApp, or what its copies are; null when there's nothing to say. */
internal fun packNote(st: Core.Status): String? = when {
    st.needsMore > 0 -> "WhatsApp needs 3 stickers in a pack: ${st.needsMore} more to go."
    st.issues.isNotEmpty() -> st.issues.first()
    st.variants > 0 -> "Copies make up the 3 WhatsApp needs. New stickers replace them."
    else -> null
}

private val Core.Status.broken get() = needsMore == 0 && issues.isNotEmpty()

@Composable
private fun Shelf(e: Core.PackEntry, vm: MainViewModel, player: SoundPlayer, actions: StickerActions, onOpen: () -> Unit, onSend: () -> Unit, modifier: Modifier) {
    val p = e.pack
    Column(modifier.fillMaxWidth().padding(bottom = 24.dp)) {
        Row(
            Modifier.fillMaxWidth().clickable(onClickLabel = "Open ${p.name}", onClick = onOpen).padding(start = 20.dp, end = 12.dp, top = 6.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(p.name, style = MaterialTheme.typography.headlineMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Quiet(packLine(e), Modifier.weight(1f, fill = false), maxLines = 1)
                    if (p.addedToWhatsApp) InWhatsApp()
                }
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (p.stickers.isEmpty()) {
            Box(
                Modifier.padding(horizontal = Magpie.Edge).fillMaxWidth().heightIn(min = 96.dp).border(1.5.dp, MaterialTheme.colorScheme.outlineVariant, Magpie.Silent).padding(16.dp),
                Alignment.Center,
            ) { Quiet("Empty. Choose this pack when you make a sticker.", align = TextAlign.Center) }
        } else LazyRow(contentPadding = PaddingValues(horizontal = Magpie.Edge), horizontalArrangement = Arrangement.spacedBy(Magpie.Gap)) {
            items(p.stickers, key = { it.id }) { s -> StickerTile(e, s, vm, player, actions, Modifier.width(TILE).animateItem()) }
        }
        PackSend(e, onSend, Modifier.padding(start = 20.dp, end = Magpie.Edge, top = 10.dp))
    }
}

/** The pack's note and, once the pack can go there, its button to WhatsApp. */
@Composable
private fun PackSend(e: Core.PackEntry, onSend: () -> Unit, modifier: Modifier) {
    val note = packNote(e.status)
    if (note == null && !e.status.ready) return
    Row(modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        PackNote(e.status, Modifier.weight(1f))
        if (e.status.ready) SendButton(e.pack.addedToWhatsApp, onSend)
    }
}

@Composable
internal fun PackNote(st: Core.Status, modifier: Modifier = Modifier) = Quiet(packNote(st).orEmpty(), modifier, error = st.broken)

/** Sending a pack the first time is the thing to do; sending it again is there when it's wanted. */
@Composable
internal fun SendButton(again: Boolean, onSend: () -> Unit, modifier: Modifier = Modifier) =
    if (again) SideButton("Update in WhatsApp", onSend, modifier) else MainButton("Add to WhatsApp", onSend, modifier)

/** Wing blue's only job. */
@Composable
internal fun InWhatsApp() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        WhatsAppTick(null)
        Text("In WhatsApp", Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary, maxLines = 1)
    }
}

/** The mark of [InWhatsApp]; [label] says so where the words have no room. */
@Composable
internal fun WhatsAppTick(label: String?) = with(MaterialTheme.colorScheme) {
    Icon(Icons.Outlined.Check, label, Modifier.size(16.dp).background(tertiaryContainer, CircleShape).padding(2.dp), tint = onTertiaryContainer)
}

/** No stickers yet: how the first one is made. The buttons for it are the same dock as always. */
@Composable
private fun EmptyLibrary(modifier: Modifier) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp),
        Arrangement.spacedBy(14.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
    ) {
        MagpieMark(136.dp)
        Text("Make your first sticker", style = MaterialTheme.typography.displaySmall, textAlign = TextAlign.Center)
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.Top) {
            Step("Open a reel on Instagram", Modifier.weight(1f)) { StepIcon(Icons.Outlined.SmartDisplay) }
            StepArrow()
            Step("Tap Share", Modifier.weight(1f)) { StepIcon(Icons.Outlined.Share) }
            StepArrow()
            Step("Choose Magpie", Modifier.weight(1f)) { MagpieMark(48.dp) }
        }
        Quiet("YouTube works the same way. If a friend sent you a pack, import it.", align = TextAlign.Center)
        ImportPackButton()
    }
}

@Composable
private fun StepIcon(icon: ImageVector) = Icon(icon, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.onSurface)

@Composable
private fun Step(text: String, modifier: Modifier, picture: @Composable () -> Unit) {
    Column(modifier, Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
        Box(Modifier.size(64.dp).clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainerHigh), Alignment.Center) { picture() }
        Text(text, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
    }
}

@Composable
private fun StepArrow() = Box(Modifier.size(20.dp, 64.dp), Alignment.Center) {
    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.outline)
}
