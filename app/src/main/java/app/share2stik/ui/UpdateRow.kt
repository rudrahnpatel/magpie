package app.share2stik.ui

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.share2stik.BuildConfig
import app.share2stik.update.UpdateState
import app.share2stik.update.Updater

/** Settings card: the installed version and "Check for updates" (GitHub Releases). */
@Composable
fun UpdateSettingsRow() {
    val ctx = LocalContext.current
    val state by Updater.state.collectAsStateWithLifecycle()
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Check for updates", style = MaterialTheme.typography.titleSmall)
                Text(
                    "share2stik ${Updater.currentVersionLabel()}" + if (BuildConfig.DEBUG) " · debug build" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val status = when {
                    !Updater.enabled -> "Updates are off in this build: no release repo is set."
                    else -> when (val s = state) {
                        UpdateState.Checking -> "Checking…"
                        UpdateState.UpToDate -> "Up to date."
                        is UpdateState.Available -> "Version ${s.offer.release.tag} is available."
                        is UpdateState.Downloading -> "Downloading ${s.offer.release.tag}…"
                        is UpdateState.Ready -> "${s.offer.release.tag} downloaded, ready to install."
                        is UpdateState.Failed -> s.message
                        UpdateState.Idle -> Updater.lastCheck(ctx).let {
                            if (it == 0L) "Checks GitHub for new versions." else "Last checked " + DateUtils.getRelativeTimeSpanString(it)
                        }
                    }
                }
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state is UpdateState.Failed && Updater.enabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (Updater.enabled) {
                Spacer(Modifier.width(8.dp))
                when (val s = state) {
                    UpdateState.Checking -> FilledTonalButton(onClick = {}, enabled = false) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    }
                    is UpdateState.Available -> FilledTonalButton(onClick = { Updater.showPrompt(s.offer) }) { Text("Update") }
                    is UpdateState.Ready -> FilledTonalButton(onClick = { Updater.install(ctx) }) { Text("Install") }
                    is UpdateState.Downloading -> Unit
                    else -> FilledTonalButton(onClick = { Updater.checkNow(ctx) }) { Text("Check now") }
                }
            }
        }
    }
}
