package io.beebeeb.drive.areas.backup

import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.beebeeb.account.AccountClient
import io.beebeeb.drive.areas.setup.accountOf
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services

/**
 * P35's routes. [account], when the shell has it, lets the confirm steps use BeebeebConfirm for the password or
 * fingerprint; without it the drawn code dialog stands in. The two-argument call stays the contract's form.
 */
fun NavGraphBuilder.backupPages(services: Services, router: Router, account: AccountClient? = null) {
    composable<Route.Backups> {
        BackupsFolderScreen(services = services, router = router, account = account ?: accountOf(LocalContext.current))
    }
    composable<Route.BackupDevice> { entry ->
        val route = entry.toRoute<Route.BackupDevice>()
        DeviceBackupScreen(id = route.id, services = services, router = router, account = account ?: accountOf(LocalContext.current))
    }
    composable<Route.MailBackup> {
        MailBackupScreen(services = services, router = router, account = account ?: accountOf(LocalContext.current))
    }
    composable<Route.BackupFailures> {
        BackupFailuresScreen(services = services, router = router)
    }
}
