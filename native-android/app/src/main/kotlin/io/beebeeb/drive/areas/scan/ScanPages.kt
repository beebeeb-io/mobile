package io.beebeeb.drive.areas.scan

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/**
 * The routes of the scan (DA-0419, DA-0419b, DA-0419c). The shell adds this once to its navigation graph.
 */
fun NavGraphBuilder.scanPages(services: Services, router: Router) {
    composable<Route.Scan> { entry ->
        val route = entry.toRoute<Route.Scan>()
        ScanScreen(folder = route.folder, services = services, router = router)
    }
}
