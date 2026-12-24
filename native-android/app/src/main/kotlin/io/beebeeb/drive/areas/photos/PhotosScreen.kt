package io.beebeeb.drive.areas.photos

import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.beebeeb.drive.DriveApp
import io.beebeeb.drive.R
import io.beebeeb.drive.account.FullStorageSheetHost
import io.beebeeb.drive.core.AppTab
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.Permission
import io.beebeeb.drive.core.PermissionState
import io.beebeeb.drive.core.PhotoSection
import io.beebeeb.drive.core.PhotoSource
import io.beebeeb.drive.core.PhotoTotals
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.SettingsPage
import io.beebeeb.drive.core.ThumbSize
import io.beebeeb.drive.kit.BannerPage
import io.beebeeb.drive.kit.BannerStack
import io.beebeeb.drive.kit.FileThumbnail
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.AMenuItem
import io.beebeeb.kit.APhoto
import io.beebeeb.kit.APhotoDay
import io.beebeeb.kit.APhotoGrid
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.time.Instant

private val PHOTO_STEPS = listOf(3, 4, 5, 7)

private data class DayData(
    val section: PhotoSection,
    val items: List<FileItem> = emptyList(),
    val next: String? = null,
    val loading: Boolean = false,
)

private fun stepColumns(current: Int, delta: Int): Int {
    val index = PHOTO_STEPS.indexOf(current).let { found ->
        if (found >= 0) {
            found
        } else {
            PHOTO_STEPS.indexOfFirst { it > current }.let { at -> if (at >= 0) at else PHOTO_STEPS.lastIndex }
        }
    }
    return PHOTO_STEPS[(index + delta).coerceIn(0, PHOTO_STEPS.lastIndex)]
}

private fun columnLabel(columns: Int): Int = when (columns) {
    3 -> R.string.photos_columns_3
    5 -> R.string.photos_columns_5
    7 -> R.string.photos_columns_7
    else -> R.string.photos_columns_4
}

