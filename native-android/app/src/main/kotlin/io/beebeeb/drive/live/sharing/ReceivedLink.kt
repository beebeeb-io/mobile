package io.beebeeb.drive.live.sharing

import android.net.Uri
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.DriveError.Kind
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.ReceivedLink
import io.beebeeb.drive.live.DriveErrors
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.KindOf
import io.beebeeb.drive.live.toDriveError
import io.beebeeb.drive.live.transfers.LiveTransfers
import io.beebeeb.drive.live.transfers.checkAllowed
import io.beebeeb.drive.live.transfers.uploadFile
import kotlinx.coroutines.CancellationException
import uniffi.beebeeb_uniffi.LinkState
import uniffi.beebeeb_uniffi.ReceivedLinkData
import uniffi.beebeeb_uniffi.ReceivedLinkHandle
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A link someone sent, opened and saved. The secret part of the link (after `#`) is used in memory only: it is never
 * written down, never put in a log or in history, and the web address that carries it is built only when asked.
 *
 * Opened links are kept by token for the life of the session; core holds the key and passphrase that save them. A
 * downloaded file stays in the app's private cache only until the upload took it or the session ends.
 */
class ReceivedLinks(private val c: LiveContext) {
    private val received: MutableMap<String, ReceivedLinkHandle> = HashMap()
    private val fetched = ConcurrentHashMap<String, File>()
    /** The app's one upload queue. A second one would write over its records. */
    private val transfers: LiveTransfers get() = DriveLive.services.transfers as LiveTransfers

    init {
        // A save cut off by the app being ended leaves its readable copy behind.
        runCatching { cacheRoot().deleteRecursively() }
        c.onClose {
            clearAll()
            runCatching { cacheRoot().deleteRecursively() }
        }
        c.onSignOut("saved links", needsServer = false) {
            clearAll()
            val root = cacheRoot()
            !root.exists() || root.deleteRecursively()
        }
    }

    fun webURL(token: String, secret: String?): Uri {
        val base = c.webApp.trimEnd('/') + "/s/" + Uri.encode(token)
        if (secret == null) return Uri.parse(base)
        return Uri.parse("$base#key=$secret")
    }

    suspend fun openReceived(token: String, secret: String?, passphrase: String?): ReceivedLink {
        val pair = try {
            c.core {
                val handle = c.client.receivedLink(token, secret)
                try {
                    handle to handle.open(passphrase)
                } catch (e: Throwable) {
                    runCatching { handle.close() }
                    throw e
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val mapped = shareError(e)
            if (mapped.code == "wrong_password") {
                throw DriveError(Kind.NeedsPassword, "That passphrase isn't right.", "wrong_password")
            }
            throw mapped
        }
        val handle = pair.first
        val data: ReceivedLinkData = pair.second
        fun drop() {
            runCatching { handle.close() }
        }
        if (data.state == LinkState.EXPIRED) {
            drop()
            throw DriveError(Kind.NotFound, "This link has expired.", "expired")
        }
        if (data.state != LinkState.ACTIVE) {
            drop()
            throw DriveError(Kind.NotFound, "This link is no longer available.", "revoked")
        }
        if (data.needsPassphrase && passphrase == null) {
            drop()
            throw DriveError(Kind.NeedsPassword, "This link needs a passphrase.", "passphrase_required")
        }
        if (data.isBundle) {
            drop()
            return ReceivedLink(
                token = token,
                name = "Shared files",
                size = 0L,
                kind = FileKind.Folder,
                expires = unixDate(data.expiresAt),
                browserURL = webURL(token, secret),
            )
        }
        val name = data.name
        if (name == null) {
            drop()
            throw DriveError(
                Kind.Unreadable,
                "The key in this link is missing or wrong. Ask for the whole link.",
                "unreadable",
            )
        }
        synchronized(received) {
            received.put(token, handle)?.let { old -> runCatching { old.close() } }
        }
        return ReceivedLink(
            token = token,
            name = name,
            size = (data.sizeBytes ?: 0uL).toLong(),
            kind = KindOf.of(name, data.mimeType),
            expires = unixDate(data.expiresAt),
        )
    }

    suspend fun save(link: ReceivedLink, to: FileID?): FileItem {
        c.storeOrLocked()
        val earlier = fetched[link.token]?.takeIf { it.isFile }
        val file = if (earlier != null) {
            earlier
        } else {
            fetch(link).also { fetched[link.token] = it }
        }
        // The uploads take over a copy: after a lock or a lost connection the next try still has the file.
        val copies = File(cacheRoot(), UUID.randomUUID().toString())
        if (!copies.mkdirs()) throw storageError()
        try {
            val copy = File(copies, file.name)
            try {
                file.copyTo(copy, overwrite = true)
            } catch (_: IOException) {
                throw storageError()
            } catch (e: SecurityException) {
                throw storageError()
            }
            val item = try {
                transfers.uploadFile(copy, to)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                throw shareError(e)
            }
            fetched.remove(link.token)
            runCatching { file.parentFile?.deleteRecursively() }
            return item
        } finally {
            runCatching { copies.deleteRecursively() }
        }
    }

    private suspend fun fetch(link: ReceivedLink): File {
        val handle: ReceivedLinkHandle = synchronized(received) { received[link.token] }
            ?: throw DriveError(Kind.NotFound, "Open the link again.", "not_open")
        val root = cacheRoot()
        if (!root.exists() && !root.mkdirs()) throw storageError()
        val directory = File(root, UUID.randomUUID().toString())
        if (!directory.exists() && !directory.mkdirs()) throw storageError()
        val userId = c.userId
        try {
            // Saving can use up a one-time link: an account that may not upload is told first.
            transfers.checkAllowed()
            val path = c.core { handle.download(directory.absolutePath) }
            // Signed out meanwhile: nothing readable stays.
            if (userId == null || userId != c.userId) throw DriveErrors.silent
            val canonicalDir = try {
                directory.canonicalFile
            } catch (_: IOException) {
                throw storageError()
            }
            val file = try {
                File(path).canonicalFile
            } catch (_: IOException) {
                throw storageError()
            }
            if (!file.path.startsWith(canonicalDir.path + File.separator) || !file.isFile) {
                throw DriveError(Kind.Other, DriveErrors.wentWrong, "protocol")
            }
            return file
        } catch (e: Throwable) {
            runCatching { directory.deleteRecursively() }
            if (e is CancellationException) throw e
            throw if (e is DriveError) e else shareError(e)
        }
    }

    private fun cacheRoot(): File = File(c.app.cacheDir, "received")

    private fun storageError(): DriveError =
        DriveError(Kind.Other, "Couldn't read or write on this phone.", "storage")

    private fun clearAll() {
        synchronized(received) {
            for (handle in received.values) runCatching { handle.close() }
            received.clear()
        }
        fetched.clear()
    }
}
