package app.share2stik.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale

object EditProjects {
    fun size(bytes: Long): String =
        if (bytes >= 1_048_576) String.format(Locale.ROOT, "%.1f MB", bytes / 1_048_576.0) else "${(bytes + 1023) / 1024} KB"
}

/** Settings: the space the edit projects take, and a way to get it back. */
@Composable
fun EditProjectsRow(vm: MainViewModel) {
    val usage by vm.projects.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.loadProjects() }
    var confirm by remember { mutableStateOf(false) }
    val u = usage
    val n = u?.stickers ?: 0
    val stickers = "$n sticker" + if (n == 1) "" else "s"
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Edit projects", style = MaterialTheme.typography.titleSmall)
            Text(
                when {
                    u == null -> "Reading…"
                    n == 0 && u.bytes == 0L -> "Nothing stored. New stickers keep a short piece of their video or photo, so you can edit them later."
                    else -> "${EditProjects.size(u.bytes)} · $stickers can be edited. Each keeps a short piece of its video or photo."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        OutlinedButton(onClick = { confirm = true }, enabled = u != null && (n > 0 || u.bytes > 0)) { Text("Clear") }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Clear edit projects?") },
            text = {
                Text("Frees ${EditProjects.size(u?.bytes ?: 0)}. All your stickers and packs stay, but $stickers can no longer be edited, " +
                    "and a removed background can no longer be restored: the stored video and photo pieces are deleted. This can't be undone.")
            },
            confirmButton = { TextButton(onClick = { confirm = false; vm.clearProjects() }) { Text("Clear") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}
