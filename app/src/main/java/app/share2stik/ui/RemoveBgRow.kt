package app.share2stik.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.CropSquare
import androidx.compose.material.icons.outlined.FilterNone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.share2stik.Prefs
import app.share2stik.media.BackgroundRemover
import app.share2stik.media.BackgroundRemover.ModelState
import app.share2stik.media.CutModel
import kotlin.math.roundToInt

/**
 * What surrounds the subject: "Remove background", and Outline or, with it on, Save both. Animated: each frame of the clip is cut out
 * once (cached), with a Person (fast) / Any subject choice; Still: the chosen frame.
 * See .notes/remove_background.md.
 */
@Composable
fun LookTiles(s: Editor.Ready, vm: MainViewModel) {
    val model by BackgroundRemover.state.collectAsStateWithLifecycle()
    // The Play services model matters for stills and for "Any subject"; "Person" is bundled.
    val usesPlayModel = !s.animated || s.cutModel == CutModel.ANY
    val note: String = when {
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
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TileRow {
            ToggleTile(Icons.Outlined.ContentCut, "Remove background", "Cuts out the subject", s.removeBg, !s.saving, vm::setRemoveBg, Modifier.weight(1f))
            if (!s.removeBg) ToggleTile(Icons.Outlined.CropSquare, "Outline", "White border", s.outline, !s.saving, vm::setOutline, Modifier.weight(1f))
            // An edit replaces one sticker, so there's nothing to save twice.
            else if (s.edit == null) {
                val both by Prefs.saveBoth.collectAsStateWithLifecycle()
                ToggleTile(Icons.Outlined.FilterNone, "Save both", "Makes 2 stickers", both, !s.saving, Prefs::setSaveBoth, Modifier.weight(1f))
            }
        }
        if (s.removeBg) {
            Quiet(note, error = problem)
            if (s.animated) Segments(CutModel.entries.map { it to it.label }, s.cutModel, vm::setCutModel, enabled = { !s.saving })
        }
    }
}
