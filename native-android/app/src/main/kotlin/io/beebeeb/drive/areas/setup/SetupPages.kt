package io.beebeeb.drive.areas.setup

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/** The setup area's routes: first-time setup (DA-0201 to 0208) and compare (DA-0209). */
fun NavGraphBuilder.setupPages(services: Services, router: Router) {
    composable<Route.FirstRun> {
        FirstRunScreen(services, router)
    }
    composable<Route.PhotoCompare> {
        CompareScreen(services, router)
    }
}
