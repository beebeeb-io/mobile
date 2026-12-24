package io.beebeeb.drive

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * A link about the account (from an email, a browser or another app) handed to the app without a window of its own: such a link holds a
 * token, and Android writes to disk what an activity of a kept task was started with. Shows nothing and finishes at once. [MainActivity]
 * takes the account links itself; a piece that wants a link through here adds this activity to the manifest.
 */
class LinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val view = intent
        val data = view.data
        if (view.action == Intent.ACTION_VIEW && data != null && ours(data.scheme, data.host)) {
            (application as DriveApp).gate.open(view)
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
        finish()
    }

    private fun ours(scheme: String?, host: String?): Boolean {
        val s = scheme?.lowercase()
        val h = host?.lowercase()
        return s == "beebeeb-drive" || (s == "https" && h != null && h in HOSTS)
    }

    private companion object {
        val HOSTS = setOf("app.beebeeb.io", "localhost")
    }
}
