package app.share2stik.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.share2stik.wa.WhatsApp

/**
 * Returns a function that sends a pack to WhatsApp (add or update: same intent) and shows
 * WhatsApp's answer. WhatsApp returns a `validation_error` extra when it rejects a pack, which is
 * the only on-device diagnostic we get, so it is shown as is.
 */
@Composable
fun rememberAddToWhatsApp(vm: MainViewModel): (packId: String, name: String) -> Unit {
    val ctx = LocalContext.current
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<Pair<String, String>?>(null) }
    var offerStore by remember { mutableStateOf(false) }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val id = pending
        pending = null
        if (res.resultCode == Activity.RESULT_OK) {
            if (id != null) vm.markAdded(id)
            vm.say("Sent to WhatsApp. Hold a sticker there and choose Add to favourites.")
        } else {
            val err = res.data?.getStringExtra("validation_error")
            when {
                err != null -> dialog = "WhatsApp rejected the pack" to err
                res.data == null -> {
                    offerStore = true
                    dialog = "Pack not added" to
                        "If you didn't cancel it yourself, WhatsApp may be out of date. Sticker sounds need WhatsApp ${WhatsApp.MIN_VERSION_FOR_SOUNDS} or newer."
                }
            }
        }
    }

    dialog?.let { (title, body) ->
        AlertDialog(
            onDismissRequest = { dialog = null; offerStore = false },
            title = { Text(title) },
            text = { Text(body) },
            confirmButton = { TextButton(onClick = { dialog = null; offerStore = false }) { Text("OK") } },
            dismissButton = if (offerStore) {
                {
                    TextButton(onClick = {
                        dialog = null
                        offerStore = false
                        runCatching {
                            ctx.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=${WhatsApp.CONSUMER}"))
                            )
                        }
                    }) { Text("Update WhatsApp") }
                }
            } else null,
        )
    }

    return { packId, name ->
        val intent = WhatsApp.addPackLaunchIntent(ctx, packId, name)
        if (intent == null) {
            vm.say("WhatsApp isn't installed.")
        } else {
            if (WhatsApp.tooOldForSounds(WhatsApp.versionName(ctx))) {
                vm.say("Your WhatsApp is older than ${WhatsApp.MIN_VERSION_FOR_SOUNDS}: stickers will be added without sound.")
            }
            pending = packId
            try {
                launcher.launch(intent)
            } catch (e: ActivityNotFoundException) {
                pending = null
                vm.say("This WhatsApp can't add sticker packs. Update WhatsApp and try again.")
            }
        }
    }
}
