package io.beebeeb.drive.areas.search

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/** DA-0801 to DA-0803: Search, the page opened over a tab. */
fun NavGraphBuilder.searchPages(services: Services, router: Router) {
    composable<Route.Search> {
        SearchScreen(services = services, router = router)
    }
}
