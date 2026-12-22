package app.share2stik.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.share2stik.Paths
import app.share2stik.media.JobLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import androidx.compose.runtime.snapshotFlow
import java.io.File

/** Live log of the current job. Re-reads the log at most 4 times a second. */
@Composable
fun LiveLogPanel(log: JobLog, modifier: Modifier = Modifier, height: Dp? = 260.dp) {
    var lines by remember(log) { mutableStateOf(log.snapshot()) }
    LaunchedEffect(log) {
        log.version.collect {
            lines = log.snapshot()
            delay(250) // StateFlow conflates meanwhile: one refresh per 250 ms at most
        }
    }
    LogPanel(lines, { log.text() }, log.title, modifier, height)
}

/**
 * Monospace, scrolling log with its own themed scrollbar, Copy and Share. Follows new lines
 * while scrolled to the bottom; scrolling up stops following until you return to the end.
 *
 * [height] null = fill the panel (give the panel a bounded height).
 */
@Composable
fun LogPanel(lines: List<String>, fullText: () -> String, title: String, modifier: Modifier = Modifier, height: Dp? = 260.dp) {
    val ctx = LocalContext.current
    val state = rememberLazyListState()
    var follow by remember { mutableStateOf(true) }
    // Only a user's scroll changes following: stop when they scroll up, resume at the end.
    LaunchedEffect(state) {
        snapshotFlow { state.isScrollInProgress }.drop(1).collect { moving ->
            if (!moving) follow = !state.canScrollForward
        }
    }
    LaunchedEffect(lines.size) {
        if (follow && lines.isNotEmpty()) state.scrollToItem(lines.size - 1)
    }
    val colors = MaterialTheme.colorScheme
    val mono = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Normal)
    Column(
        modifier.clip(MaterialTheme.shapes.medium).background(colors.surfaceContainerLowest),
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Debug log · ${lines.size} lines",
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { copyText(ctx, fullText()) }) {
                Icon(Icons.Outlined.ContentCopy, "Copy log", Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            }
            IconButton(onClick = { shareText(ctx, fullText(), title) }) {
                Icon(Icons.Outlined.Share, "Share log", Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            }
        }
        LazyColumn(
            state = state,
            modifier = Modifier.fillMaxWidth().then(if (height != null) Modifier.height(height) else Modifier.weight(1f)).thinScrollbar(state, colors.outline),
            contentPadding = PaddingValues(start = 10.dp, end = 14.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            itemsIndexed(lines) { _, l ->
                val err = l.contains(" ytdlp! ") || l.contains(" error ") || l.contains(" update! ") || l.contains("✗")
                Text(
                    l,
                    style = mono,
                    color = if (err) colors.error else colors.onSurface.copy(alpha = 0.85f),
                )
            }
        }
    }
}

/** Slim themed scrollbar for a LazyColumn: ~4 px thumb, quiet colour, no track. */
fun Modifier.thinScrollbar(state: LazyListState, color: Color): Modifier = drawWithContent {
    drawContent()
    val info = state.layoutInfo
    val total = info.totalItemsCount
    val visible = info.visibleItemsInfo
    if (total == 0 || visible.isEmpty() || visible.size >= total) return@drawWithContent
    val frac = visible.size.toFloat() / total
    val thumbH = (size.height * frac).coerceAtLeast(24.dp.toPx())
    val pos = state.firstVisibleItemIndex.toFloat() / (total - visible.size).coerceAtLeast(1)
    val y = (size.height - thumbH) * pos.coerceIn(0f, 1f)
    val w = 4.dp.toPx()
    drawRoundRect(
        color.copy(alpha = if (state.isScrollInProgress) 0.8f else 0.45f),
        topLeft = Offset(size.width - w - 3.dp.toPx(), y),
        size = Size(w, thumbH),
        cornerRadius = CornerRadius(w / 2),
    )
}

fun copyText(ctx: Context, text: String) {
    val cm = ctx.getSystemService(ClipboardManager::class.java)
    cm.setPrimaryClip(ClipData.newPlainText("Magpie log", text))
}

fun shareText(ctx: Context, text: String, title: String) {
    val f = File(Paths.sharedDir(ctx), "magpie-log.txt")
    f.writeText(text)
    shareLogFile(ctx, f, title)
}

fun shareLogFile(ctx: Context, f: File, title: String) {
    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f.let {
        // Saved logs live in files/logs; FileProvider serves cache/shared, so copy there.
        if (it.parentFile == Paths.sharedDir(ctx)) it else it.copyTo(File(Paths.sharedDir(ctx), it.name), overwrite = true)
    })
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "Magpie log: $title")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(send, "Share log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
