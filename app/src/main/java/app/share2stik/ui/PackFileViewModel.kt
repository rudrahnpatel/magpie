package app.share2stik.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.OsConstants
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.share2stik.Paths
import app.share2stik.core.PackFileCore
import app.share2stik.ui.PackFileLogic.sameBytes
import app.share2stik.wa.StickerContentProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Sharing a pack, backing up all of them, and opening such files. One operation at a time; the
 * file work happens in the Rust core, off the main thread, in a folder of its own under
 * cache/jobs (so leftovers of a killed app are swept with the other jobs).
 */
class PackFileViewModel(app: Application) : AndroidViewModel(app) {
    sealed interface State {
        data object Idle : State
        data class Busy(val title: String, val progress: Float? = null) : State
        /** An opened file waiting for Import or Cancel; nothing is in the store yet. */
        data class Preview(
            val opened: PackFileCore.Opened,
            val dir: File,
            val selected: Set<Int>,
            val replace: Boolean = false,
            val importing: Boolean = false,
            val error: String? = null,
        ) : State
        data class Notice(val title: String, val text: String) : State
    }

    private val ctx get() = getApplication<Application>()
    private val root get() = Paths.storeRoot(ctx).absolutePath

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    private val _shares = Channel<File>(Channel.BUFFERED)
    /** Finished pack files to hand to the share sheet. */
    val shares = _shares.receiveAsFlow()
    private val _imported = Channel<String>(Channel.BUFFERED)
    /** The store changed; the text says how. */
    val imported = _imported.receiveAsFlow()

    private var job: Job? = null
    @Volatile private var token = 0L

    // ---------- Export ----------

    fun sharePack(pack: String, name: String) = run("Packing “$name”…") { dir, token ->
        val tmp = File(dir, "pack")
        PackFileCore.exportPack(root, pack, tmp, token)
        // Rename over an earlier share of the same pack: an app still reading that one keeps it.
        val out = File(Paths.sharedDir(ctx), PackFileLogic.fileName(name, PackFileCore.info.ext))
        if (!tmp.renameTo(out)) tmp.copyTo(out, overwrite = true)
        _shares.send(out)
        State.Idle
    }

    private val _sizes = MutableStateFlow<PackFileCore.BackupSizes?>(null)
    /** What a backup would take, for the question before it; null while counting. */
    val sizes: StateFlow<PackFileCore.BackupSizes?> = _sizes

    fun loadSizes() {
        _sizes.value = null
        viewModelScope.launch {
            // Unreadable: the backup itself will say why.
            _sizes.value = withContext(Dispatchers.IO) { runCatching { PackFileCore.backupSizes(root) }.getOrDefault(PackFileCore.BackupSizes(0, 0, 0, 0)) }
        }
    }

