package io.beebeeb.drive.provider

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.SyncDevice
import java.util.concurrent.Semaphore
import uniffi.beebeeb_uniffi.DomainNotifierCallback
import uniffi.beebeeb_uniffi.FileProviderServiceHandle

/** Keeps core's file provider service open for the signed-in account and signals the picker when it changes. */
internal object ProviderHub {
    private val gate = Semaphore(1)
    private val lock = Any()
    private var bound: LiveContext? = null
    private var userId: String? = null
    private var handle: FileProviderServiceHandle? = null

    /**
     * What opening, closing and signing out mean for the Files app. From the start of the app: another app can hold a grant from an
     * earlier run while nobody opened a file through the provider in this one.
     */
    fun follow(context: Context, c: LiveContext) {
        val app = context.applicationContext
        fun rootsChanged() {
            runCatching { app.contentResolver.notifyChange(ProviderSwitch.rootsUri(app), null) }
        }
        c.onOpen { rootsChanged() }
        c.onClose {
            close()
            rootsChanged()
        }
        // A device that was signed out runs these too.
        c.onSignOut("file-provider", needsServer = false) {
            c.userId?.let { ProviderWrites.clearAccount(it) }
            ProviderWrites.forget()
            close()
            revokeGrants(app)
            rootsChanged()
            true
        }
    }

    suspend fun service(context: Context, c: LiveContext): FileProviderServiceHandle {
        val currentUser = c.userId ?: error("Locked")
        val app = context.applicationContext
        gate.acquire()
        try {
            synchronized(lock) {
                val existing = handle
                if (existing != null && bound === c && userId == currentUser) return existing
                runCatching { existing?.close() }
                handle = null
                userId = null
                bound = c
            }
            val notifier = object : DomainNotifierCallback {
                override fun signalWorkingSet(): Boolean {
                    runCatching {
                        val uri = DocumentsContract.buildRootsUri(ProviderContract.authority(app))
                        app.contentResolver.notifyChange(uri, null)
                    }
                    return true
                }
            }
            val created = c.core {
                c.client.fileProvider(
                    c.storePath(currentUser),
                    SyncDevice.id(c),
                    notifier,
                    "mobile_extension",
                )
            }
            synchronized(lock) {
                val raced = handle
                if (raced != null) {
                    runCatching { created.close() }
                    return raced
                }
                handle = created
                userId = currentUser
            }
            return created
        } finally {
            gate.release()
        }
    }

    /** Takes back every folder and file grant another app was given under the account that is leaving. */
    private fun revokeGrants(app: Context) {
        runCatching {
            val base = Uri.parse("content://" + ProviderContract.authority(app) + "/")
            app.revokeUriPermission(base, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }

    fun close() {
        if (!gate.tryAcquire()) return
        try {
            synchronized(lock) {
                runCatching { handle?.close() }
                handle = null
                userId = null
            }
        } finally {
            gate.release()
        }
    }
}
