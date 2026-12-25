package io.beebeeb.drive.provider

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract

/**
 * The switch of DA-0746: turns the provider component on and off without killing the app and tells the system's
 * file picker that the roots changed. The settings screen calls this and opens the Files app at [rootDocumentUri].
 */
internal object ProviderSwitch {
    fun setEnabled(context: Context, on: Boolean) {
        val app = context.applicationContext
        val component = ComponentName(app, BeebeebDocumentsProvider::class.java)
        val state = if (on) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        app.packageManager.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
        app.contentResolver.notifyChange(rootDocumentUri(app), null)
        app.contentResolver.notifyChange(rootsUri(app), null)
    }

    fun isEnabled(context: Context): Boolean {
        val app = context.applicationContext
        val component = ComponentName(app, BeebeebDocumentsProvider::class.java)
        return app.packageManager.getComponentEnabledSetting(component) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }

    fun rootsUri(context: Context): Uri =
        DocumentsContract.buildRootsUri(ProviderContract.authority(context.applicationContext))

    fun rootDocumentUri(context: Context): Uri {
        val app = context.applicationContext
        return DocumentsContract.buildDocumentUri(ProviderContract.authority(app), ProviderContract.ROOT_DOC_ID)
    }
}
