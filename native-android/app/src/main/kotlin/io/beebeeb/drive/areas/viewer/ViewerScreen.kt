package io.beebeeb.drive.areas.viewer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.audio.AudioRoute
import io.beebeeb.drive.areas.text.OpenElsewhereDialog
import io.beebeeb.drive.core.AppTab
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.OfflineState
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.FileThumbnail
import io.beebeeb.drive.core.ThumbSize
import io.beebeeb.kit.AMenuItem
import io.beebeeb.kit.AThumbKind
import io.beebeeb.kit.AViewer
import io.beebeeb.kit.AViewerAction
import io.beebeeb.kit.AViewerPhoto
import io.beebeeb.kit.AkIcon

@Composable
fun ViewerScreen(items: List<FileID>, start: FileID, services: Services, router: Router) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snack = remember { ViewerSnackState() }
    val online by services.system.online.collectAsState()
    val progress by services.preview.progress.collectAsState()
    val session = remember(items, start) {
        ViewerSession(context, services, router, scope, snack, items, start)
    }
    var ask by remember { mutableStateOf<(() -> Unit)?>(null) }
    var barsVisible by remember { mutableStateOf(true) }

    LaunchedEffect(items, start, session.entryAttempt) { session.loadEntries() }
    DisposableEffect(session) { onDispose { session.dispose() } }

    val currentItem = session.entries.getOrNull(session.current)
    val currentId = currentItem?.id
    LaunchedEffect(currentId, session.contentTick) {
        val id = currentId ?: return@LaunchedEffect
        val item = session.entries.firstOrNull { it.id == id } ?: return@LaunchedEffect
        if (item.kind == FileKind.Audio) return@LaunchedEffect
        session.loadContent(id, item)
    }

    if (session.loading) {
        ViewerState(busy = true)
        return
    }
    val item = currentItem
    if (item == null) {
        if (session.failure != null) {
            ViewerState(
                text = session.failure,
                retryLabel = stringResource(R.string.viewer_try_again),
                onRetry = { session.entryAttempt += 1 },
                backLabel = stringResource(R.string.viewer_back),
                onBack = { router.dismiss() },
            )
        } else {
            LaunchedEffect(Unit) { router.dismiss() }
            ViewerState(busy = true)
        }
        return
    }

    if (item.kind == FileKind.Audio) {
        AudioRoute(items, item.id, services, router)
        return
    }

    val id = item.id
    val info = session.infos[id]
    val busyOriginal = session.originalBusy[id] == true
    val fraction = progress[id]
    val protectedText = session.protectedText(item)

    val chips = viewerChips(
        item = item,
        info = info,
        online = online,
        showingOriginal = session.showingOriginal[id] == true,
        hasOriginal = session.originals.containsKey(id),
        fetchingOriginal = busyOriginal,
        fraction = fraction,
        onPreview = { session.showingOriginal[id] = false },
        onOriginal = { session.requestOriginal(id) },
        onCancelOriginal = { session.cancelOriginal(id) },
    )

    val menuItems = listOf(
        AMenuItem(
            label = stringResource(R.string.viewer_save_to_phone),
            icon = AkIcon.Download,
            onClick = { session.saveToPhone(item) },
        ),
        AMenuItem(
            label = stringResource(R.string.viewer_move_verb),
            icon = AkIcon.Move,
            onClick = { if (!session.refuse(item, "move")) session.moveFor = id },
        ),
        AMenuItem(
            label = stringResource(R.string.viewer_rename_title),
            icon = AkIcon.Edit,
            onClick = { if (!session.refuse(item, "rename")) session.renameFor = id },
        ),
        AMenuItem(
            label = stringResource(R.string.viewer_duplicate),
            icon = AkIcon.Copy,
            onClick = { if (!session.refuse(item, "create")) session.duplicate(id) },
        ),
    )

    val bar = listOf(
        AViewerAction(
            icon = AkIcon.Share,
            label = stringResource(R.string.viewer_share),
            onClick = { router.present(Route.Share(id)) },
        ),
        if (item.offline == OfflineState.Ready) {
            AViewerAction(
                icon = AkIcon.OfflineDone,
                label = stringResource(R.string.viewer_on_phone),
                on = true,
                onClick = { session.phoneMenuFor = id },
            )
        } else {
            AViewerAction(
                icon = AkIcon.DownloadCircle,
                label = stringResource(R.string.viewer_offline),
                onClick = { session.keepOnPhone(item) },
            )
        },
        AViewerAction(
            icon = AkIcon.Info,
            label = stringResource(R.string.viewer_details),
            onClick = { session.detailsFor = id },
        ),
        AViewerAction(
            icon = AkIcon.Trash,
            label = stringResource(R.string.viewer_trash),
            onClick = { if (!session.refuse(item, "trash")) session.trashItem(item) },
        ),
    )

    val strip = session.entries.map { entry ->
        AViewerPhoto(
            kind = if (entry.kind == FileKind.Video) AThumbKind.Video else AThumbKind.Photo,
            spoken = entry.name,
            picture = { FileThumbnail(item = entry, size = ThumbSize.Row, files = services.files) },
        )
    }

    key(session.entries.map { it.id }) {
        AViewer(
            modifier = Modifier.fillMaxSize(),
            title = viewerDay(item, info),
            sub = viewerSub(item, info),
            onBack = { router.dismiss() },
            menu = menuItems,
            chips = chips,
            strip = strip,
            active = session.current,
            bar = bar,
            barsVisible = barsVisible,
            onBarsVisible = { barsVisible = it },
            onPage = { if (it in session.entries.indices) session.current = it },
            snack = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    if (busyOriginal) ViewerProgressLine(fraction = fraction)
                    ViewerSnackHost(state = snack)
                }
            },
            over = {
                ViewerOverlays(
                    entries = session.entries,
                    infos = session.infos,
                    raw = session.rawJpegs,
                    services = services,
                    router = router,
                    detailsFor = session.detailsFor,
                    renameFor = session.renameFor,
                    moveFor = session.moveFor,
                    protectedFor = session.protectedFor,
                    phoneMenuFor = session.phoneMenuFor,
                    protectedText = protectedText,
                    onDetailsDismiss = { session.detailsFor = null },
                    onOpenVersion = { file ->
                        ask = {
                            if (!openWith(context, file, mimeOf(file.name))) {
                                snack.show(context.getString(R.string.viewer_could_not_open_version))
                            }
                        }
                    },
                    onRenameDismiss = { session.renameFor = null },
                    onRenamed = { rid ->
                        session.renameFor = null
                        session.reloadEntry(rid)
                    },
                    onMoveDismiss = { session.moveFor = null },
                    onMove = { movedId, folderId, folderName ->
                        session.move(movedId, folderId, folderName)
                    },
                    onProtectedSettings = {
                        val refused = session.protectedFor
                        session.protectedFor = null
                        router.clearPresented()
                        if (refused?.managedBy == "mail_backup") router.present(Route.MailBackup) else router.setTab(AppTab.Settings)
                    },
                    onProtectedDismiss = { session.protectedFor = null },
                    onPhoneMenuDismiss = { session.phoneMenuFor = null },
                    onRemovePhone = { entry -> session.removeFromPhone(entry) },
                )
            },
            content = { index ->
                val page = session.entries.getOrNull(index)
                if (page != null) {
                    val pageId = page.id
                    val base = session.contents[pageId]
                    val active = if (session.showingOriginal[pageId] == true && session.originals.containsKey(pageId)) {
                        session.originals[pageId]
                    } else {
                        base
                    }
                    ViewerPage(
                        item = page,
                        content = active,
                        info = session.infos[pageId],
                        raw = session.rawJpegs[pageId],
                        error = session.errors[pageId],
                        offline = page.offline,
                        onRetry = {
                            session.errors.remove(pageId)
                            session.contentTick += 1
                        },
                        onOpenOther = { ask = { session.openOther(page) } },
                        onKeepOffline = { session.keepOnPhone(page) },
                        onSwipeDown = { router.dismiss() },
                        onSwipeUp = { session.detailsFor = pageId },
                        barsVisible = barsVisible,
                        onBarsVisible = { barsVisible = it },
                    )
                }
            },
        )
    }
    ask?.let { go -> OpenElsewhereDialog(onDismiss = { ask = null }, onOpen = { ask = null; go() }) }
}
