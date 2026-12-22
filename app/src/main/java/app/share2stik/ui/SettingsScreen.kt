package app.share2stik.ui

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.share2stik.Prefs
import app.share2stik.media.JobLog
import app.share2stik.media.AnimatedSticker
import androidx.compose.material3.Slider
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: MainViewModel, onBack: () -> Unit) {
    val ctx = vm.getApplication<android.app.Application>()
    val debug by Prefs.debug.collectAsStateWithLifecycle()
    val ipv4 by Prefs.forceIpv4.collectAsStateWithLifecycle()
    val motion by Prefs.motionStop.collectAsStateWithLifecycle()
    val nativeEnc by Prefs.nativeEncoder.collectAsStateWithLifecycle()
    val publisher by vm.defaultPublisher.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.loadDefaultPublisher() }
    val version by vm.ytDlpVersion.collectAsStateWithLifecycle()
    val updating by vm.updating.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(message) { message?.let { snack.showSnackbar(it); vm.consumeMessage() } }
    var refreshLogs by remember { mutableIntStateOf(0) }
    val logs by produceState(emptyList<File>(), refreshLogs, updating) { value = withContext(Dispatchers.IO) { JobLog.saved(ctx) } }
    var open by remember { mutableStateOf<File?>(null) }

    BackHandler(enabled = open != null) { open = null }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { if (open != null) open = null else onBack() }) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back")
                    }
                },
                title = { Text(if (open != null) "Job log" else "Settings", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        val f = open
        if (f != null) {
            val text by produceState("", f) { value = withContext(Dispatchers.IO) { runCatching { f.readText() }.getOrDefault("") } }
            Column(Modifier.fillMaxSize().padding(pad).padding(12.dp)) {
                Text(f.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(8.dp))
                LogPanel(text.lines(), { text }, f.name, Modifier.fillMaxWidth().weight(1f), height = null)
            }
            return@Scaffold
        }
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Group {
                SwitchRow(
                    "Debug mode",
                    "Shows a live log while downloading and making stickers: yt-dlp and ffmpeg commands, all their output and step timings.",
                    debug, Prefs::setDebug,
                )
                SwitchRow(
                    "Force IPv4",
                    "Downloads over IPv4 only. Keep this on: on many networks the IPv6 route to Instagram/YouTube stalls and downloads hang.",
                    ipv4, Prefs::setForceIpv4,
                )
            }
            Group {
                Text("Publisher name", style = MaterialTheme.typography.titleSmall)
                Text(
                    "WhatsApp shows it under each pack's name. Leave it empty and every pack shows its own name there. " +
                        "A pack can have its own in the Library (edit pack).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                var text by remember(publisher) { mutableStateOf(publisher) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        text, { text = it }, Modifier.weight(1f), singleLine = true,
                        placeholder = { Text("Pack name") },
                    )
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = { vm.setDefaultPublisher(text) }, enabled = text.trim() != publisher) { Text("Save") }
                }
            }
            Group {
                Text("Animated stickers: Smooth ↔ Sharp", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Where the editor's slider starts. WhatsApp allows 500 KB per animated sticker: smoother means more frames and a softer " +
                        "picture, sharper means fewer frames (never below 10 fps). At the Smooth end the app picks the smoothest frame rate that still looks good.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val stops = AnimatedSticker.FPS_STOPS
                Slider(
                    value = motion.toFloat(),
                    onValueChange = { Prefs.setMotionStop(it.roundToInt()) },
                    valueRange = 0f..(stops.size - 1).toFloat(),
                    steps = stops.size - 2,
                )
                Text(
                    if (motion == 0) "Auto (up to ${stops[0]} fps)" else "${stops[motion]} fps",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                SwitchRow(
                    "Sharper encoder",
                    "Encodes animated stickers in the app's own encoder, which sends only the parts of each frame that change: " +
                        "a much sharper picture in the same 500 KB, and faster. Off uses ffmpeg's encoder. Cut-outs always use ffmpeg.",
                    nativeEnc, Prefs::setNativeEncoder,
                )
            }
            Group {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("yt-dlp", style = MaterialTheme.typography.titleSmall)
                        Text(
                            buildString {
                                append(version ?: "version not read yet")
                                val at = Prefs.ytDlpCheckedAt
                                append(" · ")
                                append(if (at == 0L) "never updated" else "checked " + DateUtils.getRelativeTimeSpanString(at))
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "Updates itself once a day. Instagram and YouTube break old versions.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    FilledTonalButton(onClick = { vm.updateYtDlp() }, enabled = !updating) {
                        if (updating) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("Updating")
                        } else Text("Update now")
                    }
                }
            }
            Group {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Clear cache", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Deletes downloaded videos, work files and yt-dlp's cache. Your packs stay.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = { vm.clearCache() }) { Text("Clear") }
                }
            }
            BackupSettingsRow(hasPacks = vm.packs.collectAsStateWithLifecycle().value.isNotEmpty())
            Group { EditProjectsRow(vm) }
            UpdateSettingsRow()
            if (logs.isNotEmpty()) {
                Group {
                    Text("Recent job logs", style = MaterialTheme.typography.titleSmall)
                    logs.forEach { l ->
                        Row(
                            Modifier.fillMaxWidth().clickable { open = l }.padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                l.nameWithoutExtension,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text("${(l.length() / 1024).coerceAtLeast(1)} KB", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun Group(content: @Composable () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
    }
}

@Composable
private fun SwitchRow(title: String, caption: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(caption, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
