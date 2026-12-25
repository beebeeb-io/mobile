package io.beebeeb.drive.live.transfers

import android.webkit.MimeTypeMap
import io.beebeeb.drive.core.DriveError.Kind
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.toDriveError
import java.io.File
import kotlinx.coroutines.CancellationException
import uniffi.beebeeb_uniffi.FileData
import uniffi.beebeeb_uniffi.FileSortKind
import uniffi.beebeeb_uniffi.keepBothName
import io.beebeeb.drive.core.FileID

/** A name folded for comparing: two names that differ only in case or space are the same on the phone. */
internal fun foldName(name: String): String = name.trim().lowercase()

/** The version a staged new version was made from, from `v/<id>.<base>/<name>`. */
internal fun baseOf(path: String): Int? {
    val segment = path.split('/').getOrNull(1) ?: return null
    return segment.substringAfter('.', "").toIntOrNull()
}

internal fun mimeOf(name: String): String? {
    val ext = name.substringAfterLast('.', "").lowercase()
    if (ext.isEmpty()) return null
    val known = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    if (known != null) return known
    return when (ext) {
        "md", "markdown" -> "text/markdown"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        else -> null
    }
}

/** What the folder holds and the names in it: the store's children, the uploads on their way, and the choices held. */
internal class UploadLookup(private val c: LiveContext, private val staging: UploadStaging) {
    suspend fun siblings(folder: FileID?): List<FileData> {
        val store = c.openStore()
        return c.core {
            val files = c.client.files()
            val all = mutableListOf<FileData>()
            var after: String? = null
            do {
                val page = files.childrenPage(store, folder, FileSortKind.NAME, after, 500u.toUShort())
                try {
                    all += page.records()
                    after = page.nextCursor()
                } finally {
                    page.close()
                }
            } while (after != null)
            all
        }
    }

    /** The existing file of this folder that has [name], or null. */
    suspend fun clash(name: String, folder: FileID?): FileID? {
        val folded = foldName(name)
        return try {
            siblings(folder).firstOrNull { !it.isFolder && !it.isTrashed && foldName(it.name) == folded }?.id
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /** Every name that already counts in [folder]: the store's, those uploading, and the ones held for a choice. */
    suspend fun taken(folder: FileID?, records: UploadRecords?, exclude: String?, extra: List<String> = emptyList()): List<String> {
        val names = mutableListOf<String>()
        val siblings = try {
            siblings(folder)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
        names += siblings.filter { !it.isTrashed }.map { it.name }
        names += extra
        if (records != null) {
            names += records.held().filter { it.folder == folder && it.path != exclude }.map { it.name }
            names += records.waiting().filter { it.parent == folder && it.path != exclude }.map { it.name }
        }
        return names
    }

    /** Core's keep-both name for [folder]; when an upload on its way holds that name too, the next free one. */
    suspend fun keepBoth(folder: FileID?, name: String, taken: List<String>): String {
        val fromCore = try {
            val store = c.openStore()
            c.core { c.client.files().keepBothNameIn(store, folder, name, false) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            name
        }
        if (taken.none { foldName(it) == foldName(fromCore) }) return fromCore
        return keepBothName(name, false, taken)
    }

    /** [folder], or null (Files itself) when it is in Trash or gone. Throws when the server cannot be asked. */
    suspend fun usable(folder: FileID?): FileID? {
        if (folder == null) return null
        return try {
            val body = c.http.json("GET", "/api/v1/files/$folder")
            val trashed = body.optBoolean("isTrashed", body.optBoolean("is_trashed", false))
            if (trashed) null else folder
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val err = e.toDriveError()
            if (err.kind == Kind.NotFound || err.kind == Kind.Refused) null else throw err
        }
    }

    /** Whether a file is still there (true), there but in Trash (true), or gone (null). */
    suspend fun trashed(fileId: FileID): Boolean? = try {
        val data = c.core { c.client.files().get(fileId) }
        data.isTrashed
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        val err = e.toDriveError()
        if (err.kind == Kind.NotFound) null else true
    }

    /** Removes staged files no waiting entry and no held choice points at. */
    fun sweep(account: String, records: UploadRecords) {
        val referenced = (records.waiting().map { it.path } + records.held().map { it.path }).toSet()
        val root = staging.sources(account)
        for (kind in listOf("n", "v")) {
            val dir = File(root, kind)
            val subs = dir.listFiles() ?: continue
            for (sub in subs) {
                val name = sub.listFiles()?.firstOrNull()?.name
                val rel = "$kind/${sub.name}/$name"
                if (name == null || rel !in referenced) runCatching { sub.deleteRecursively() }
            }
        }
    }
}
