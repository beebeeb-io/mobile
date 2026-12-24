package io.beebeeb.drive.provider

import android.content.Context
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
                if (bound !== c) {
                    bound = c
                    c.onOpen { app.contentResolver.notifyChange(ProviderSwitch.rootsUri(app), null) }
                    c.onClose {
                        close()
                        app.contentResolver.notifyChange(ProviderSwitch.rootsUri(app), null)
                    }
                    c.onSignOut("file-provider", needsServer = false) {
                        ProviderWrites.clearAccount(currentUser)
                        ProviderWrites.forget()
                        close()
                        app.contentResolver.notifyChange(ProviderSwitch.rootsUri(app), null)
                        true
                    }
                    c.onRevoked { account ->
                        ProviderWrites.clearAccount(account)
                        close()
                        app.contentResolver.notifyChange(ProviderSwitch.rootsUri(app), null)
                    }
                }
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
