package io.beebeeb.drive.shell

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.add.addPages
import io.beebeeb.drive.areas.archive.archivePages
import io.beebeeb.drive.areas.audio.audioPages
import io.beebeeb.drive.areas.backup.backupPages
import io.beebeeb.drive.areas.document.documentPages
import io.beebeeb.drive.areas.files.filesPages
import io.beebeeb.drive.areas.office.officePages
import io.beebeeb.drive.areas.pdf.pdfPages
import io.beebeeb.drive.areas.photos.photosPages
import io.beebeeb.drive.areas.save.savePages
import io.beebeeb.drive.areas.scan.scanPages
import io.beebeeb.drive.areas.search.searchPages
import io.beebeeb.drive.areas.settings.settingsPages
import io.beebeeb.drive.areas.setup.setupPages
import io.beebeeb.drive.areas.shared.sharedPages
import io.beebeeb.drive.areas.sharing.sharingPages
import io.beebeeb.drive.areas.speed.speedPages
import io.beebeeb.drive.areas.status.statusPages
import io.beebeeb.drive.areas.text.OpenElsewhereDialog
import io.beebeeb.drive.areas.text.textPages
import io.beebeeb.drive.areas.trash.trashPages
import io.beebeeb.drive.areas.viewer.viewerPages
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.FileDetailsSheet
import io.beebeeb.drive.kit.FolderPickerSheet
import io.beebeeb.drive.kit.LoadView
import io.beebeeb.drive.kit.unlocking

/** Every area's routes, plus the sheets the shell itself draws. */
fun NavGraphBuilder.driveGraph(
    services: Services,
    router: Router,
    extra: NavGraphBuilder.() -> Unit = {},
) {
    filesPages(services, router)
    searchPages(services, router)
    addPages(services, router)
    scanPages(services, router)
    statusPages(services, router)
    trashPages(services, router)
    backupPages(services, router)
    setupPages(services, router)
    photosPages(services, router)
    viewerPages(services, router)
    audioPages(services, router)
    pdfPages(services, router)
    officePages(services, router)
    archivePages(services, router)
    documentPages(services, router)
    textPages(services, router)
    sharingPages(services, router)
    sharedPages(services, router)
    settingsPages(services, router)
    speedPages(services, router)
    savePages(services, router)
    kitPages(services, router)
    extra()
}

private fun NavGraphBuilder.kitPages(services: Services, router: Router) {
    composable<Route.Details> { entry ->
        val route = entry.toRoute<Route.Details>()
        DetailsRoute(route.id, services, router)
    }
    composable<Route.FolderPicker> { entry ->
        val route = entry.toRoute<Route.FolderPicker>()
        FolderPickerSheet(
            title = route.title,
            verb = route.title,
            moving = emptyList(),
            from = null,
            services = services,
            onDismiss = { router.finishPick(route.id, null) },
            onPick = { pick, _ -> router.finishPick(route.id, pick) },
        )
    }
}

/** Route.Details: the file's details, its versions, and opening an exported version. */
@Composable
private fun DetailsRoute(id: String, services: Services, router: Router) {
    val context = LocalContext.current
    var ask by remember { mutableStateOf<(() -> Unit)?>(null) }
    LoadView(
        online = services.system.online,
        rows = 6,
        load = { services.files.unlocking(id) { services.files.item(id) } },
    ) { item ->
        FileDetailsSheet(
            item = item,
            services = services,
            router = router,
            onDismiss = { router.dismiss() },
            onOpenVersion = { file -> ask = { openExported(context, router, file) } },
        )
    }
    ask?.let { go -> OpenElsewhereDialog(onDismiss = { ask = null }, onOpen = { ask = null; go() }) }
}

/** Versions are exported to a private cache file; hand that copy to the app the person picks. */
private fun openExported(context: Context, router: Router, file: java.io.File) {
    val noApp = context.getString(R.string.text_no_app)
    try {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(file.extension.lowercase())
            ?: "*/*"
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(view)
    } catch (_: ActivityNotFoundException) {
        router.toast(noApp)
    } catch (_: Exception) {
        router.toast(noApp)
    }
}
