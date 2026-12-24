package io.beebeeb.drive.areas.text

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/** The routes of the text area: the new-file sheet. Reading and editing are pages of the document area. */
fun NavGraphBuilder.textPages(services: Services, router: Router) {
    composable<Route.NewFile> { entry ->
        val route = entry.toRoute<Route.NewFile>()
        NewFileSheet(
            folder = route.folder,
            services = services,
            router = router,
            onClose = { router.dismiss() },
        )
    }
}
