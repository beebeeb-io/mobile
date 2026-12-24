package io.beebeeb.drive.areas.pdf

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.ASkeleton

private const val PDF_PATH = "pdf/{id}"

/**
 * The PDF area's route, as the plan's shell has one function per area. The route carries a file's id; the file's
 * name is read first, then the reader opens the file itself.
 */
fun NavGraphBuilder.pdfPages(services: Services, router: Router) {
    composable(PDF_PATH) { entry ->
        val id = entry.arguments?.getString("id").orEmpty()
        var item by remember(id) { mutableStateOf<FileItem?>(null) }
        var failed by remember(id) { mutableStateOf(false) }
        var attempt by remember(id) { mutableIntStateOf(0) }
        LaunchedEffect(id, attempt) {
            if (item != null) return@LaunchedEffect
            failed = false
            try {
                item = services.files.unlocking(id) { services.files.item(id) }
            } catch (_: Exception) {
                failed = true
            }
        }
        when {
            item != null -> PdfScreen(
                item = item!!,
                services = services,
                router = router,
                onBack = { router.dismiss() },
            )
            failed -> PdfCouldNotRead(onRetry = { attempt += 1 })
            else -> {
                val c = Ak.colors
                Box(Modifier.fillMaxSize().background(c.tile).padding(AkSize.gutter)) {
                    ASkeleton(rows = 6, modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
}

@Composable
private fun PdfCouldNotRead(onRetry: () -> Unit) {
    StatePage(
        icon = AkIcon.Doc,
        title = stringResource(R.string.pdf_unreadable_title),
        text = stringResource(R.string.pdf_unreadable_text),
        actions = {
            StateButton(
                title = stringResource(R.string.kit_try_again),
                style = StateButtonStyle.Amber,
                onClick = onRetry,
            )
        },
        modifier = Modifier.fillMaxSize(),
    )
}
