package io.beebeeb.drive

import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.fragment.app.FragmentActivity
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.beebeeb.account.AccountState
import io.beebeeb.drive.account.AccountPageRoute
import io.beebeeb.drive.account.plansPages
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.live.transfers.UploadNotifications
import io.beebeeb.drive.provider.ProviderGate
import io.beebeeb.drive.provider.ProviderSwitch
import io.beebeeb.drive.shell.DriveShell
import io.beebeeb.kit.ASecureWindow
import io.beebeeb.kit.BeebeebTheme
import kotlinx.coroutines.flow.MutableStateFlow

/** The only window of the app. A FragmentActivity, because Android's questions for a fingerprint and for a passkey need one. */
class MainActivity : FragmentActivity() {
    /** The Files app asked for an unlock or sign-in: once the person is through, go back to it. */
    private val filesUnlock = MutableStateFlow(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // On the window itself, before the first frame: no screenshot, no recording and an empty picture in the list of recent apps.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(false)
        enableEdgeToEdge()
        val parts = application as DriveApp
        val gate = parts.gate
        if (savedInstanceState == null) take(intent)
        setContent {
            BeebeebTheme {
                // Counts together with the shared screens that ask for it, so none of them opens the window up again.
                ASecureWindow()
                // A link of the account package opens its page once somebody is signed in.
                gate.FollowPendingPage()
                // Opened from the Files app because it asked for an unlock or sign-in: unlock, then back to Files.
                val back by filesUnlock.collectAsState()
                val locked by parts.account.lock.locked.collectAsState()
                val who by parts.account.state.collectAsState()
                LaunchedEffect(back, locked, who) {
                    if (back && !locked && who is AccountState.SignedIn) {
                        filesUnlock.value = false
                        parts.services.system.takeFilesUnlockRequest()
                        contentResolver.notifyChange(ProviderSwitch.rootDocumentUri(this@MainActivity), null)
                        contentResolver.notifyChange(ProviderSwitch.rootsUri(this@MainActivity), null)
                        moveTaskToBack(true)
                    }
                }
                DriveShell(
                    services = parts.services,
                    router = parts.router,
                    layers = gate.layers(),
                    extraRoutes = {
                        composable<Route.Account> { entry ->
                            val route = entry.toRoute<Route.Account>()
                            AccountPageRoute(
                                page = route.page,
                                gate = gate,
                                onClose = { parts.router.dismiss() },
                            )
                        }
                        plansPages(gate, parts.router)
                    },
                )
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The bar colours were chosen in onCreate: choose them again for a new theme or night mode.
        enableEdgeToEdge()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    private fun take(intent: Intent) {
        val parts = application as DriveApp
        if (intent.getBooleanExtra(ProviderGate.EXTRA_FILES_UNLOCK, false)) {
            intent.removeExtra(ProviderGate.EXTRA_FILES_UNLOCK)
            filesUnlock.value = true
        }
        // The uploads notification opens the uploads screen; the extra is used once.
        if (intent.getBooleanExtra(UploadNotifications.EXTRA_OPEN_UPLOADS, false)) {
            intent.removeExtra(UploadNotifications.EXTRA_OPEN_UPLOADS)
            parts.router.present(Route.Uploads)
        }
        // Android repeats the old link when the app is opened from the list of recent apps.
        if (intent.action != Intent.ACTION_VIEW || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        parts.gate.open(intent)
        // The link holds a token: it does not stay with the activity.
        setIntent(Intent(Intent.ACTION_MAIN))
    }
}
