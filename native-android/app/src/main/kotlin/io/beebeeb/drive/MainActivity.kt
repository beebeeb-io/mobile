package io.beebeeb.drive

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.beebeeb.drive.account.AccountPageRoute
import io.beebeeb.drive.account.plansPages
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.live.transfers.UploadNotifications
import io.beebeeb.drive.shell.DriveShell
import io.beebeeb.kit.ASecureWindow
import io.beebeeb.kit.BeebeebTheme

/** The only window of the app. A FragmentActivity, because Android's questions for a fingerprint and for a passkey need one. */
class MainActivity : FragmentActivity() {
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    private fun take(intent: Intent) {
        val parts = application as DriveApp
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