/** DA-0601: the Photos tab, with its filters, backup line and day grid; DA-0602 selecting; DA-0603 grid size. */
@Composable
fun PhotosScreen(services: Services, router: Router) {
    val scope = rememberCoroutineScope()
    // The app's own scope: the action goes on when the selection bar closes or the tab is left.
    val appScope = (LocalContext.current.applicationContext as DriveApp).scope
    val context = LocalContext.current
    val columns by services.settings.photoColumns.collectAsState()
    val notice by services.photos.listingNotice.collectAsState()
    val backupSettings by services.backup.settings.collectAsState()
    val requested by router.photoSource.collectAsState()

    var source by remember { mutableStateOf<PhotoSource>(PhotoSource.All) }
    var shownSource by remember { mutableStateOf<PhotoSource?>(null) }
    var chips by remember { mutableStateOf<List<PhotoChip>>(emptyList()) }
    var nothingChosen by remember { mutableStateOf(false) }
    var sections by remember { mutableStateOf<List<PhotoSection>?>(null) }
    var days by remember { mutableStateOf<Map<Instant, DayData>>(emptyMap()) }
    var totals by remember { mutableStateOf<PhotoTotals?>(null) }
    var failed by remember { mutableStateOf(false) }
    var permission by remember { mutableStateOf<PermissionState>(PermissionState.NotAsked) }
    var selecting by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf<Set<FileID>>(emptySet()) }
    var tick by remember { mutableIntStateOf(0) }
    var epoch by remember { mutableIntStateOf(0) }

    val title = stringResource(R.string.photos_title)
    val allLabel = stringResource(R.string.photos_all)
    val lockedLabel = stringResource(R.string.photos_locked_folder)
    val folderLabel = stringResource(R.string.photos_folder_plain)
    val cannotOpen = stringResource(R.string.photos_could_not_open)
    val openSettingsLabel = stringResource(R.string.photos_open_settings)
    val noPhotosYet = stringResource(R.string.photos_no_photos_yet)
    val noPhotosText = stringResource(R.string.photos_no_photos_text)
    val accessOff = stringResource(R.string.photos_access_off)
    val accessOffText = stringResource(R.string.photos_access_off_text)
    val nothingChosenTitle = stringResource(R.string.photos_nothing_chosen)
    val nothingChosenText = stringResource(R.string.photos_nothing_chosen_text)
    val chooseSources = stringResource(R.string.photos_choose_sources)
    val turnOn = stringResource(R.string.photos_turn_on_backup)
    val couldNotLoad = stringResource(R.string.photos_could_not_load)
    val tryAgain = stringResource(R.string.photos_try_again)
    val gridSize = stringResource(R.string.photos_grid_size)
    val sourcesLabel = stringResource(R.string.photos_sources)
    val searchLabel = stringResource(R.string.photos_search)
    val acrossLabel = stringResource(R.string.photos_photos_across)
    val keptOnPhone = stringResource(R.string.photos_kept_on_phone)
    val movedToTrash = stringResource(R.string.photos_moved_to_trash)
    val couldNotRestore = stringResource(R.string.actions_could_not_restore)
    val moveTitle = stringResource(R.string.actions_move)
    val errorText = stringResource(R.string.photos_error)

    LaunchedEffect(services) {
        permission = try {
            services.system.permission(Permission.Photos)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            PermissionState.NotAsked
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    try {
                        permission = services.system.permission(Permission.Photos)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {}
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(services) {
        services.photos.changes.collect { tick++ }
    }
    LaunchedEffect(requested) {
        val want = requested ?: return@LaunchedEffect
        router.setPhotoSource(null)
        if (want == source) tick++ else source = want
    }

    suspend fun loadChips(current: PhotoSource) {
        val found = mutableListOf<PhotoChip>()
        var anyLocked = false
        var seenDevices = false
        try {
            val roll = services.photos.cameraRoll()
            seenDevices = roll.devices.isNotEmpty()
            if (roll.enabled) {
                roll.devices.filter { roll.selected?.contains(it.id) != false }.forEach { device ->
                    found.add(PhotoChip(PhotoSource.Folder(device.id), device.name))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
        try {
            for (id in services.photos.sources()) {
                if (found.any { (it.source as? PhotoSource.Folder)?.id == id }) continue
                try {
                    val item = services.files.item(id)
                    found.add(PhotoChip(PhotoSource.Folder(id), item.name))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DriveError) {
                    when (e.kind) {
                        DriveError.Kind.Locked -> {
                            anyLocked = true
                            found.add(PhotoChip(PhotoSource.Folder(id), lockedLabel, locked = true))
                        }
                        DriveError.Kind.NotFound -> Unit
                        else -> found.add(PhotoChip(PhotoSource.Folder(id), folderLabel))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
        val activeFound = found.size
        if (current != PhotoSource.All && found.none { it.source == current }) {
            val id = (current as? PhotoSource.Folder)?.id
            if (id != null) {
                try {
                    found.add(PhotoChip(current, services.files.item(id).name))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DriveError) {
                    if (e.kind == DriveError.Kind.Locked) {
                        anyLocked = true
                        found.add(PhotoChip(current, lockedLabel, locked = true))
                    } else {
                        found.add(PhotoChip(current, folderLabel))
                    }
                } catch (_: Exception) {
                    found.add(PhotoChip(current, folderLabel))
                }
            }
        }
        val withAll = found.size > 1 || anyLocked || current != PhotoSource.All
        chips = if (withAll) listOf(PhotoChip(PhotoSource.All, allLabel)) + found else found
        nothingChosen = activeFound == 0 && seenDevices
    }

    LaunchedEffect(services, source, tick) {
        val myEpoch = ++epoch
        failed = false
        if (shownSource != source) {
            selecting = false
            selection = emptySet()
            sections = null
            days = emptyMap()
            totals = null
        }
        shownSource = source
        val current = source
        try {
            loadChips(current)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            router.toast(e.words ?: errorText)
        }
        if (myEpoch != epoch) return@LaunchedEffect
        if (current != PhotoSource.All && chips.none { it.source == current }) {
            source = PhotoSource.All
            return@LaunchedEffect
        }
        try {
            val list = services.photos.sections(current)
            val sum = services.photos.totals(current)
            if (myEpoch != epoch) return@LaunchedEffect
            sections = list
            totals = sum
            days = list.associate { it.id to (days[it.id]?.copy(section = it) ?: DayData(section = it, loading = true)) }
            list.forEach { section ->
                launch {
                    try {
                        val page = services.photos.photos(section, current, null)
                        if (myEpoch != epoch) return@launch
                        val cur = days[section.id] ?: return@launch
                        days = days + (section.id to cur.copy(items = page.items, next = page.next, loading = false))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        if (myEpoch == epoch) {
                            val cur = days[section.id]
                            if (cur != null) days = days + (section.id to cur.copy(loading = false))
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (myEpoch == epoch && sections == null) failed = true
        }
    }

    fun loadMore(section: PhotoSection, day: DayData) {
        if (day.loading || day.next == null) return
        val myEpoch = epoch
        val mySource = source
        days = days + (section.id to day.copy(loading = true))
        scope.launch {
            try {
                val page = services.photos.photos(section, mySource, day.next)
                if (myEpoch != epoch) return@launch
                val cur = days[section.id] ?: return@launch
                days = days + (section.id to cur.copy(items = cur.items + page.items, next = page.next, loading = false))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (myEpoch == epoch) {
                    val cur = days[section.id]
                    if (cur != null) days = days + (section.id to cur.copy(loading = false))
                }
            }
        }
    }

    fun openPhoto(id: FileID) {
        val ordered = sections.orEmpty().flatMap { section -> days[section.id]?.items.orEmpty() }.map { it.id }
        val at = ordered.indexOf(id)
        if (at < 0) return
        val from = (at - 12).coerceAtLeast(0)
        val to = (at + 12).coerceAtMost(ordered.lastIndex)
        router.cover(Route.Preview(items = ordered.subList(from, to + 1), start = id))
    }

    fun choose(chip: PhotoChip) {
        if (chip.source == source) return
        if (!chip.locked) {
            source = chip.source
            return
        }
        val id = (chip.source as? PhotoSource.Folder)?.id ?: return
        scope.launch {
            val ok = try {
                services.files.unlock(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (ok) source = chip.source else router.toast(cannotOpen)
        }
    }

    val itemById = days.values.flatMap { it.items }.associateBy { it.id }
    val openBackups = {
        router.setTab(AppTab.Settings)
        router.setPath(AppTab.Settings, listOf(Route.SettingsPage(SettingsPage.Backups)))
    }

    val currentColumns = rememberUpdatedState(columns)
    val setColumns = rememberUpdatedState<(Int) -> Unit>({ value -> scope.launch { services.settings.setPhotoColumns(value) } })
    val pinchScale = remember { mutableFloatStateOf(1f) }
    val pinchModifier = Modifier.pointerInput(Unit) {
        detectTransformGestures { _, _, zoom, _ ->
            pinchScale.floatValue *= zoom
            val scale = pinchScale.floatValue
            val delta = when {
                scale > 1.8f -> -2
                scale > 1.18f -> -1
                scale < 0.5f -> 2
                scale < 0.85f -> 1
                else -> 0
            }
            if (delta != 0) {
                pinchScale.floatValue = 1f
                val next = stepColumns(currentColumns.value, delta)
                if (next != currentColumns.value) setColumns.value(next)
            }
        }
    }

    val gridDays = mutableListOf<APhotoDay>()
    sections.orEmpty().forEach { section ->
        val day = days[section.id]
        if (day != null && day.items.isNotEmpty()) {
            val photos = day.items.mapIndexed { index, item ->
                val length = durationText(item.duration)
                APhoto(
                    key = item.id,
                    video = if (item.kind == FileKind.Video) length else null,
                    up = item.waitingUpload,
                    selected = item.id in selection,
                    spoken = photoSpoken(item, length),
                    picture = {
                        FileThumbnail(item = item, size = ThumbSize.Tile, files = services.files, modifier = Modifier.fillMaxSize())
                        if (index == day.items.lastIndex && day.next != null) {
                            LaunchedEffect(day.next) { loadMore(section, day) }
                        }
                    },
                )
            }
            gridDays.add(APhotoDay(title = photoDayTitle(section.day), photos = photos))
        }
    }

    val bar: @Composable () -> Unit = {
        if (selecting) {
            val picked = selection.size
            val bytes = selection.sumOf { itemById[it]?.size ?: 0L }
            PhotosSelectBar(
                count = picked,
                sub = photoPickedText(picked, bytes),
                canShare = picked > 0,
                onClose = {
                    selecting = false
                    selection = emptySet()
                },
                onShare = {
                    val ids = selection.toList()
                    if (ids.isNotEmpty()) {
                        selecting = false
                        selection = emptySet()
                        router.present(Route.Share(ids))
                    }
                },
                onOffline = {
                    val ids = selection.toList()
                    selecting = false
                    selection = emptySet()
                    appScope.launch(Dispatchers.Main) {
                        try {
                            ids.forEach { services.files.setOffline(it, true) }
                            router.toast(keptOnPhone)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: DriveError) {
                            router.toast(e.text)
                        } catch (_: Exception) {
                            router.toast(errorText)
                        }
                    }
                },
                onTrash = {
                    val ids = selection.toList()
                    selecting = false
                    selection = emptySet()
                    appScope.launch(Dispatchers.Main) {
                        try {
                            services.files.trash(ids)
                            router.toast(movedToTrash, undo = {
                                appScope.launch(Dispatchers.Main) {
                                    try {
                                        services.files.restore(ids)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        router.toast(e.words ?: couldNotRestore)
                                    }
                                }
                            })
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: DriveError) {
                            router.toast(e.text)
                        } catch (_: Exception) {
                            router.toast(errorText)
                        }
                    }
                },
                onMove = {
                    val ids = selection.toList()
                    scope.launch {
                        val pick = router.pickFolder(moveTitle) ?: return@launch
                        appScope.launch(Dispatchers.Main) {
                            try {
                                services.files.move(ids, pick.id)
                                selecting = false
                                selection = emptySet()
                                router.toast(context.getString(R.string.actions_moved_to, pick.name))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: DriveError) {
                                router.toast(e.text)
                            } catch (_: Exception) {
                                router.toast(errorText)
                            }
                        }
                    }
                },
                onSelectAll = {
                    val list = sections
                    val src = source
                    if (list != null) {
                        scope.launch {
                            try {
                                val all = allPhotoIDs(services.photos, src, list)
                                if (src == source && sections == list) selection = all
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                router.toast(e.words ?: errorText)
                            }
                        }
                    }
                },
            )
        } else {
            ABar(
                root = true,
                title = title,
                sub = totals?.let { photoTotalsText(it) },
                actions = listOf(
                    ABarAction(
                        icon = AkIcon.Grid,
                        label = gridSize,
                        menu = PHOTO_STEPS.mapIndexed { index, step ->
                            AMenuItem(
                                label = stringResource(columnLabel(step)),
                                checked = columns == step,
                                head = if (index == 0) acrossLabel else null,
                                onClick = { setColumns.value(step) },
                            )
                        },
                    ),
                    ABarAction(icon = AkIcon.Tune, label = sourcesLabel) { router.present(Route.PhotoSources) },
                    ABarAction(icon = AkIcon.Search, label = searchLabel) { router.setTab(AppTab.Search) },
                ),
            )
        }
    }

    val list = sections
    val denied = permission == PermissionState.Denied
    val limited = permission == PermissionState.Limited
    val showStrip = !selecting && !(list != null && list.isEmpty() && (denied || !backupSettings.photos))

    AScreen(modifier = Modifier.fillMaxSize(), bar = bar, scroll = null) {
        BannerStack(page = BannerPage.List, services = services, router = router)
        if (notice != null) PhotosNotice(notice = notice!!, onRetry = { tick++ })
        if (chips.isNotEmpty()) PhotosChips(chips = chips, current = source, onChoose = { choose(it) })
        if (showStrip) PhotosBackupLine(services = services, denied = denied, limited = limited, onOpenBackups = openBackups)

        when {
            list == null && !failed -> PhotosLoading(cols = columns, modifier = Modifier.weight(1f).fillMaxWidth())
            list == null || failed -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                PhotosEmpty(
                    icon = AkIcon.Photo,
                    title = couldNotLoad,
                    text = null,
                    action = tryAgain,
                    onAction = { tick++ },
                )
            }
            list.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                val emptyLabel = if (source != PhotoSource.All) chips.firstOrNull { it.source == source }?.label ?: folderLabel else null
                when {
                    emptyLabel != null -> PhotosEmpty(
                        icon = AkIcon.Photo,
                        title = noPhotosYet,
                        text = stringResource(R.string.photos_no_photos_from, emptyLabel),
                    )
                    denied -> PhotosEmpty(
                        icon = AkIcon.Photo,
                        title = accessOff,
                        text = accessOffText,
                        tone = AkTone.Amber,
                        action = openSettingsLabel,
                        onAction = { services.system.openSettings() },
                    )
                    nothingChosen -> PhotosEmpty(
                        icon = AkIcon.Photo,
                        title = nothingChosenTitle,
                        text = nothingChosenText,
                        action = chooseSources,
                        onAction = { router.present(Route.PhotoSources) },
                    )
                    else -> PhotosEmpty(
                        icon = AkIcon.Photo,
                        title = noPhotosYet,
                        text = noPhotosText,
                        action = if (!backupSettings.photos) turnOn else null,
                        onAction = if (!backupSettings.photos) openBackups else null,
                    )
                }
            }
            else -> Box(Modifier.weight(1f).fillMaxWidth().then(pinchModifier)) {
                APhotoGrid(
                    days = gridDays,
                    modifier = Modifier.fillMaxSize(),
                    cols = columns,
                    selecting = selecting,
                    onPhotoClick = click@{ photo ->
                        val id = photo.key as? FileID ?: return@click
                        if (selecting) {
                            selection = if (id in selection) selection - id else selection + id
                            if (selection.isEmpty()) selecting = false
                        } else {
                            openPhoto(id)
                        }
                    },
                    onPhotoLongClick = { photo ->
                        val id = photo.key as? FileID
                        if (id != null) {
                            selecting = true
                            selection = selection + id
                        }
                    },
                    onSelectRange = { keys ->
                        selecting = true
                        selection = selection + keys.filterIsInstance<FileID>()
                    },
                )
            }
        }
    }
    FullStorageSheetHost(services = services, router = router)
}
