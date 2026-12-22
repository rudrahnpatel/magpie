package app.share2stik.ui

import android.content.Context
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.share2stik.Prefs
import app.share2stik.R
import app.share2stik.media.AnimatedSticker
import app.share2stik.media.JobLog
import app.share2stik.update.Updater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(vm: MainViewModel, onBack: () -> Unit) {
    val ctx = vm.getApplication<android.app.Application>()
    val message by vm.message.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(message) { message?.let { snack.showSnackbar(it); vm.consumeMessage() } }
    var open by remember { mutableStateOf<File?>(null) }
    var licence by rememberSaveable { mutableStateOf(false) }
    val updating by vm.updating.collectAsStateWithLifecycle()
    // Read here, so the list is still there on the way back from a log.
    val logs by produceState(emptyList<File>(), updating) { value = withContext(Dispatchers.IO) { JobLog.saved(ctx) } }
    // Kept here so coming back from a log or the licence returns to the same place.
    val scroll = rememberScrollState()
    val inside = open != null || licence
    val up = { open = null; licence = false }

    BackHandler(enabled = inside, onBack = up)

    Scaffold(
        topBar = {
            ScreenBar(
                title = when {
                    open != null -> "Job log"
                    licence -> "Font licence"
                    else -> "Settings"
                },
                onLeave = { if (inside) up() else onBack() },
                subtitle = open?.name,
            )
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        val f = open
        when {
            f != null -> {
                val text by produceState("", f) { value = withContext(Dispatchers.IO) { runCatching { f.readText() }.getOrDefault("") } }
                Column(Modifier.fillMaxSize().padding(pad).padding(Magpie.Edge)) {
                    LogPanel(text.lines(), { text }, f.name, Modifier.fillMaxWidth().weight(1f), height = null)
                }
            }
            licence -> Licence(ctx, Modifier.fillMaxSize().padding(pad))
            else -> Column(
                Modifier.fillMaxSize().padding(pad).scrollStateBar(scroll, MaterialTheme.colorScheme.outline).verticalScroll(scroll)
                    .padding(horizontal = Magpie.Edge, vertical = Magpie.Gap),
                verticalArrangement = Arrangement.spacedBy(Magpie.Group),
            ) {
                Group("Your stickers") { StickerSettings(vm) }
                Group("Backup and storage") {
                    BackupSettingsRow(hasPacks = vm.packs.collectAsStateWithLifecycle().value.isNotEmpty())
                    EditProjectsRow(vm)
                    SettingLine("Clear cache", "Removes downloaded videos and work files. Your packs stay.") {
                        SideButton("Clear", onClick = { vm.clearCache() })
                    }
                }
                Group("Updates") {
                    UpdateSettingsRow()
                    YtDlpRow(vm)
                }
                Group("About") { About(vm, onLicence = { licence = true }) }
                Group("Troubleshooting") { Troubleshooting(logs, onOpen = { open = it }) }
            }
        }
    }
}

/** A named set of settings on one tile. */
@Composable
private fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Magpie.Gap)) {
        Text(title, Modifier.padding(horizontal = Magpie.Pad), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(vertical = 4.dp), content = content)
        }
    }
}

/** One compact row of a settings tile: what it is, and at most one thing to press at its end. */
@Composable
internal fun SettingLine(
    title: String,
    caption: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    error: Boolean = false,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier)
            .heightIn(min = Magpie.Touch).padding(horizontal = Magpie.Pad, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Quiet(caption, error = error)
        }
        if (trailing != null) {
            Spacer(Modifier.width(12.dp))
            trailing()
        }
    }
}

