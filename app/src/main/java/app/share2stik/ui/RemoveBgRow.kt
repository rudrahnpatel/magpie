package app.share2stik.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.share2stik.Prefs
import app.share2stik.media.BackgroundRemover
import app.share2stik.media.BackgroundRemover.ModelState
import app.share2stik.media.CutModel
import kotlin.math.roundToInt

/**
 * "Remove background" switch for the sticker card. Animated: each frame of the clip is cut out
 * once (cached), with a Person (fast) / Any subject choice; Still: the chosen frame.
 * See .notes/remove_background.md.
 */
@Composable
fun RemoveBgRow(s: Editor.Ready, vm: MainViewModel) {
    val model by BackgroundRemover.state.collectAsStateWithLifecycle()
    // The Play services model matters for stills and for "Any subject"; "Person" is bundled.
    val usesPlayModel = !s.animated || s.cutModel == CutModel.ANY
    val note: String = when {
        !s.removeBg -> "Cut out the person or object, with a white outline."
        s.cutProgress != null -> "Cutting out frame ${s.cutProgress.done} of ${s.cutProgress.total}…"
        usesPlayModel && model is ModelState.Checking -> "Checking the cut-out model…"
        usesPlayModel && model is ModelState.Downloading -> (model as ModelState.Downloading).progress
            ?.let { "Downloading the cut-out model… ${(it * 100).roundToInt()} %" }
            ?: "Downloading the cut-out model (Google Play services)…"
        usesPlayModel && model is ModelState.Unavailable -> (model as ModelState.Unavailable).reason + " The background is kept."
        s.cutoutNote != null -> s.cutoutNote + ". The background is kept."
        s.animated && s.variants.results.isEmpty() && (s.variants.stage != null || s.variants.working != null) -> "Cutting out the clip…"
        else -> "Subject cut out on the phone."
    }
    val busy = s.cutProgress != null || (usesPlayModel && (model is ModelState.Checking || model is ModelState.Downloading))
    val problem = s.removeBg && !busy && ((usesPlayModel && model is ModelState.Unavailable) || s.cutoutNote != null)
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Remove background", style = MaterialTheme.typography.titleSmall)
                Text(
                    note,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Switch(checked = s.removeBg, onCheckedChange = { vm.setRemoveBg(it) }, enabled = !s.saving)
        }
        if (s.removeBg && s.animated) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (m in CutModel.entries) {
                    FilterChip(
                        selected = s.cutModel == m,
                        onClick = { vm.setCutModel(m) },
                        enabled = !s.saving,
                        label = { Text(m.label, maxLines = 1) },
                    )
                }
            }
        }
        // An edit replaces one sticker, so there's nothing to save twice.
        if (s.removeBg && s.edit == null) {
            val both by Prefs.saveBoth.collectAsStateWithLifecycle()
            CardSwitch("Save both", "Two stickers: the cut-out and the normal one.", both, !s.saving, Prefs::setSaveBoth)
        }
        if (!s.removeBg) OutlineSwitch(s.outline, !s.saving, vm::setOutline)
    }
}
