package io.beebeeb.drive.areas.settings

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.beebeeb.drive.areas.backup.BackupsSettingsScreen
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.areas.backup.BackupsSettingsScreen
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.SettingsPage

/** The settings area's routes: the tab, Storage, previews, Files app, Notifications and About. */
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
    composable<Route.FilesApp> {
        FilesAppScreen(services = services, router = router)
    }
    composable<Route.SettingsPage> { entry ->
        when (entry.toRoute<Route.SettingsPage>().page) {
            SettingsPage.Backups -> BackupsSettingsScreen(services = services, router = router)
            SettingsPage.Notifications -> NotificationsScreen(services = services, router = router)
            else -> {}
        }
    }
    composable<Route.About> {
        AboutScreen(services = services, router = router)
    }
}
