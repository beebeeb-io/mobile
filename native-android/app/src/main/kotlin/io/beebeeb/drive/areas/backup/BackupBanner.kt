package io.beebeeb.drive.areas.backup

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.beebeeb.drive.R
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ABanner
import io.beebeeb.kit.ATextAction
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkTone

/** Remembered for the life of the app: the count at which the banner was closed. */
private object BackupBannerMemory {
    val dismissed = mutableStateOf(0)
}

/**
 * DA-0106: the amber banner on the Files tab. It comes back when another item fails.
 * The Files list places it as its first item; it is null when there is nothing to say.
 */
@Composable
fun BackupBanner(services: Services, router: Router, modifier: Modifier = Modifier) {
    val backup = services.backup
    val status by backup.status.collectAsState()
    val failed = status.failed
    LaunchedEffect(failed) {
        if (failed == 0) BackupBannerMemory.dismissed.value = 0
    }
    if (failed > 0 && failed > BackupBannerMemory.dismissed.value) {
        ABanner(
            title = pluralStringResource(R.plurals.backup_banner_title, failed, failed),
            modifier = modifier,
            text = if (services.backup.restIsBackedUp) stringResource(R.string.backup_banner_text) else null,
            tone = AkTone.Amber,
            icon = AkIcon.Warn,
            action = ATextAction(
                label = stringResource(R.string.backup_view),
                onClick = { router.push(Route.BackupFailures) },
            ),
            onClose = { BackupBannerMemory.dismissed.value = failed },
            announce = true,
        )
    }
}
