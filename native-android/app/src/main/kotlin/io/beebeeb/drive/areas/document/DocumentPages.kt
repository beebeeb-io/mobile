package io.beebeeb.drive.areas.document

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/** The document area's routes: the page that chooses the right viewer for a kind of file. */
fun NavGraphBuilder.documentPages(services: Services, router: Router) {
    composable<Route.Document> { entry ->
        val route = entry.toRoute<Route.Document>()
        DocumentScreen(
            id = route.id,
            edit = route.edit,
            services = services,
            router = router,
        )
    }
}
