package io.beebeeb.drive.areas.trash

import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import io.beebeeb.account.AccountClient
import io.beebeeb.drive.areas.setup.accountOf
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/**
 * Trash: what was deleted, and deleting it for good (DA-0117, 0747, 0748, 0749). With [account] the proof step is
 * BeebeebConfirm; without it, the drawn code dialog.
 */
fun NavGraphBuilder.trashPages(services: Services, router: Router, account: AccountClient? = null) {
    composable<Route.Trash> { TrashScreen(services, router, account = account ?: accountOf(LocalContext.current)) }
}
