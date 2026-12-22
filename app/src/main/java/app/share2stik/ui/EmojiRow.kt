package app.share2stik.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** What the core gives a sticker without emoji. Nobody searches for it, so it counts as "none picked". */
const val NO_EMOJI = "🔊"
const val EMOJI_MAX = 3

private val COMMON = listOf("😂", "😭", "😡", "🤣", "😆", "🥲", "😱", "🤔", "🙄", "😎", "😏", "😴", "🥳", "🫠", "💀", "🔥", "❤️", "💔", "👍", "👎", "🙏", "👋", "🤦", "🤷")

/** The emoji a sticker really has: without the default and the mark of a copy. */
fun pickedEmojis(stored: List<String>): List<String> = stored.filter { it != NO_EMOJI && it != "🔁" }

/** Takes [e] out, or adds it while there's room. */
fun toggleEmoji(picked: List<String>, e: String): List<String> = when {
    e in picked -> picked - e
    picked.size < EMOJI_MAX -> picked + e
    else -> picked
}

/** Up to 3 emoji, by tapping; the plus takes any other one from the keyboard. */
@Composable
fun EmojiPick(picked: List<String>, enabled: Boolean, onPick: (List<String>) -> Unit) {
    var typing by rememberSaveable { mutableStateOf(false) }
    var text by rememberSaveable { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column {
            Text("Emoji", style = MaterialTheme.typography.titleSmall)
            Quiet("Pick up to $EMOJI_MAX. Search for one in WhatsApp's stickers to find this one.")
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            EmojiChip(typing, enabled, { typing = it }) { Icon(Icons.Outlined.Add, "Another emoji", Modifier.size(22.dp)) }
            // Typed ones come first; the common ones keep their places, so nothing jumps under a finger.
            (picked.filter { it !in COMMON } + COMMON).forEach { e ->
                val on = e in picked
                EmojiChip(on, enabled && (on || picked.size < EMOJI_MAX), { onPick(toggleEmoji(picked, e)) }) { Text(e, style = MaterialTheme.typography.titleLarge) }
            }
        }
        if (typing) OutlinedTextField(
            text,
            { t ->
                val new = parseEmojis(t.take(60)).filter { it !in picked }
                // An emoji becomes a chip at once; anything else stays, to be seen and removed.
                if (new.isNotEmpty() && picked.size < EMOJI_MAX) { onPick((picked + new).take(EMOJI_MAX)); text = ""; typing = false } else text = t.take(60)
            },
            Modifier.fillMaxWidth(), enabled = enabled, singleLine = true, label = { Text("Type an emoji") },
            supportingText = if (picked.size >= EMOJI_MAX) ({ Text("Three is the most. Tap one off first.") }) else null,
        )
    }
}

@Composable
private fun EmojiChip(on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit, content: @Composable () -> Unit) {
    val c = MaterialTheme.colorScheme
    Box(
        Modifier.size(Magpie.Touch).clip(MaterialTheme.shapes.small).background(if (on) c.primaryContainer else c.surfaceContainerHigh)
            .toggleable(on, enabled = enabled, role = Role.Checkbox, onValueChange = onChange).alpha(if (enabled) 1f else 0.4f),
        contentAlignment = Alignment.Center,
    ) { content() }
}
