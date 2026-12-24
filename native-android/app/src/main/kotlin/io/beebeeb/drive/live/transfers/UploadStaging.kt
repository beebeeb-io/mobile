package io.beebeeb.drive.live.transfers

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.DriveError.Kind
import io.beebeeb.drive.core.UploadSource
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.system.FreeSpace
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The errors an upload row shows, in the words the screens share. */
internal object UploadErrors {
    fun gone(): DriveError = DriveError(Kind.NotFound, "The file is no longer on this phone. Add it again.", "upload_gone")

    fun locked(): DriveError = DriveError(Kind.Locked, "Unlock Beebeeb to upload.", "locked")

    fun offline(): DriveError = DriveError(Kind.Offline, "You are offline.", "offline")

    fun failed(): DriveError = DriveError(Kind.Other, "This upload failed. Try again.", "upload_failed")

    fun clash(): DriveError = DriveError(Kind.Conflict, "Two versions, choose one.", "upload_clash")

    fun storageFull(): DriveError = DriveError(Kind.StorageFull, "Your storage is full.", "quota")

    fun updateNeeded(): DriveError = DriveError(Kind.UpdateNeeded, "Update Beebeeb to keep uploading.", "update_needed")

    fun needsPlan(): DriveError = DriveError(Kind.NeedsPlan, "You need a plan for this.", "plan")

    fun readOnly(): DriveError = DriveError(Kind.ReadOnly, "Uploads are paused on this account.", "read_only")

    fun unreadable(name: String): DriveError = DriveError(Kind.Other, "Couldn't read $name.", "unreadable")

    fun moved(): DriveError =
        DriveError(Kind.Conflict, "This file changed since you were asked. Look at it again and choose.", "moved")

    fun waiting(name: String): DriveError =
        DriveError(Kind.Other, "$name is waiting in your uploads and appears when it is sent.", "waiting")

    fun notCreated(): DriveError = DriveError(Kind.Other, "The file could not be created. Try again.", "not_created")

    fun someoneElse(): DriveError = DriveError(
        Kind.Conflict,
        "Someone else added this file, so it can't be changed here. Save your text as a new file.",
        "someone_else",
    )
}

/**
 * Core's staging place for uploads: `staging/uploads/sources/` in the account's private folder. Every file of another
 * app and every new version is first copied here, under `n/<id>/<name>` for a new file and `v/<id>.<base>/<name>` for a
 * new version of the file at version `<base>`.
 */
internal class UploadStaging(private val c: LiveContext) {
    fun sources(userId: String): File = File(uploadRoot(userId), "sources").also { it.mkdirs() }

    fun file(userId: String, path: String): File = File(sources(userId), path)

    /** Copies [source] in. Answers the relative path and the clean name it was stored under. */
    suspend fun stage(userId: String, source: UploadSource): Pair<String, String> = withContext(Dispatchers.IO) {
        if (source is UploadSource.Photo) throw UploadErrors.gone()
        val raw = nameOf(source)
        val name = safeName(raw)
        val rel = "n/${UUID.randomUUID()}/$name"
        val target = file(userId, rel)
        target.parentFile?.mkdirs()
        try {
            when (source) {
                is UploadSource.Data -> target.writeBytes(source.data)
                is UploadSource.File -> try {
                    copyUri(source.url, target, name)
                } catch (_: IOException) {
                    throw failed(target, name)
                }
                is UploadSource.Picked -> try {
                    copyPicked(source, target)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DriveError) {
                    throw e
                } catch (_: IOException) {
                    throw failed(target, name)
                }
                is UploadSource.Photo -> throw UploadErrors.gone()
            }
        } catch (e: Throwable) {
            target.parentFile?.let { runCatching { it.deleteRecursively() } }
            throw e
        }
        rel to name
    }

    /** Deletes the staged file and the folder that holds only it. Anything else is left alone. */
    fun discard(userId: String, path: String) {
        val dir = folderOf(userId, path) ?: return
        runCatching { dir.deleteRecursively() }
    }

    /** Turns a staged new file into the new version of [base]; answers its new relative path. */
    suspend fun markVersion(userId: String, path: String, base: Int): String = move(userId, path, "v", base)

    /** Turns a staged new version back into a new file; answers its new relative path. */
    suspend fun markNew(userId: String, path: String): String = move(userId, path, "n", null)

    fun nameOf(source: UploadSource): String = when (source) {
        is UploadSource.Data -> source.name
        is UploadSource.Picked -> source.name
        is UploadSource.File -> displayName(source.url)
        is UploadSource.Photo -> "photo"
    }

    private suspend fun move(userId: String, path: String, kind: String, base: Int?): String = withContext(Dispatchers.IO) {
        val parts = path.split('/')
        val ok = parts.size == 3 && (parts[0] == "n" || parts[0] == "v") && parts[2].isNotEmpty()
        if (!ok) throw UploadErrors.gone()
        val id = parts[1].substringBefore('.')
        val name = parts[2]
        val target = if (base == null) "$kind/$id/$name" else "$kind/$id.$base/$name"
        if (target == path) return@withContext target
        val from = file(userId, path)
        val to = file(userId, target)
        to.parentFile?.mkdirs()
        if (!from.renameTo(to)) {
            from.copyTo(to, overwrite = true)
            from.delete()
        }
        val old = folderOf(userId, path)
        if (old != null && old != to.parentFile) runCatching { old.deleteRecursively() }
        target
    }

    private fun folderOf(userId: String, path: String): File? {
        val parts = path.split('/')
        if (parts.size < 3) return null
        if (parts[0] != "n" && parts[0] != "v") return null
        return File(File(sources(userId), parts[0]), parts[1])
    }

    private fun uploadRoot(userId: String): File =
        File(File(File(c.app.filesDir, "drive"), userId), "staging/uploads").also { it.mkdirs() }

    private fun copyUri(uri: Uri, target: File, name: String) {
        val input = try {
            c.app.contentResolver.openInputStream(uri)
        } catch (_: Throwable) {
            null
        } ?: throw UploadErrors.unreadable(name)
        input.use { source -> target.outputStream().use { sink -> source.copyTo(sink) } }
    }

    private suspend fun copyPicked(source: UploadSource.Picked, target: File) {
        val original = source.load()
        // Mostly in the app's own storage already: moved, not copied.
        if (!original.renameTo(target)) {
            original.inputStream().use { input -> target.outputStream().use { sink -> input.copyTo(sink) } }
            runCatching { original.delete() }
        }
        val parent = original.parentFile
        if (parent != null && parent.name != "camera" && parent.list()?.isEmpty() == true) runCatching { parent.delete() }
    }

    /** Says that the phone is full when that is why the copy failed. */
    private fun failed(target: File, name: String): DriveError {
        val free = target.parentFile?.let { FreeSpace.on(it) }
        return if (free != null && free < (50L shl 20)) {
            DriveError(DriveError.Kind.Other, "There isn't enough space on this phone to prepare $name.", "phone_full")
        } else {
            UploadErrors.unreadable(name)
        }
    }

    private fun displayName(uri: Uri): String {
        var found: String? = null
        try {
            c.app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) found = cursor.getString(index)
                }
            }
        } catch (_: Throwable) {
        }
        val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        return found?.takeIf { it.isNotBlank() } ?: fallback
    }

    companion object {
        fun safeName(raw: String): String {
            var name = raw.replace('/', '_').replace("\u0000", "_").trim()
            if (name == "." || name == "..") name = "file"
            if (name.isEmpty()) name = "file"
            if (name.length > 255) name = name.substring(0, 255)
            return name
        }
    }
}
