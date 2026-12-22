package app.share2stik.ui

import android.text.format.DateUtils
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.share2stik.BuildConfig
import app.share2stik.update.UpdateState
import app.share2stik.update.Updater

/** Settings row: the installed version and "Check for updates" (GitHub Releases). */
@Composable
fun UpdateSettingsRow() {
    val ctx = LocalContext.current
    val state by Updater.state.collectAsStateWithLifecycle()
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
    val button: (@Composable () -> Unit)? = if (!Updater.enabled) null else {
        {
            when (val s = state) {
                UpdateState.Checking -> SideButton("Checking", onClick = {}, enabled = false, busy = true)
                is UpdateState.Available -> SideButton("Update", onClick = { Updater.showPrompt(s.offer) })
                is UpdateState.Ready -> SideButton("Install", onClick = { Updater.install(ctx) })
                is UpdateState.Downloading -> Unit
                else -> SideButton("Check now", onClick = { Updater.checkNow(ctx) })
            }
        }
    }
    SettingLine(
        "Check for updates",
        "Magpie ${Updater.currentVersionLabel()}" + (if (BuildConfig.DEBUG) ", debug build" else "") + "\n" + status,
        error = state is UpdateState.Failed && Updater.enabled,
        trailing = button,
    )
}
