package app.share2stik.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.share2stik.update.UpdateOffer
import app.share2stik.update.UpdateState
import app.share2stik.update.Updater

/**
 * The update prompt (Later / Skip this version / Update), its download progress and the install
 * step. Put once at the top of the app: it also runs the throttled start-up check and resumes the
 * install after the user allows "Install unknown apps".
 */
@Composable
fun UpdatePrompt() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { Updater.autoCheck(ctx) }
    LifecycleResumeEffect(Unit) {
        Updater.onResume(ctx)
        onPauseOrDispose { }
    }
    val state by Updater.state.collectAsStateWithLifecycle()
    when (val s = state) {
        is UpdateState.Available -> if (s.prompt) {
            UpdateDialog(
                s.offer,
                body = {
                    Column {
                        Notes(s.offer)
                        // Third choice kept out of the button row so it never overflows on a phone.
                        TextButton(onClick = { Updater.skip(ctx, s.offer) }) { Text("Skip this version") }
                    }
                },
                confirm = { MainButton("Update", onClick = { Updater.download(ctx, s.offer) }) },
                dismiss = { TextButton(onClick = Updater::later) { Text("Later") } },
            )
        }
        is UpdateState.Downloading -> UpdateDialog(
            s.offer,
            body = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val p = s.progress
                    if (p == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                    Text(
                        buildString {
                            append("Downloading")
                            if (p != null) append(" ${(p * 100).toInt()}%")
                            append(" of ${s.offer.apk.size / (1024 * 1024)} MB")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirm = {},
            dismiss = { TextButton(onClick = Updater::cancelDownload) { Text("Cancel") } },
        )
        is UpdateState.Ready -> UpdateDialog(
            s.offer,
            body = {
                Text(
                    if (s.needsPermission) "Allow Magpie to install apps (Install unknown apps), then come back: the update installs from here."
                    else "Downloaded. Android asks you to confirm the install.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirm = { MainButton("Install", onClick = { Updater.install(ctx) }) },
            dismiss = { TextButton(onClick = Updater::later) { Text("Later") } },
        )
        is UpdateState.Failed -> if (s.offer != null) {
            UpdateDialog(
                s.offer,
                body = { Text(s.message, color = MaterialTheme.colorScheme.error) },
                confirm = { MainButton("Retry", onClick = { Updater.download(ctx, s.offer) }) },
                dismiss = { TextButton(onClick = Updater::later) { Text("Later") } },
            )
        }
        else -> Unit
    }
}

@Composable
private fun UpdateDialog(
    offer: UpdateOffer,
    body: @Composable () -> Unit,
    confirm: @Composable () -> Unit,
    dismiss: @Composable () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (Updater.state.value !is UpdateState.Downloading) Updater.later() },
        title = { Text("Magpie ${offer.version.let { "${it.major}.${it.minor}.${it.patch}" }} is out") },
        text = body,
        confirmButton = confirm,
        dismissButton = dismiss,
    )
}

@Composable
private fun Notes(offer: UpdateOffer) {
    val scroll = rememberScrollState()
    Column(
        Modifier.heightIn(max = 280.dp).scrollStateBar(scroll, MaterialTheme.colorScheme.outline).verticalScroll(scroll).padding(end = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "You have ${Updater.currentVersionLabel()}.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val notes = offer.release.notes.trim()
        if (notes.isNotEmpty()) Text(notes, style = MaterialTheme.typography.bodyMedium)
    }
}
