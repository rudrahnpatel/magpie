package app.share2stik.ui

import android.animation.ValueAnimator
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.MediaPlayer
import android.os.Build
import android.util.LruCache
import android.widget.ImageView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Wallpaper
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.share2stik.core.Core
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** The narrowest tile whose foot still holds the length and two 48 dp buttons, at large text too. */
internal val TILE = 152.dp

/**
 * A sticker in the library: the picture, and under it a quiet foot with its length and buttons. A tap
 * anywhere on the picture plays; while it does, an animated sticker moves and the tile is ringed.
 */
@Composable
fun StickerTile(entry: Core.PackEntry, s: Core.Sticker, vm: MainViewModel, player: SoundPlayer, actions: StickerActions, modifier: Modifier = Modifier) {
    val p = entry.pack
    val copy = s.variantOf != null
    val playing = player.playingId == s.id
    val c = MaterialTheme.colorScheme
    val shape = if (s.soundFile != null) Magpie.Talking else Magpie.Silent
    Column(
        modifier.clip(shape).background(if (copy) c.surfaceContainerLow else c.surfaceContainerHigh)
            .then(if (playing) Modifier.border(3.dp, c.primary, shape) else Modifier),
    ) {
        StickerPicture(
            vm.imageFile(p.identifier, s.imageFile), p.imageDataVersion, moving = playing && p.animated,
            Modifier.fillMaxWidth().aspectRatio(1f)
                .semantics(mergeDescendants = true) { contentDescription = s.title ?: "Sticker"; if (playing) stateDescription = "Playing" }
                .combinedClickable(
                    onClickLabel = if (s.soundFile == null) "Options" else if (playing) "Stop" else "Play", onLongClickLabel = "Emoji, pack, delete",
                    onClick = {
                        val f = s.soundFile
                        if (f == null) actions.open(entry, s) else vm.soundFile(p.identifier, f)?.let { player.toggle(s.id, it) }
                    },
                    onLongClick = { player.stop(); actions.open(entry, s) },
                )
                .padding(10.dp).alpha(if (copy && !playing) 0.45f else 1f),
        )
        Row(Modifier.fillMaxWidth().heightIn(min = Magpie.Touch).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            val ink = if (playing) c.primary else c.onSurfaceVariant
            if (copy) Text("Copy", style = MaterialTheme.typography.labelSmall, color = ink)
            else if (s.soundFile != null) {
                Icon(if (playing) Icons.Filled.Stop else Icons.Filled.PlayArrow, null, Modifier.size(14.dp), tint = ink)
                Text(
                    String.format(Locale.ROOT, "%.0f s", (s.durationMs / 1000.0).coerceAtLeast(1.0)), Modifier.padding(start = 2.dp),
                    style = MaterialTheme.typography.labelSmall, color = ink, maxLines = 1, softWrap = false,
                )
            }
            Spacer(Modifier.weight(1f))
            if (copy) FootButton(Icons.AutoMirrored.Outlined.HelpOutline, "What is a copy?") { player.stop(); actions.open(entry, s) }
            else {
                if (s.cutout && s.editWay() == EditWay.PROJECT) FootButton(Icons.Outlined.Wallpaper, "Restore background") { player.stop(); actions.flip(entry, s) }
                FootButton(Icons.Outlined.Edit, "Edit sticker") { player.stop(); actions.edit(entry, s) }
            }
        }
    }
}

@Composable
private fun FootButton(icon: ImageVector, label: String, onClick: () -> Unit) =
    IconButton(onClick, Modifier.size(Magpie.Touch)) { Icon(icon, label, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }

/** Decoded pictures, so scrolling back doesn't blink: 24 MB, about 24 stickers. */
private val pictures = object : LruCache<String, ImageBitmap>(24 shl 20) {
    override fun sizeOf(key: String, value: ImageBitmap) = value.asAndroidBitmap().allocationByteCount
}

/** The first frame, and in its place the animation while [moving]. Only a moving one holds a decoder. */
@Composable
fun StickerPicture(file: File, version: Long, moving: Boolean, modifier: Modifier = Modifier) {
    val id = "${file.path}@$version"
    val still by produceState(pictures.get(id), id) {
        value = pictures.get(id) ?: withContext(Dispatchers.IO) {
            runCatching { BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap() }.getOrNull()?.also { pictures.put(id, it) }
        }
    }
    var running by remember(id, moving) { mutableStateOf(false) }
    Box(modifier) {
        if (!running) still?.let { Image(it, null, Modifier.fillMaxSize()) }
        // Before Android 9 there's no decoder for the animation, and with animations turned off in the
        // phone's settings none is wanted: the picture stays, the sound still plays.
        if (moving && Build.VERSION.SDK_INT >= 28 && ValueAnimator.areAnimatorsEnabled()) AnimatedWebp(file, Modifier.fillMaxSize(), onReady = { running = true })
    }
}

/** A small sticker, for files being imported and for headers; with [onPlay] a tap plays it. */
@Composable
fun StickerThumb(
    file: File, version: Long, playing: Boolean = false, animated: Boolean = false, copy: Boolean = false,
    size: Dp = 76.dp, hasSound: Boolean = true, onPlay: (() -> Unit)? = null,
) {
    val c = MaterialTheme.colorScheme
    val shape = if (hasSound) Magpie.Talking else Magpie.Silent
    Box(
        Modifier.size(size).clip(shape).background(c.surfaceContainerHigh).then(if (playing) Modifier.border(3.dp, c.primary, shape) else Modifier)
            .then(if (onPlay != null) Modifier.clickable(onClickLabel = if (playing) "Stop" else "Play the sound", role = Role.Button, onClick = onPlay) else Modifier),
    ) {
        StickerPicture(file, version, playing && animated, Modifier.fillMaxSize().padding(8.dp).alpha(if (copy && !playing) 0.45f else 1f))
        if (copy) Text(
            "Copy",
            Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp).clip(MaterialTheme.shapes.extraSmall).background(c.surface.copy(alpha = 0.8f)).padding(horizontal = 6.dp),
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

/** Plays an animated WebP (API 28+) for as long as it's shown; older phones show its first frame. */
@Composable
fun AnimatedWebp(file: File, modifier: Modifier = Modifier, onReady: () -> Unit = {}) {
    val drawable by produceState<Drawable?>(null, file) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                if (Build.VERSION.SDK_INT >= 28) ImageDecoder.decodeDrawable(ImageDecoder.createSource(file))
                else BitmapDrawable(null, BitmapFactory.decodeFile(file.absolutePath))
            }.getOrNull()
        }
        if (value != null) onReady()
    }
    DisposableEffect(drawable) {
        val d = drawable as? Animatable
        onDispose { d?.stop() }
    }
    AndroidView(
        factory = { c -> ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_CENTER } },
        update = { iv ->
            iv.setImageDrawable(drawable)
            (drawable as? Animatable)?.start()
        },
        modifier = modifier,
    )
}

class SoundPlayer {
    private var mp: MediaPlayer? = null
    var playingId by mutableStateOf<String?>(null)
        private set

    fun toggle(id: String, file: File) {
        val was = playingId
        stop()
        if (was == id) return
        mp = runCatching {
            MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener { stop() }
                prepare()
                start()
            }
        }.getOrNull()
        if (mp != null) playingId = id
    }

    fun stop() {
        mp?.runCatching { stop(); release() }
        mp = null
        playingId = null
    }
}

@Composable
fun rememberSoundPlayer(): SoundPlayer {
    val p = remember { SoundPlayer() }
    DisposableEffect(Unit) { onDispose { p.stop() } }
    return p
}
