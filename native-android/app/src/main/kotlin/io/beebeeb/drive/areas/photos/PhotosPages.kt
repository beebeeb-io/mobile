package io.beebeeb.drive.areas.photos

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.beebeeb.drive.R
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ASheet

/** The Photos tab and its Photo sources sheet. */
fun NavGraphBuilder.photosPages(services: Services, router: Router) {
    composable<Route.PhotosTab> {
        PhotosScreen(services = services, router = router)
    }
    composable<Route.PhotoSources> {
        PhotoSourcesRoute(services = services, router = router)
    }
}

@Composable
internal fun PhotoSourcesRoute(services: Services, router: Router) {
    ASheet(
        onDismiss = { router.dismiss() },
        title = stringResource(R.string.photos_sources_title),
    ) {
        PhotoSourcesContent(services = services, router = router)
    }
}
