package io.beebeeb.drive.areas.office

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.text.OlderOfficeScreen
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.kit.AkIcon
import kotlinx.coroutines.CancellationException

internal const val OFFICE_PATH = "office/{id}"

/** Word and PowerPoint, to read (DA-1507, DA-1509): one route for both, chosen by the file itself. */
fun NavGraphBuilder.officePages(services: Services, router: Router) {
    composable(OFFICE_PATH) { entry ->
        val id = entry.arguments?.getString("id").orEmpty()
        OfficeRoute(id, services, router)
    }
}

@Composable
private fun OfficeRoute(id: String, services: Services, router: Router) {
    var item by remember(id) { mutableStateOf<FileItem?>(null) }
    var failed by remember(id) { mutableStateOf(false) }
    var attempt by remember(id) { mutableIntStateOf(0) }

    LaunchedEffect(id, attempt) {
        failed = false
        item = try {
            services.files.unlocking(id) { services.files.item(id) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            failed = true
            null
        }
    }

    val current = item
    when {
        current != null -> when (officeViewOf(current)) {
            OfficeView.Docx -> DocxScreen(current, services, router)
            OfficeView.Pptx -> PptxScreen(current, services, router)
            OfficeView.OldOffice -> OlderOfficeScreen(current, services, router)
            OfficeView.Unsupported -> OfficeMessage(
                icon = AkIcon.Warn,
                title = stringResource(R.string.office_unreadable_title),
                text = stringResource(R.string.office_unreadable_text),
                actions = {
                    StateButton(
                        title = stringResource(R.string.text_back),
                        style = StateButtonStyle.Plain,
                        onClick = { router.dismiss() },
                    )
                },
            )
        }
        failed -> OfficeMessage(
            icon = AkIcon.Warn,
            title = stringResource(R.string.office_load_failed_title),
            text = stringResource(R.string.office_load_failed_text),
            actions = {
                StateButton(
                    title = stringResource(R.string.office_try_again),
                    style = StateButtonStyle.Amber,
                    onClick = { attempt += 1 },
                )
            },
        )
        else -> OfficeSkeleton()
    }
}
