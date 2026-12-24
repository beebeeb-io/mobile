package io.beebeeb.drive.areas.photos

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.CameraRoll
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.PhotoSource
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.ASwitchRow
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private data class FolderEntry(val id: FileID, val name: String?, val count: Int?, val on: Boolean)

/** DA-0604: which device backups and Drive folders show in Photos; every switch takes effect at once. */
@Composable
internal fun PhotoSourcesContent(services: Services, router: Router) {
    val scope = rememberCoroutineScope()
    var roll by remember { mutableStateOf<CameraRoll?>(null) }
    var folders by remember { mutableStateOf<List<FolderEntry>>(emptyList()) }
    var counts by remember { mutableStateOf<Map<FileID, Int>>(emptyMap()) }
    var loading by remember { mutableStateOf(true) }

    val lockedLabel = stringResource(R.string.photos_locked_folder)
    val folderLabel = stringResource(R.string.photos_folder_plain)
    val failedText = stringResource(R.string.photos_could_not_save)
    val openFolderText = stringResource(R.string.photos_open_folder_first)
    val notFoundText = stringResource(R.string.photos_folder_not_found)
    val addTitle = stringResource(R.string.photos_sources_add)

    fun countFolder(id: FileID) {
        if (counts.containsKey(id)) return
        scope.launch {
            try {
                val totals = services.photos.totals(PhotoSource.Folder(id))
                counts = counts + (id to (totals.photos + totals.videos))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {}
        }
    }

    suspend fun load() {
        loading = true
        try {
            val gotRoll = services.photos.cameraRoll()
            val entries = mutableListOf<FolderEntry>()
            for (id in services.photos.sources()) {
                try {
                    val item = services.files.item(id)
                    entries.add(FolderEntry(id, item.name, null, on = true))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DriveError) {
                    when (e.kind) {
                        DriveError.Kind.Locked -> entries.add(FolderEntry(id, lockedLabel, null, on = true))
                        DriveError.Kind.NotFound -> Unit
                        else -> entries.add(FolderEntry(id, folderLabel, null, on = true))
                    }
                }
            }
            roll = gotRoll
            folders = entries
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            roll = CameraRoll(enabled = false)
        }
        loading = false
    }

    LaunchedEffect(Unit) { load() }
    LaunchedEffect(roll, folders) {
        val r = roll ?: return@LaunchedEffect
        r.devices.forEach { device -> if (device.count == null) countFolder(device.id) }
        folders.forEach { entry -> countFolder(entry.id) }
    }

    fun applyFolders(next: List<FolderEntry>) {
        val prev = folders
        folders = next
        scope.launch {
            try {
                services.photos.setSources(next.filter { it.on }.map { it.id })
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                folders = prev
                router.toast(failedText)
            }
        }
    }

    fun applyRoll(next: CameraRoll) {
        val prev = roll ?: return
        roll = next
        scope.launch {
            try {
                services.photos.setCameraRoll(next)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                roll = prev
                router.toast(failedText)
            }
        }
    }

    fun toggleDevice(id: FileID, on: Boolean) {
        val r = roll ?: return
        val all = r.devices.map { it.id }
        val picked = if (r.enabled) (r.selected ?: all) else emptyList()
        val next = picked.filter { it != id } + if (on) listOf(id) else emptyList()
        val ordered = all.filter { it in next }
        val selected = if (all.all { it in ordered }) null else ordered
        applyRoll(r.copy(enabled = ordered.isNotEmpty(), selected = selected))
    }

    fun addFolder() {
        scope.launch {
            val pick = router.pickFolder(addTitle) ?: return@launch
            val id = pick.id
            if (id == null) {
                router.toast(openFolderText)
                return@launch
            }
            if (folders.any { it.id == id }) {
                applyFolders(folders.map { if (it.id == id) it.copy(on = true) else it })
                return@launch
            }
            val entry: FolderEntry? = try {
                val item = services.files.item(id)
                FolderEntry(id, item.name, null, on = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: DriveError) {
                when (e.kind) {
                    DriveError.Kind.Locked -> FolderEntry(id, lockedLabel, null, on = true)
                    DriveError.Kind.NotFound -> {
                        router.toast(notFoundText)
                        null
                    }
                    else -> FolderEntry(id, folderLabel, null, on = true)
                }
            }
            if (entry != null) {
                applyFolders(folders + entry)
                countFolder(id)
            }
        }
    }

    val current = roll
    if (loading && current == null) {
        ASkeleton(rows = 4)
    } else {
        val r = current ?: CameraRoll(enabled = false)
        AGroup(title = stringResource(R.string.photos_sources_devices), first = true) {
            if (r.devices.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.photos_no_devices),
                        Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 12.dp),
                        style = Ak.type.sub,
                        color = Ak.colors.sub,
                    )
                }
            } else {
                r.devices.forEach { device ->
                    item {
                        ASwitchRow(
                            title = device.name,
                            checked = r.enabled && r.selected?.contains(device.id) != false,
                            onCheckedChange = { on -> toggleDevice(device.id, on) },
                            sub = deviceDetail(device, counts[device.id] ?: device.count),
                        )
                    }
                }
            }
        }
        AGroup(
            title = stringResource(R.string.photos_sources_folders),
            footer = stringResource(R.string.photos_sources_footer),
        ) {
            folders.forEach { entry ->
                item {
                    val name = entry.name
                    if (name == null) {
                        ARow(
                            title = stringResource(R.string.photos_folder_not_found),
                            sub = stringResource(R.string.photos_folder_not_found_text),
                        )
                    } else {
                        ASwitchRow(
                            title = name,
                            checked = entry.on,
                            onCheckedChange = { on ->
                                applyFolders(folders.map { if (it.id == entry.id) it.copy(on = on) else it })
                            },
                            sub = folderDetail(counts[entry.id] ?: entry.count),
                        )
                    }
                }
            }
            item {
                ARow(
                    title = addTitle,
                    lead = ALead.Tile(AkIcon.FolderPlus),
                    onClick = { addFolder() },
                )
            }
        }
        Box(Modifier.height(8.dp))
    }
}

@Composable
private fun deviceDetail(device: CameraRoll.Device, count: Int?): String? {
    val parts = mutableListOf<String>()
    if (count != null) parts.add(pluralStringResource(R.plurals.photos_count_plain, count, formatNumber(count)))
    if (device.thisDevice) parts.add(stringResource(R.string.photos_this_phone))
    return joinPhotos(parts)
}

@Composable
private fun folderDetail(count: Int?): String =
    if (count == null) {
        stringResource(R.string.photos_with_subfolders)
    } else {
        pluralStringResource(R.plurals.photos_items_with_subfolders, count, formatNumber(count))
    }

@Composable
private fun joinPhotos(parts: List<String>): String? {
    if (parts.isEmpty()) return null
    var out = parts.first()
    for (i in 1 until parts.size) out = stringResource(R.string.photos_dot, out, parts[i])
    return out
}
