package io.beebeeb.drive.areas.trash

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/** Trash: what was deleted, and deleting it for good (DA-0117, 0747, 0748, 0749). */
fun NavGraphBuilder.trashPages(services: Services, router: Router) {
    composable<Route.Trash> { TrashScreen(services, router) }
}