@Composable
private fun StickerSettings(vm: MainViewModel) {
    val motion by Prefs.motionStop.collectAsStateWithLifecycle()
    val nativeEnc by Prefs.nativeEncoder.collectAsStateWithLifecycle()
    val publisher by vm.defaultPublisher.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.loadDefaultPublisher() }
    val inRow = Modifier.padding(horizontal = Magpie.Pad, vertical = 10.dp)

    Column(inRow, verticalArrangement = Arrangement.spacedBy(Magpie.Gap)) {
        Text("Publisher name", style = MaterialTheme.typography.titleSmall)
        Quiet("WhatsApp shows it under a pack's name. Left empty, each pack shows its own name. To set one pack's, open the pack.")
        var text by remember(publisher) { mutableStateOf(publisher) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Magpie.Gap)) {
            OutlinedTextField(
                text, { text = it }, Modifier.weight(1f), singleLine = true, shape = MaterialTheme.shapes.medium,
                placeholder = { Text("Pack name", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            )
            SideButton("Save", onClick = { vm.setDefaultPublisher(text) }, enabled = text.trim() != publisher)
        }
    }
    Column(inRow) {
        val stops = AnimatedSticker.FPS_STOPS
        Text("Smooth or sharp", style = MaterialTheme.typography.titleSmall)
        Quiet("Where the editor's slider starts. Smoother has more frames, sharper a clearer picture.")
        Slider(
            value = motion.toFloat(),
            onValueChange = { Prefs.setMotionStop(it.roundToInt()) },
            modifier = Modifier.semantics { contentDescription = "Smooth or sharp" },
            valueRange = 0f..(stops.size - 1).toFloat(),
            steps = stops.size - 2,
        )
        Text(
            if (motion == 0) "Auto (up to ${stops[0]} fps)" else "${stops[motion]} fps",
            style = MaterialTheme.typography.labelMedium,
        )
    }
    SwitchRow(
        "Sharper encoder",
        "A sharper picture in the same 500 KB, and faster. Off uses ffmpeg; cut-outs always do.",
        nativeEnc, onChange = Prefs::setNativeEncoder, modifier = inRow,
    )
}

@Composable
private fun YtDlpRow(vm: MainViewModel) {
    val version by vm.ytDlpVersion.collectAsStateWithLifecycle()
    val updating by vm.updating.collectAsStateWithLifecycle()
    val at = Prefs.ytDlpCheckedAt
    val checked = if (at == 0L) "never updated" else "checked " + DateUtils.getRelativeTimeSpanString(at)
    SettingLine("Downloader (yt-dlp)", "${version ?: "Version not read yet"}, $checked. Updates itself daily.") {
        SideButton(if (updating) "Updating" else "Update", onClick = { vm.updateYtDlp() }, enabled = !updating, busy = updating)
    }
}

@Composable
private fun About(vm: MainViewModel, onLicence: () -> Unit) {
    val ytDlp by vm.ytDlpVersion.collectAsStateWithLifecycle()
    Row(Modifier.fillMaxWidth().padding(horizontal = Magpie.Pad, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = MaterialTheme.shapes.medium) {
            Column(Modifier.padding(6.dp)) { MagpieMark(size = 56.dp) }
        }
        Column(Modifier.weight(1f).padding(start = Magpie.Pad), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Magpie", style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Quiet("Version ${Updater.currentVersionLabel()}")
        }
    }
    Column(Modifier.padding(horizontal = Magpie.Pad, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Quiet("Makes WhatsApp sound stickers from shared videos.")
        Quiet("Sticker sounds need WhatsApp 2.26.48.10 or newer.")
        Quiet("yt-dlp: ${ytDlp ?: "not read yet"}")
    }
    SettingLine("Font licence", "Google Sans Flex, SIL Open Font License", onClick = onLicence)
}

@Composable
private fun Licence(ctx: Context, modifier: Modifier) {
    val text by produceState("") {
        value = withContext(Dispatchers.IO) {
            runCatching { ctx.resources.openRawResource(R.raw.google_sans_flex_ofl).bufferedReader().use { it.readText() } }.getOrDefault("")
        }
    }
    val scroll = rememberScrollState()
    Text(
        text,
        modifier.scrollStateBar(scroll, MaterialTheme.colorScheme.outline).verticalScroll(scroll).padding(Magpie.Edge),
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun Troubleshooting(logs: List<File>, onOpen: (File) -> Unit) {
    val debug by Prefs.debug.collectAsStateWithLifecycle()
    val ipv4 by Prefs.forceIpv4.collectAsStateWithLifecycle()
    val inRow = Modifier.padding(horizontal = Magpie.Pad, vertical = 10.dp)

    SwitchRow(
        "Force IPv4",
        "Keep on: without it, downloads hang on many networks.",
        ipv4, onChange = Prefs::setForceIpv4, modifier = inRow,
    )
    SwitchRow(
        "Debug mode",
        "Shows a live log while downloading and making stickers.",
        debug, onChange = Prefs::setDebug, modifier = inRow,
    )
    if (logs.isNotEmpty()) {
        Text("Recent job logs", inRow, style = MaterialTheme.typography.titleSmall)
        logs.forEach { l ->
            Row(
                Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpen(l) }.heightIn(min = Magpie.Touch).padding(horizontal = Magpie.Pad),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    l.nameWithoutExtension,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = Magpie.Gap),
                )
                Quiet("${(l.length() / 1024).coerceAtLeast(1)} KB", maxLines = 1)
            }
        }
    }
}
