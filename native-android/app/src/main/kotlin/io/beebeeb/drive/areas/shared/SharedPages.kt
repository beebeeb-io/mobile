package io.beebeeb.drive.areas.shared

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/** The screens of the Shared area: the tab, the requests, a received link and folder activity. */
fun NavGraphBuilder.sharedPages(services: Services, router: Router) {
    composable<Route.SharedTab> { SharedScreen(services, router) }
    composable<Route.Requests> { SharedScreen(services, router, start = 2) }
    composable<Route.NewRequest> { NewRequestScreen(services, router) }
    composable<Route.ReceivedLink> { entry ->
        val route = entry.toRoute<Route.ReceivedLink>()
        ReceivedLinkScreen(services, router, route.token, route.secret)
    }
    composable<Route.FolderActivity> { entry ->
        val route = entry.toRoute<Route.FolderActivity>()
        FolderActivityScreen(services, router, route.folder)
    }
}