    /** Writes the backup in the cache first, so [uri] is only touched by a finished, checked file. */
    fun backup(uri: Uri, projects: Boolean) = run("Backing up your packs…") { dir, token ->
        var touched = false
        try {
            val tmp = File(dir, "backup")
            val r = PackFileCore.backup(root, tmp, projects, token)
            touched = true
            val checked = save(tmp, uri)
            State.Notice(
                "Backup saved",
                buildString {
                    append("${PackFileLogic.count(r.packs, "pack")}, ${PackFileLogic.count(r.stickers, "sticker")}, ${PackFileLogic.size(r.bytes)}. ")
                    append(if (checked) "Read back and checked." else "It couldn't be read back from there to check it, so look at the file before you rely on it.")
                    PackFileLogic.backupEditNote(r)?.let { append("\n\n$it") }
                    if (r.warnings.isNotEmpty()) append("\n\nNot everything could be included:\n" + r.warnings.joinToString("\n") { "• $it" })
                },
            )
        } catch (e: Throwable) {
            // Don't leave half a backup around, but never delete an older one we didn't write to.
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching {
                    val size = ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1
                    if (touched || size == 0L) DocumentsContract.deleteDocument(ctx.contentResolver, uri)
                }
            }
            throw e
        }
    }

    /** True when the saved copy was read back and is identical. */
    private suspend fun save(from: File, uri: Uri): Boolean {
        val cr = ctx.contentResolver
        _state.update { if (it is State.Busy) State.Busy("Saving the backup…", 0f) else it }
        val out = runCatching { cr.openOutputStream(uri, "wt") }.getOrNull() ?: cr.openOutputStream(uri, "w")
            ?: throw IOException("That place can't be written to.")
        val len = from.length()
        fun show(n: Long) = _state.update { if (it is State.Busy) it.copy(progress = n.toFloat() / len) else it }
        try {
            from.inputStream().use { i -> out.use { o -> copy(i, o) { n -> show(n); true } } }
        } catch (e: IOException) {
            if ((e.cause as? ErrnoException)?.errno == OsConstants.ENOSPC) throw IOException("There isn't enough free space in that place: the backup takes ${PackFileLogic.size(len)}.", e)
            throw e
        }
        _state.update { if (it is State.Busy) State.Busy("Checking the saved backup…", 0f) else it }
        return runInterruptible(Dispatchers.IO) {
            val back = runCatching { cr.openInputStream(uri) }.getOrNull() ?: return@runInterruptible false
            val same = back.use { b -> from.inputStream().use { a -> sameBytes(a, b, ::show) } }
            if (!same) throw IOException("The saved file doesn't match the backup. Try another place.")
            true
        }
    }

    // ---------- Import ----------

    /** Takes intents that carry a file which may be ours. False = not for this class. */
    fun handle(intent: Intent?): Boolean {
        val uri = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> if (PackFileLogic.maybePackFile(intent.type)) streamOf(intent) else null
            else -> null
        } ?: return false
        // Don't re-handle the same file after rotation / process restore.
        intent!!.action = Intent.ACTION_MAIN
        // Another app picked this link. Only content:// ones carry that app's own permission.
        if (uri.scheme == "content") open(uri)
        return true
    }

    private fun streamOf(intent: Intent): Uri? = runCatching {
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
    }.getOrNull()

    /** Copies the file in (the permission to read it doesn't last), checks it, shows the preview. */
    fun open(uri: Uri) = run("Checking the file…", keepDir = true) { dir, token ->
        val file = File(dir, "in")
        // Only a hint: the sender can say anything, or nothing. The real size is counted below.
        val said = runCatching { ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: -1
        val input = runInterruptible(Dispatchers.IO) { ctx.contentResolver.openInputStream(uri) } ?: throw IOException("The file can't be read.")
        input.buffered().use { i ->
            // Tells most other files apart at once, instead of after copying a whole film.
            val zip = runInterruptible(Dispatchers.IO) { i.mark(4); PackFileLogic.startsLikeZip(ByteArray(4) { i.read().toByte() }).also { i.reset() } }
            if (!zip) throw PackFileCore.Refused(PackFileCore.FailKind.NOT_OURS, "This is some other kind of file.")
            val need = PackFileLogic.spaceToOpen(said)
            if (dir.usableSpace < need + MIN_FREE) throw IOException("Not enough free space on the phone: opening this file needs about ${PackFileLogic.size(need + MIN_FREE)}.")
            file.outputStream().use { o ->
                // The start holds the list of packs: enough to turn away other files, and to know how big this one can be.
                val head = PackFileCore.info.headBytes
                copy(i, o) { n -> n < head }
                val max = PackFileCore.sizeLimit(file)
                copy(i, o, file.length()) { n ->
                    if (dir.usableSpace < MIN_FREE) throw IOException("Not enough free space on the phone.")
                    if (n > max) throw PackFileCore.Refused(PackFileCore.FailKind.DAMAGED, "The file is bigger than any sticker backup can be.")
                    if (said > 0) _state.update { if (it is State.Busy) it.copy(progress = (n.toFloat() / said).coerceAtMost(1f)) else it }
                    true
                }
            }
        }
        _state.update { if (it is State.Busy) it.copy(progress = null) else it }
        val opened = PackFileLogic.clean(PackFileCore.open(root, file, File(dir, STAGING), token))
        file.delete()
        State.Preview(opened, dir, opened.packs.mapTo(mutableSetOf()) { it.index })
    }

    private fun preview(f: (State.Preview) -> State.Preview) = _state.update { if (it is State.Preview && !it.importing) f(it) else it }
    fun toggle(index: Int) = preview { it.copy(selected = if (index in it.selected) it.selected - index else it.selected + index, error = null) }
    fun setReplace(on: Boolean) = preview { it.copy(replace = on, error = null) }

    fun import() {
        val p = _state.value as? State.Preview ?: return
        if (p.importing) return
        _state.value = p.copy(importing = true, error = null)
        viewModelScope.launch {
            // Quick (renames) and all or nothing: no cancel in the middle.
            val r = withContext(NonCancellable + Dispatchers.IO) { runCatching { PackFileCore.commit(root, File(p.dir, STAGING), p.opened, p.selected, p.replace) } }
            r.onSuccess {
                ctx.contentResolver.notifyChange(StickerContentProvider.METADATA_URI, null)
                _imported.send(PackFileLogic.doneMessage(p.opened, it))
                _state.value = State.Idle
                withContext(Dispatchers.IO) { p.dir.deleteRecursively() }
            }.onFailure { e -> _state.value = p.copy(importing = false, error = e.message ?: "The import failed.") }
        }
    }

    // ---------- Shared plumbing ----------

    /** Cancel button, Back, or OK on a notice. */
    fun close() {
        val s = _state.value
        if (s is State.Preview && s.importing) return
        if (s is State.Busy) {
            job?.cancel()
            PackFileCore.cancel(token)
        }
        _state.value = State.Idle
        if (s is State.Preview) viewModelScope.launch(Dispatchers.IO) { s.dir.deleteRecursively() }
    }

    private fun run(title: String, keepDir: Boolean = false, work: suspend (dir: File, token: Long) -> State) {
        val now = _state.value
        if (now is State.Busy || (now is State.Preview && now.importing)) return
        close()
        val token = System.nanoTime().also { this.token = it }
        _state.value = State.Busy(title)
        job = viewModelScope.launch {
            val dir = File(Paths.jobsDir(ctx), "packfile_$token")
            val poll = launch {
                while (isActive) {
                    delay(150)
                    val p = PackFileCore.progress(token)
                    if (p != null) _state.update { if (it is State.Busy) it.copy(progress = p) else it }
                }
            }
            var kept = false
            try {
                val next = withContext(Dispatchers.IO) { dir.mkdirs(); work(dir, token) }
                poll.cancel()
                kept = keepDir
                _state.value = next
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // After a cancel the screen may already belong to the next operation.
                if (isActive) _state.value = notice(e)
            } finally {
                poll.cancel()
                if (!kept) withContext(NonCancellable + Dispatchers.IO) { dir.deleteRecursively() }
            }
        }
    }

    private fun notice(e: Exception): State {
        val text = e.message ?: "Something went wrong."
        return when ((e as? PackFileCore.Refused)?.kind) {
            PackFileCore.FailKind.NOT_OURS -> State.Notice("Not a sticker pack", "$text Sticker pack files usually end in .${PackFileCore.info.ext}.")
            PackFileCore.FailKind.NEWER -> State.Notice("Update needed", text)
            PackFileCore.FailKind.DAMAGED -> State.Notice("Can't open this file", "$text Ask for it again, or try another copy. Nothing was changed.")
            PackFileCore.FailKind.CANCELLED -> State.Idle
            else -> State.Notice("That didn't work", if (e is SecurityException) "The app that sent this file doesn't let it be read. Save it to your phone, then tap Import." else text)
        }
    }

    /** Copies until the end, or until [onBytes] says false; it sees the running total and may throw. */
    private suspend fun copy(i: InputStream, o: OutputStream, from: Long = 0, onBytes: (Long) -> Boolean) = runInterruptible(Dispatchers.IO) {
        val buf = ByteArray(256 * 1024)
        var n = from
        while (true) {
            if (Thread.interrupted()) throw InterruptedException()
            val r = i.read(buf)
            if (r < 0) break
            o.write(buf, 0, r)
            n += r
            if (!onBytes(n)) break
        }
        o.flush()
    }

    override fun onCleared() {
        PackFileCore.cancel(token)
        (_state.value as? State.Preview)?.takeIf { !it.importing }?.dir?.deleteRecursively()
    }

    private companion object {
        const val STAGING = "staging"
        const val MIN_FREE = 32L * 1024 * 1024
    }
}
