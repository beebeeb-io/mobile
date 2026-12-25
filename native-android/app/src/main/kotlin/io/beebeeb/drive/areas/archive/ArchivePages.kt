package io.beebeeb.drive.areas.archive

import androidx.navigation.NavGraphBuilder
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/**
 * The archive area's routes. An archive is never a route of its own: the document page opens it in the same
 * place once the archive's list is read (DA-1515), so the route graph only keeps the place for it.
 */
@Suppress("UNUSED_PARAMETER")
fun NavGraphBuilder.archivePages(services: Services, router: Router) {
}
