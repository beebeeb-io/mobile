package io.beebeeb.drive.areas.status

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.beebeeb.drive.areas.add.SyncProblemsScreen
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/** First load, what is kept on this phone, and the list of files that did not sync (DA-1107, 0715, 0428). */
fun NavGraphBuilder.statusPages(services: Services, router: Router) {
    composable<Route.GettingReady> { GettingReadyScreen(services, router) }
    composable<Route.AvailableOffline> { AvailableOfflineScreen(services, router) }
    composable<Route.SyncProblems> { SyncProblemsScreen(services, router) }
}
