package app.share2stik.ui

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.share2stik.core.Core

/** The app's main job, always under the thumb on the home screen: the three ways to start a sticker. */
@Composable
fun CreateDock(vm: MainViewModel, onPhoto: (Uri) -> Unit) {
    val ctx = LocalContext.current
    val videos = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if (uri != null) vm.openLocal(uri) }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if (uri != null) onPhoto(uri) }
    // A phone on its side has no height to spare: one line, no heading.
    val low = LocalConfiguration.current.screenHeightDp < 480
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = Magpie.Pane) {
        Column(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                .padding(horizontal = Magpie.Edge, vertical = if (low) 8.dp else 14.dp),
        ) {
            if (!low) Text("Make a sticker", Modifier.padding(start = 4.dp, bottom = 10.dp), style = MaterialTheme.typography.titleMedium)
            TileRow {
                ActionTile(Icons.Outlined.ContentPaste, "Paste link", { pasteLink(ctx, vm) }, Modifier.weight(1f), main = true, wide = low)
                ActionTile(Icons.Outlined.VideoLibrary, "Video", { videos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }, Modifier.weight(1f), wide = low)
                ActionTile(Icons.Outlined.AddPhotoAlternate, "Photo + sound", { photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }, Modifier.weight(1f), wide = low)
            }
        }
    }
}

/** What's on the clipboard, as text. Android tells the user it was read, so only call this on a tap. */
fun clipboardText(ctx: Context): String {
    val clip = runCatching { ctx.getSystemService(ClipboardManager::class.java)?.primaryClip }.getOrNull()
    return clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty().trim()
}

/** Why [text] can't start a sticker, or null when it holds a link. */
internal fun pasteProblem(text: String, hasLink: (String) -> Boolean): String? = when {
    text.isBlank() -> "Nothing copied yet. Copy a reel or YouTube link first."
    !hasLink(text) -> "There's no video link in what you copied. Copy a reel or YouTube link, then try again."
    else -> null
}

private fun pasteLink(ctx: Context, vm: MainViewModel) {
    val text = clipboardText(ctx)
    val problem = pasteProblem(text) { t -> runCatching { Core.extractLink(t) }.getOrNull() != null }
    if (problem != null) vm.say(problem) else vm.openSharedText(text)
}
