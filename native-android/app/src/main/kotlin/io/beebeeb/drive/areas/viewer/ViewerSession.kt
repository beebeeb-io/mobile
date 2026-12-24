package io.beebeeb.drive.areas.viewer

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.MediaInfo
import io.beebeeb.drive.core.PreviewContent
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.mutationWords
import io.beebeeb.drive.kit.protectedDialog
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.drive.kit.words
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

/** State and actions of one open viewer: entries, loaded media, originals, menu actions and overlays. */
class ViewerSession(
    private val context: Context,
    private val services: Services,
    private val router: Router,
    private val scope: CoroutineScope,
    private val snack: ViewerSnackState,
    private val items: List<FileID>,
    private val start: FileID,
) {
    var entries by mutableStateOf<List<FileItem>>(emptyList())
    var current by mutableIntStateOf(0)
    var loading by mutableStateOf(true)
    var failure by mutableStateOf<String?>(null)
    var entryAttempt by mutableIntStateOf(0)
    var contentTick by mutableIntStateOf(0)
    val trashed = mutableSetOf<FileID>()

    val contents = mutableStateMapOf<FileID, PreviewContent>()
    val infos = mutableStateMapOf<FileID, MediaInfo>()
    val errors = mutableStateMapOf<FileID, String>()
    val rawJpegs = mutableStateMapOf<FileID, RawFound>()
    val originals = mutableStateMapOf<FileID, PreviewContent>()
    val showingOriginal = mutableStateMapOf<FileID, Boolean>()
    val originalBusy = mutableStateMapOf<FileID, Boolean>()
    private val originalJobs = mutableMapOf<FileID, Job>()

    var detailsFor by mutableStateOf<FileID?>(null)
    var renameFor by mutableStateOf<FileID?>(null)
    var moveFor by mutableStateOf<FileID?>(null)
    var protectedFor by mutableStateOf<FileItem?>(null)
    var phoneMenuFor by mutableStateOf<FileID?>(null)

    private suspend fun loadItem(id: FileID): FileItem? = try {
        services.files.unlocking(id) { services.files.item(id) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        null
    }

    fun protectedText(item: FileItem): String = context.getString(
        R.string.actions_protected_text,
        context.getString(if (item.managedBy == "mail_backup") R.string.actions_protected_mail else R.string.actions_protected_service),
    )

    fun refuse(target: FileItem, mutation: String): Boolean {
        val words = mutationWords(target, mutation, protectedText(target)) ?: return false
        if (protectedDialog(target)) protectedFor = target else snack.show(words)
        return true
    }

    suspend fun loadEntries() {
        loading = true
        failure = null
        try {
            val loaded = coroutineScope { items.map { async { loadItem(it) } }.awaitAll() }.filterNotNull()
            if (loaded.isEmpty()) {
                failure = context.getString(R.string.viewer_could_not_load)
            } else {
                val at = loaded.indexOfFirst { it.id == start }.let { if (it < 0) 0 else it }
                entries = loaded
                current = at
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failure = e.words
        }
        loading = false
    }

    suspend fun loadContent(id: FileID, item: FileItem) {
        if (contents.containsKey(id) || errors.containsKey(id)) return
        try {
            val content = services.files.unlocking(id) { services.preview.open(id) }
            val info = try {
                services.preview.mediaInfo(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                null
            }
            if (item.kind == FileKind.Raw) {
                val bytes = contentBytes(content)
                rawJpegs[id] = withContext(Dispatchers.IO) {
                    if (bytes != null) RawJpeg.find(bytes) else RawFound(null, 0, 0)
                }
            }
            contents[id] = content
            if (info != null) infos[id] = info
            // Pages away from the one on screen go: memory stays small and their readable copies are closed.
            val near = entries.indices.filter { kotlin.math.abs(it - current) <= 1 }.map { entries[it].id }.toSet() + id
            (contents.keys + originals.keys).toSet().filter { it !in near }.forEach {
                contents.remove(it)
                originals.remove(it)
                showingOriginal.remove(it)
                rawJpegs.remove(it)
                runCatching { services.preview.close(it) }
            }
            rawJpegs.keys.filter { it !in near && it != id }.forEach { rawJpegs.remove(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            errors[id] = e.words ?: context.getString(R.string.viewer_could_not_load)
        }
    }

    fun dispose() {
        originalJobs.values.toList().forEach { it.cancel() }
        originalJobs.clear()
        (contents.keys + originals.keys).toSet().forEach { runCatching { services.preview.close(it) } }
    }

    private suspend fun fetchOriginal(id: FileID): PreviewContent {
        originals[id]?.let { return it }
        originalBusy[id] = true
        coroutineContext[Job]?.let { originalJobs[id] = it }
        try {
            val content = services.preview.openOriginal(id)
            originals[id] = content
            return content
        } finally {
            originalBusy.remove(id)
            originalJobs.remove(id)
        }
    }

    fun requestOriginal(id: FileID) {
        showingOriginal[id] = true
        if (originals.containsKey(id) || originalBusy[id] == true) return
        scope.launch {
            try {
                fetchOriginal(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                showingOriginal[id] = false
                snack.show(listOfNotNull(context.getString(R.string.viewer_could_not_get_original), e.words).joinToString(" "))
            }
        }
    }

    fun cancelOriginal(id: FileID) {
        originalJobs[id]?.cancel()
        originalJobs.remove(id)
        originalBusy.remove(id)
        showingOriginal[id] = false
        runCatching { services.preview.close(id) }
    }

    fun reloadEntry(id: FileID) {
        scope.launch {
            val fresh = loadItem(id)
            if (fresh != null) entries = entries.map { if (it.id == id) fresh else it }
        }
    }

    fun keepOnPhone(item: FileItem) {
        scope.launch {
            try {
                services.files.setOffline(item.id, true)
                val fresh = loadItem(item.id)
                if (fresh != null) entries = entries.map { if (it.id == item.id) fresh else it }
                snack.show(context.getString(R.string.viewer_keeping))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                snack.show(listOfNotNull(context.getString(R.string.viewer_could_not_keep), e.words).joinToString(" "))
            }
        }
    }

    fun removeFromPhone(item: FileItem) {
        originals.remove(item.id)
        showingOriginal.remove(item.id)
        scope.launch {
            try {
                services.files.setOffline(item.id, false)
                runCatching { services.preview.close(item.id) }
                contents.remove(item.id)
                errors.remove(item.id)
                contentTick += 1
                val fresh = loadItem(item.id)
                if (fresh != null) entries = entries.map { if (it.id == item.id) fresh else it }
                snack.show(context.getString(R.string.viewer_removed_phone))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                snack.show(listOfNotNull(context.getString(R.string.viewer_could_not_remove), e.words).joinToString(" "))
            }
        }
    }

    fun restoreItem(item: FileItem, at: Int) {
        scope.launch {
            try {
                services.files.restore(listOf(item.id))
                trashed -= item.id
                contents.remove(item.id)
                errors.remove(item.id)
                contentTick += 1
                val fresh = loadItem(item.id) ?: item
                val list = entries.toMutableList()
                list.add(at.coerceIn(0, list.size), fresh)
                entries = list
                current = at.coerceIn(0, list.lastIndex)
                snack.show(context.getString(R.string.viewer_restored))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                snack.show(listOfNotNull(context.getString(R.string.viewer_could_not_restore), e.words).joinToString(" "))
            }
        }
    }

    fun trashItem(item: FileItem) {
        val at = entries.indexOfFirst { it.id == item.id }
        if (at < 0) return
        scope.launch {
            try {
                services.files.trash(listOf(item.id))
                trashed += item.id
                val remaining = entries.filterNot { it.id == item.id }
                if (remaining.isEmpty()) {
                    entries = emptyList()
                    router.toast(context.getString(R.string.viewer_moved_trash), undo = {
                        trashed -= item.id
                        CoroutineScope(Dispatchers.Main.immediate).launch {
                            try {
                                services.files.restore(listOf(item.id))
                                router.present(Route.Preview(items = items.filterNot { it in trashed }, start = item.id))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                router.toast(context.getString(R.string.viewer_could_not_restore))
                            }
                        }
                    })
                } else {
                    entries = remaining
                    current = current.coerceAtMost(remaining.lastIndex)
                    snack.show(
                        text = context.getString(R.string.viewer_moved_trash),
                        action = context.getString(R.string.viewer_undo),
                        long = true,
                        onAction = { restoreItem(item, at) },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                snack.show(listOfNotNull(context.getString(R.string.viewer_could_not_trash), e.words).joinToString(" "))
            }
        }
    }

    fun saveToPhone(item: FileItem) {
        val id = item.id
        scope.launch {
            var copy: File? = null
            try {
                val content = if (item.kind == FileKind.Video) {
                    showingOriginal[id] = true
                    try {
                        PreviewContent.File(
                            services.files.exportCopy(listOf(id), false).first().also { copy = it },
                        )
                    } finally {
                        showingOriginal[id] = false
                    }
                } else {
                    originals[id] ?: run {
                        showingOriginal[id] = true
                        try {
                            fetchOriginal(id)
                        } finally {
                            showingOriginal[id] = false
                        }
                    }
                }
                SaveToPhone.save(context, item, content)
                snack.show(context.getString(R.string.viewer_saved_phone))
            } catch (e: CancellationException) {
                throw e
            } catch (e: SaveToPhone.Unsupported) {
                snack.show(context.getString(R.string.viewer_cant_save))
            } catch (e: Throwable) {
                snack.show(listOfNotNull(context.getString(R.string.viewer_could_not_save), e.words).joinToString(" "))
            } finally {
                copy?.let { runCatching { services.files.discardCopies(listOf(it)) } }
            }
        }
    }

    fun openOther(item: FileItem) {
        scope.launch {
            try {
                val copy = services.files.exportCopy(listOf(item.id), false).firstOrNull()
                    ?: throw IllegalStateException("No export")
                if (!openWith(context, copy, mimeOf(copy.name))) {
                    snack.show(context.getString(R.string.viewer_could_not_open_other))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                snack.show(listOfNotNull(context.getString(R.string.viewer_could_not_open_other), e.words).joinToString(" "))
            }
        }
    }

    fun duplicate(id: FileID) {
        scope.launch {
            try {
                services.files.duplicate(id)
                snack.show(context.getString(R.string.viewer_duplicated))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                snack.show(listOfNotNull(context.getString(R.string.viewer_could_not_duplicate), e.words).joinToString(" "))
            }
        }
    }

    fun move(id: FileID, folderId: FileID?, folderName: String) {
        scope.launch {
            try {
                services.files.move(listOf(id), folderId)
                snack.show(context.getString(R.string.viewer_moved_to, folderName))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                snack.show(listOfNotNull(context.getString(R.string.viewer_could_not_move), e.words).joinToString(" "))
            }
        }
    }
}
