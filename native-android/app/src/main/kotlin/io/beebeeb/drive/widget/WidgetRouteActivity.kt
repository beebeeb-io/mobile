package io.beebeeb.drive.widget

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import io.beebeeb.drive.MainActivity
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.SettingsPage

/**
 * Where a tap on a widget or on the backup notification goes. It has no window: it opens the page in the app and
 * closes itself. The main screen reads no extras, so this small door sets the route on the router and brings the app up.
 */
class WidgetRouteActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching {
            val key = intent?.getStringExtra(EXTRA_ROUTE)
            val route = routeOf(key)
            if (route != null) (application as io.beebeeb.drive.DriveApp).router.push(route)
        }
        // Bring the app to the front. A tap on "Open Beebeeb" or "to sign in" with no route shows the account door.
        runCatching {
            startActivity(
                Intent(this, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
                ),
            )
        }
        finish()
    }

    private fun routeOf(key: String?): Route? = when (key) {
        WidgetRoute.Storage.key -> Route.Storage
        WidgetRoute.Backups.key, WidgetRoute.Continue.key -> Route.SettingsPage(SettingsPage.Backups)
        WidgetRoute.Failures.key -> Route.BackupFailures
        else -> null
    }

    companion object {
        private const val EXTRA_ROUTE = "io.beebeeb.drive.extra.WIDGET_ROUTE"

        fun intent(context: Context, route: WidgetRoute): Intent =
            Intent(context, WidgetRouteActivity::class.java).putExtra(EXTRA_ROUTE, route.key)
    }
}
