package io.beebeeb.drive.areas.speed

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/** The speed area's routes. */
fun NavGraphBuilder.speedPages(services: Services, router: Router) {
    composable<Route.SpeedTest> {
        SpeedTestScreen(services = services, router = router)
    }
}
