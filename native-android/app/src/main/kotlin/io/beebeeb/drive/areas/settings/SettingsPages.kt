package io.beebeeb.drive.areas.settings

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/** The settings area's routes: the tab, Storage and Thumbnails and previews. */
fun NavGraphBuilder.settingsPages(services: Services, router: Router) {
    composable<Route.SettingsTab> {
        SettingsScreen(services = services, router = router)
    }
    composable<Route.Storage> {
        StorageScreen(services = services, router = router)
    }
    composable<Route.Thumbnails> {
        PreviewsScreen(services = services, router = router)
    }
}
