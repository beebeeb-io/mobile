package io.beebeeb.drive.areas.save

import android.widget.Toast
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.ConflictChoice
import io.beebeeb.drive.core.UploadItem
import io.beebeeb.drive.core.UploadSource
import io.beebeeb.drive.core.UploadState
import io.beebeeb.drive.live.transfers.UploadStaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.isActive
import uniffi.beebeeb_uniffi.keepBothName

/** The saving itself: name clash, copies on the phone, the upload rows and the sheets after DA-0903 (in [SaveFlow]'s state). */
/** Tapped "Save to <folder>" in DA-0902. */
fun SaveViewModel.save(folder: FileID?, label: String) {
    if (job?.isActive == true) return
    folderId = folder
    folderLabel = label
    dismissed = false
    sourcesOpen = false
    ourIds = mutableSetOf()
    stagedFiles = emptyList()
    initialIds = services.transfers.items.value.map { it.id }.toSet()
    val wanted = unique(items.map { UploadStaging.safeName(it.name) })
    named = items.zip(wanted)
    job = app.scope.launch(Dispatchers.IO) {
        val plan = services.plan.value
        if (plan != null && plan.tooSmallFor(items)) {
            _ui.update { it.copy(phase = SavePhase.StorageFull) }
            return@launch
        }
        _ui.update { it.copy(folderName = label, savedLine = "", clash = null) }
        // Names already used in that folder: show it with Keep both (DA-0409).
        val checked = try {
            items.mapIndexed { i, item -> Triple(item, wanted[i], services.transfers.freeName(wanted[i], folder)) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        val clashing = checked?.firstOrNull { it.second != it.third }
        val targets = apart(checked?.map { it.first to it.third } ?: named)
        if (clashing != null) {
            keepBothNames = targets
            _ui.update { it.copy(phase = SavePhase.Picker, clash = clashing.first.name) }
            return@launch
        }
        beginSaving(targets)
        runSave(targets)
    }
}

/** A second equal name, ignoring capitals, gets " (1)", " (2)" before the extension. */
private fun unique(names: List<String>): List<String> {
    val used = mutableListOf<String>()
    return names.map { name ->
        val own = if (used.any { it.equals(name, ignoreCase = true) }) keepBothName(name, false, used) else name
        used += own
        own
    }
}

/** Two shared files can have the same name: each gets its own, so that its upload row is found again. */
private fun apart(list: List<Pair<SharedItem, String>>): List<Pair<SharedItem, String>> {
    val used = mutableListOf<String>()
    return list.map { (item, name) ->
        val own = if (used.any { it.equals(name, ignoreCase = true) }) keepBothName(name, false, used) else name
        used += own
        item to own
    }
}

internal fun SaveViewModel.beginSaving(targets: List<Pair<SharedItem, String>>) {
    _ui.update {
        it.copy(
            phase = SavePhase.Saving,
            folderName = folderLabel,
            rows = initialRows(targets),
            savedLine = "",
            clash = null,
        )
    }
}

/** Keep both in the name-clash dialog: save under the names core gave. */
fun SaveViewModel.keepBoth() {
    if (job?.isActive == true) return
    val next = keepBothNames.ifEmpty { named }
    keepBothNames = emptyList()
    dismissed = false
    sourcesOpen = false
    _ui.update { it.copy(clash = null) }
    job = app.scope.launch(Dispatchers.IO) {
        beginSaving(next)
        runSave(next)
    }
}

fun SaveViewModel.cancelClash() {
    keepBothNames = emptyList()
    _ui.update { it.copy(clash = null) }
}

private fun SaveViewModel.initialRows(list: List<Pair<SharedItem, String>>): List<SaveRow> {
    val encrypting = app.getString(R.string.save_encrypting)
    return list.map { (item, target) -> SaveRow(target, item.symbol, encrypting, 0f) }
}

private suspend fun SaveViewModel.runSave(targets: List<Pair<SharedItem, String>>) {
    named = targets
    val folder = folderId
    try {
        val staged = if (stagedFiles.size == targets.size && stagedFiles.all { it.file.exists() }) {
            openedSources()
            stagedFiles
        } else {
            withContext(Dispatchers.IO) {
                val dir = cacheDir ?: SaveCache.fresh(app).also { cacheDir = it }
                SaveCache.copyAll(app, items, dir) { openedSources() }
            }
        }
        stagedFiles = staged
        val sources = targets.mapIndexed { i, (_, target) ->
            val src = staged[i]
            UploadSource.Picked(target) {
                withContext(Dispatchers.IO) { SaveCache.handOver(app, src.file, target) }
            }
        }
        withContext(Dispatchers.IO) { services.transfers.add(sources, folder) }
        // A clash found by core itself: keep both, beside the file already there.
        val names = targets.map { it.second }
        val conflicts = services.transfers.conflicts.value.filter { it.folder == folder && it.name in names }
        for (c in conflicts) {
            runCatching { withContext(Dispatchers.IO) { services.transfers.resolve(c.id, ConflictChoice.KeepBoth, false) } }
        }
        rememberOurRows()
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        rememberOurRows()
        failed(t.asSaveTrouble())
        return
    }
    awaitRows()
}

/** Records the upload rows that came from this save, so that Cancel, Try again and the progress read see them. */
private fun SaveViewModel.rememberOurRows() {
    val names = named.map { it.second }
    services.transfers.items.value.filter { it.id !in initialIds && it.folder == folderId && (it.id in ourIds || it.name in names) }
        .forEach { ourIds.add(it.id) }
}

private suspend fun SaveViewModel.awaitRows() {
    val folder = folderId
    val expected = named.size
    var quietTicks = 0
    while (true) {
        val all = services.transfers.items.value
        val own = all.filter { it.id !in initialIds && it.folder == folder && (it.id in ourIds || it.name in named.map { n -> n.second }) }
        val mine = if (own.size < expected) all.filter { it.id !in initialIds && it.folder == folder } else own
        ourIds.addAll(mine.map { it.id })
        _ui.update { it.copy(rows = buildRows(mine)) }
        if (mine.any { it.state is UploadState.Failed }) {
            failed(SaveTrouble.Failed)
            return
        }
        val done = mine.count { it.state is UploadState.Done }
        if (done >= expected && mine.isNotEmpty()) {
            saved()
            return
        }
        if (mine.size < expected) {
            quietTicks++
            if (quietTicks > 25) {
                failed(SaveTrouble.Failed)
                return
            }
        } else {
            quietTicks = 0
        }
        delay(120)
    }
}

private fun SaveViewModel.buildRows(mine: List<UploadItem>): List<SaveRow> {
    val seen = mutableSetOf<String>()
    val rows = named.map { (item, target) ->
        val row = mine.firstOrNull { it.name == target && it.id !in seen }
        if (row != null) {
            seen.add(row.id)
            SaveRow(row.name, item.symbol, rowSub(row), progressOf(row))
        } else {
            SaveRow(target, item.symbol, app.getString(R.string.save_encrypting), 0f)
        }
    }
    val extra = mine.filter { it.id !in seen }.map { row ->
        SaveRow(row.name, symbolFor(row.name, null), rowSub(row), progressOf(row))
    }
    return rows + extra
}

private fun SaveViewModel.rowSub(item: UploadItem): String = when (item.state) {
    is UploadState.Preparing -> app.getString(R.string.save_encrypting)
    is UploadState.Done -> app.getString(R.string.save_uploading, 100)
    else -> app.getString(R.string.save_uploading, (progressOf(item) * 100).roundToInt())
}

private fun SaveViewModel.progressOf(item: UploadItem): Float = when (item.state) {
    is UploadState.Done -> 1f
    else -> item.progress.coerceIn(0.0, 1.0).toFloat()
}

private fun SaveViewModel.saved() {
    val count = named.size
    val label = folderLabel.ifEmpty { app.getString(R.string.actions_files) }
    val line = if (count == 1) {
        app.getString(R.string.save_saved_one, named.first().second, label)
    } else {
        app.getString(R.string.save_saved_many, count, label)
    }
    SaveRecents.remember(app, folderId)
    stagedFiles = emptyList()
    SaveCache.delete(cacheDir)
    cacheDir = null
    if (!dismissed) {
        _ui.update { it.copy(phase = SavePhase.Saved, savedLine = line, rows = emptyList()) }
    }
}

/** The shared streams are all open: the work no longer needs the activity, so a sheet that was put away closes now. */
private fun SaveViewModel.openedSources() {
    sourcesOpen = true
    if (dismissed) viewModelScope.launch(Dispatchers.Main) { onFinish?.invoke() }
}

private fun SaveViewModel.failed(kind: SaveTrouble) {
    if (dismissed) {
        stagedFiles = emptyList()
        SaveCache.delete(cacheDir)
        cacheDir = null
        val text = when (kind) {
            SaveTrouble.StorageFull -> app.getString(R.string.save_storage_title) + " " + app.getString(R.string.save_storage_text)
            SaveTrouble.Unreadable -> app.getString(R.string.save_unreadable_title) + " " + app.getString(R.string.save_unreadable_text)
            SaveTrouble.Failed -> app.getString(R.string.save_failed_title) + " " + app.getString(R.string.save_failed_text)
        }
        viewModelScope.launch(Dispatchers.Main) {
            Toast.makeText(app, text, Toast.LENGTH_LONG).show()
            onFinish?.invoke()
        }
        return
    }
    when (kind) {
        SaveTrouble.StorageFull -> _ui.update { it.copy(phase = SavePhase.StorageFull) }
        SaveTrouble.Unreadable -> _ui.update { it.copy(phase = SavePhase.Unreadable) }
        SaveTrouble.Failed -> _ui.update { it.copy(phase = SavePhase.Failed) }
    }
}

/** Try again on DA-0908: retry the failed rows, or start over from the copy still on the phone. */
fun SaveViewModel.retry() {
    if (job?.isActive == true) return
    dismissed = false
    sourcesOpen = false
    job = app.scope.launch(Dispatchers.IO) {
        beginSaving(named)
        val failedRows = services.transfers.items.value.filter { it.id in ourIds && it.state is UploadState.Failed }
        if (failedRows.isNotEmpty()) {
            for (row in failedRows) runCatching { services.transfers.retry(row.id) }
            awaitRows()
        } else {
            val stagedOk = stagedFiles.size == named.size && stagedFiles.all { it.file.exists() }
            if (stagedOk) {
                runSave(named)
            } else {
                try {
                    val staged = SaveCache.copyAll(app, items, cacheDir ?: SaveCache.fresh(app).also { cacheDir = it }) { openedSources() }
                    stagedFiles = staged
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    failed(t.asSaveTrouble())
                    return@launch
                }
                runSave(named)
            }
        }
    }
}

/** Cancel on DA-0903: stops the uploads, leaves nothing saved. */
fun SaveViewModel.cancelSaving() {
    job?.cancel()
    job = null
    dismissed = false
    viewModelScope.launch {
        abortRows()
        SaveCache.delete(cacheDir)
        cacheDir = null
        onFinish?.invoke()
    }
}

/** Cancel or OK on DA-0908 / DA-0908b: drops the failed rows and the encrypted copy. */
fun SaveViewModel.cancelFailed() {
    job?.cancel()
    job = null
    stagedFiles = emptyList()
    viewModelScope.launch {
        abortRows()
        SaveCache.delete(cacheDir)
        cacheDir = null
        onFinish?.invoke()
    }
}

/** The sheet was put away while saving: the work goes on, the sheet closes (DA-0903). */
fun SaveViewModel.dismissSaving() {
    dismissed = true
    if (sourcesOpen || job?.isActive != true) {
        onFinish?.invoke()
    } else {
        _ui.update { it.copy(phase = SavePhase.Checking) }
    }
}

/** Closed on DA-0902 or the sign-in dialogs: nothing is saved. */
fun SaveViewModel.closeFromPicker() {
    onFinish?.invoke()
}

fun SaveViewModel.closedDialog() {
    onFinish?.invoke()
}

private suspend fun SaveViewModel.abortRows() {
    val all = services.transfers.items.value
    val ids = all.filter { it.id !in initialIds && it.folder == folderId && (it.id in ourIds || it.name in named.map { n -> n.second }) }.map { it.id }
    for (id in ids) {
        val row = all.firstOrNull { it.id == id }
        if (row?.state is UploadState.Done) continue
        runCatching { withContext(Dispatchers.IO) { services.transfers.cancel(id) } }
        runCatching { withContext(Dispatchers.IO) { services.transfers.drop(id) } }
    }
}

