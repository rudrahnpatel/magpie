package app.share2stik.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import app.share2stik.media.Caption

/** The words on the sticker. [preview]: the sticker with them, where the screen doesn't show it right above. */
@Composable
fun CaptionPick(caption: Caption, enabled: Boolean, onChange: (Caption) -> Unit, preview: Bitmap? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (preview != null) Image(
                remember(preview) { preview.asImageBitmap() }, "Sticker preview",
                Modifier.size(72.dp).clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainerHighest).padding(4.dp),
            )
            Text("Text on the sticker", style = MaterialTheme.typography.titleSmall)
        }
        Line("Top text", caption.top, enabled, ImeAction.Next) { onChange(caption.copy(top = it)) }
        Line("Bottom text", caption.bottom, enabled, ImeAction.Done) { onChange(caption.copy(bottom = it)) }
    }
}

@Composable
private fun Line(label: String, value: String, enabled: Boolean, action: ImeAction, onChange: (String) -> Unit) = OutlinedTextField(
    value, { onChange(Caption.typed(it)) }, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true, label = { Text(label) },
    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = action),
)
