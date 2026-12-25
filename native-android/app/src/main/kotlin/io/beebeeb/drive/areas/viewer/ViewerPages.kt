package io.beebeeb.drive.areas.viewer

import androidx.navigation.NavGraphBuilder
import androidx.navigation.toRoute
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.composable

fun NavGraphBuilder.viewerPages(services: Services, router: Router) {
    composable<Route.Preview> { entry ->
        val route = entry.toRoute<Route.Preview>()
        ViewerScreen(
            items = route.items,
            start = route.start,
            services = services,
            router = router,
        )
    }
}
