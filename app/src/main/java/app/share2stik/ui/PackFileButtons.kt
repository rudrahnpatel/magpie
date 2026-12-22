package app.share2stik.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.share2stik.R
import app.share2stik.core.Core
import app.share2stik.core.PackFileCore
import java.io.File
import java.time.LocalDate

/** What the files are sent and saved as. Apps don't know the extension, and a zip type would make some add ".zip". */
private const val PACK_FILE_MIME = "application/octet-stream"

/** Opens the system file picker; every file is selectable, since types and names can't be trusted here. */
@Composable
private fun rememberImport(vm: PackFileViewModel): () -> Unit {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.open(uri) }
    return { runCatching { picker.launch(arrayOf("*/*")) } }
}

@Composable
fun ImportPackButton(modifier: Modifier = Modifier, vm: PackFileViewModel = viewModel()) {
    OutlinedButton(onClick = rememberImport(vm), modifier = modifier.heightIn(min = 48.dp)) {
        Icon(Icons.Outlined.FileOpen, null, Modifier.size(18.dp))
        Text("Import a pack", Modifier.padding(start = 8.dp), maxLines = 1)
    }
}

@Composable
fun SharePackButton(entry: Core.PackEntry, vm: PackFileViewModel = viewModel()) {
    IconButton(onClick = { vm.sharePack(entry.pack.identifier, entry.pack.name) }, enabled = entry.status.ready) {
        Icon(Icons.Outlined.Share, "Share pack as a file")
    }
}

/** Settings card: back up all packs to a file, or restore from one. */
@Composable
fun BackupSettingsRow(hasPacks: Boolean, vm: PackFileViewModel = viewModel()) {
    val app = LocalContext.current.getString(R.string.app_name)
    var asking by rememberSaveable { mutableStateOf(false) }
    // Saveable: the file picker may outlive this screen.
    var withVideos by rememberSaveable { mutableStateOf(false) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(PACK_FILE_MIME)) { uri -> if (uri != null) vm.backup(uri, withVideos) }
    val restore = rememberImport(vm)
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Backup", style = MaterialTheme.typography.titleSmall)
            Text(
                "Saves all packs to one file where you choose, if you like with the videos that editing needs. Uninstalling the app deletes your packs, so back up first and restore afterwards.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = { withVideos = false; asking = true },
                    enabled = hasPacks,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) { Text("Back up", maxLines = 1) }
                OutlinedButton(onClick = restore, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Restore", maxLines = 1) }
            }
        }
    }
    if (asking) BackupDialog(
        vm, withVideos, { withVideos = it }, onDismiss = { asking = false },
        onSave = {
            asking = false
            runCatching { saver.launch(PackFileLogic.fileName("$app-backup-${LocalDate.now()}", PackFileCore.info.ext)) }
        },
    )
}

/** Asked every time, with the sizes: whether the backup takes the videos for editing along. */
@Composable
private fun BackupDialog(vm: PackFileViewModel, withVideos: Boolean, onVideos: (Boolean) -> Unit, onDismiss: () -> Unit, onSave: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadSizes() }
    val sizes by vm.sizes.collectAsStateWithLifecycle()
    val s = sizes
    val can = s != null && s.editable > 0
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Back up all packs") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    Modifier.fillMaxWidth().toggleable(withVideos, enabled = can, role = Role.Checkbox, onValueChange = onVideos).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = withVideos, onCheckedChange = null, enabled = can)
                    Column(Modifier.padding(start = 12.dp)) {
                        Text("Include videos for editing", style = MaterialTheme.typography.titleSmall)
                        Text(
                            when {
                                s == null -> "Counting…"
                                !can -> "No sticker has one stored."
                                else -> "Adds ${PackFileLogic.size(s.projectsBytes)} for ${PackFileLogic.count(s.editable, "sticker")}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (can) Text(
                    if (withVideos) "Stickers can be edited after a restore just like now."
                    else "Without them the stickers come back, but can't be fully edited. Tick this if you're about to uninstall the app or change phones.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (s != null) Text(
                    "Backup size: about ${PackFileLogic.size(s.bytes + if (withVideos) s.projectsBytes else 0)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = { TextButton(onClick = onSave, enabled = s != null) { Text("Choose where to save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Progress and result dialogs plus the share sheet; once, above whatever screen is showing. */
@Composable
fun PackFileOverlay(vm: PackFileViewModel) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { vm.shares.collect { sharePackFile(ctx, it) } }
    val state by vm.state.collectAsStateWithLifecycle()
    when (val s = state) {
        is PackFileViewModel.State.Busy -> AlertDialog(
            onDismissRequest = {},
            title = { Text(s.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                val p = s.progress
                if (p == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else LinearProgressIndicator({ p }, Modifier.fillMaxWidth())
            },
            confirmButton = { TextButton(onClick = vm::close) { Text("Cancel") } },
        )
        is PackFileViewModel.State.Notice -> AlertDialog(
            onDismissRequest = vm::close,
            title = { Text(s.title) },
            text = { Text(s.text, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = vm::close) { Text("OK") } },
        )
        else -> Unit
    }
}

private fun sharePackFile(ctx: Context, file: File) {
    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = PACK_FILE_MIME
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        ctx.startActivity(Intent.createChooser(send, "Share sticker pack"))
    } catch (_: ActivityNotFoundException) {
        // Nothing on the phone can take a file; the system chooser says so itself.
    }
}
