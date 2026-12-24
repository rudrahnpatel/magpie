package app.share2stik.ui

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private val photoVm: PhotoSoundViewModel by viewModels()
    private val packFiles: PackFileViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        // The app is always dark, whatever the phone's theme: light bar icons.
        val dark = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(dark, dark)
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handle(intent)
        setContent {
            MagpieTheme {
                // A link that turned out to be a photo post (no video): Photo + sound takes it from here.
                LaunchedEffect(Unit) { vm.photoPosts.collect { photoVm.openPost(it) } }
                LaunchedEffect(Unit) { packFiles.imported.collect { vm.refresh(); vm.say(it) } }
                val packFile by packFiles.state.collectAsStateWithLifecycle()
                val editor by vm.editor.collectAsStateWithLifecycle()
                val photo by photoVm.state.collectAsStateWithLifecycle()
                val section by vm.sectionPicker.request.collectAsStateWithLifecycle()
                val log by vm.log.collectAsStateWithLifecycle()
                var settings by rememberSaveable { mutableStateOf(false) }
                var openPack by rememberSaveable { mutableStateOf<String?>(null) }
                // The packs on the arrange screen, in its order; it opens over home.
                var arranged by rememberSaveable { mutableStateOf(emptyList<String>()) }
                val packs by vm.packs.collectAsStateWithLifecycle()
                val home = editor is Editor.Closed && photo == null
                // Keeps the scroll positions of home and a pack while an editor covers them.
                val kept = rememberSaveableStateHolder()
                BackHandler(enabled = settings) { settings = false }
                BackHandler(enabled = !settings && home && openPack != null) { openPack = null }
                BackHandler(enabled = !settings && editor !is Editor.Closed) { vm.back() }
                BackHandler(enabled = !settings && photo != null) { if (photo?.post?.editing != null) photoVm.doneEditing() else photoVm.close() }
                when {
                    packFile is PackFileViewModel.State.Preview -> PackFileScreen(packFiles, packFile as PackFileViewModel.State.Preview)
                    settings -> SettingsScreen(vm, onBack = { settings = false })
                    photo != null -> PhotoSoundScreen(photoVm, vm, photo!!)
                    editor is Editor.Closed -> {
                        val pack = packs.firstOrNull { it.pack.identifier == openPack }
                        val together = arranged.mapNotNull { id -> packs.firstOrNull { it.pack.identifier == id } }
                        if (together.size > 1) kept.SaveableStateProvider("arrange") {
                            ArrangeScreen(vm, together, packs, onAdd = { arranged = arranged + it }, onClose = { arranged = emptyList(); kept.removeState("arrange") })
                        } else kept.SaveableStateProvider(pack?.pack?.identifier ?: "home") {
                            if (pack != null) PackScreen(vm, pack, onBack = { openPack = null }, onEditPhoto = photoVm::openEdit)
                            else LibraryScreen(vm, onSettings = { settings = true }, onOpenPack = { openPack = it }, onArrange = { arranged = it }, onPhoto = ::openPhoto, onEditPhoto = photoVm::openEdit)
                        }
                    }
                    section != null -> SectionPickerScreen(section!!, log, onClose = { vm.cancel() })
                    else -> EditorScreen(vm, editor, onSettings = { settings = true })
                }
                UpdatePrompt()
                PackFileOverlay(packFiles)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Packs may have been added/removed in WhatsApp meanwhile.
        vm.refresh()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        if (packFiles.handle(intent)) return
        if (intent?.action != Intent.ACTION_SEND) return
        val type = intent.type.orEmpty()
        when {
            type.startsWith("image/") -> streamOf(intent)?.let(::openPhoto)
            type.startsWith("video/") -> {
                val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) { photoVm.close(); vm.openLocal(uri) }
            }
            else -> {
                val text = listOfNotNull(
                    intent.getStringExtra(Intent.EXTRA_TEXT),
                    intent.getStringExtra(Intent.EXTRA_SUBJECT),
                ).joinToString(" ")
                if (text.isNotBlank()) { photoVm.close(); vm.openSharedText(text) }
            }
        }
        // Don't re-handle the same share after rotation / process restore.
        intent.action = Intent.ACTION_MAIN
    }

    /** Photo + sound: one flow at a time, so an open video editor closes. */
    private fun openPhoto(uri: Uri) {
        vm.cancel()
        photoVm.open(uri)
    }

    private fun streamOf(intent: Intent): Uri? = if (Build.VERSION.SDK_INT >= 33) {
        intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
    } else {
        @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
    }
}
