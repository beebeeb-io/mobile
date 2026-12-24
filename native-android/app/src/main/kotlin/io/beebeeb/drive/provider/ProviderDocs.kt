package io.beebeeb.drive.provider

import android.content.Context
import android.provider.DocumentsContract
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.transfers.foldName
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import uniffi.beebeeb_uniffi.FileProviderItemData
import uniffi.beebeeb_uniffi.FileProviderServiceHandle

/** The provider's identity in the manifest and the document id of its single root. */
internal object ProviderContract {
    const val ROOT_ID = "beebeeb"
    const val ROOT_DOC_ID = "root"

    fun authority(context: Context): String = context.packageName + ".documents"

    fun isRoot(documentId: String): Boolean = documentId == ROOT_DOC_ID

    fun parentIdOf(documentId: String): String? = if (isRoot(documentId)) null else documentId

    /** Tells the Files app that the list of [parentId] changed. */
    fun notifyChildren(context: Context, parentId: String?) {
        runCatching {
            val parent = parentId ?: ROOT_DOC_ID
            val uri = DocumentsContract.buildChildDocumentsUri(authority(context), parent)
            context.contentResolver.notifyChange(uri, null)
        }
    }
}

/** A name that already exists in the target folder gives the Files app the words "Two versions". */
internal object ProviderConflicts {
    suspend fun check(
        c: LiveContext,
        service: FileProviderServiceHandle,
        parentId: String?,
        name: String,
        exceptId: String?,
    ) {
        val target = foldName(name)
        if (target.isEmpty()) throw FileNotFoundException("Two versions")
        val siblings = c.core { service.children(parentId) }
        if (siblings.any { it.id != exceptId && foldName(it.name) == target }) {
            throw FileNotFoundException("Two versions")
        }
        if (ProviderWrites.pendingChildren(parentId).any { it.id != exceptId && foldName(it.name) == target }) {
            throw FileNotFoundException("Two versions")
        }
    }
}

/** Items at or under the Backups root can't be renamed, moved or deleted from the picker. */
internal object ProviderBackups {
    private val cached = ConcurrentHashMap<String, Boolean>()

    suspend fun isProtected(c: LiveContext, service: FileProviderServiceHandle, id: String): Boolean {
        cached[id]?.let { return it }
        var at: String? = id
        var top = id
        val seen = HashSet<String>()
        while (at != null) {
            val cur: String = at ?: break
            if (!seen.add(cur)) break
            val item = runCatching { c.core { service.item(cur) } }.getOrNull() ?: break
            top = item.id
            at = item.parentId
        }
        val protected = runCatching {
            val d = FileCore.of(c).current(top)
            d.systemRole == "backups_root"
        }.getOrDefault(false)
        cached[id] = protected
        if (top != id) cached[top] = protected
        return protected
    }
}

internal fun ULong.toLongSafe(): Long = if (this > Long.MAX_VALUE.toULong()) Long.MAX_VALUE else toLong()
