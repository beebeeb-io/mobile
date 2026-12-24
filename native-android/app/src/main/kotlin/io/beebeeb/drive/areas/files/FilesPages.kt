package io.beebeeb.drive.areas.files

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/** The Files tab's root (folder null) and every folder under it. */
fun NavGraphBuilder.filesPages(services: Services, router: Router) {
    composable<Route.Folder> { entry ->
        val route = entry.toRoute<Route.Folder>()
        FolderScreen(folder = route.id, services = services, router = router)
    }
}
