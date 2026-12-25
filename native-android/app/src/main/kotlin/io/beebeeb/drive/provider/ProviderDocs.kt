package io.beebeeb.drive.provider

import android.content.Context
import android.provider.DocumentsContract
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.transfers.foldName
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import uniffi.beebeeb_uniffi.FileData
import uniffi.beebeeb_uniffi.FileProviderItemData
import uniffi.beebeeb_uniffi.FileProviderServiceHandle
import uniffi.beebeeb_uniffi.FileSortKind

/** The provider's identity in the manifest and the document id of its single root. */
internal object ProviderContract {
    const val ROOT_ID = "beebeeb"

    /**
     * The document id of the root, different for every account so a folder grant given under one account does not open
     * the next. Only a short hash of the account id leaves the app, never the id itself.
     */
    val ROOT_DOC_ID: String
        get() {
            // Also while the session is still being opened: the picker asks for the root before that.
            val user = runCatching { DriveLive.context.lastUser }.getOrNull()
            return if (user == null) "root:none" else "root:" + Integer.toHexString(user.hashCode())
        }

    fun authority(context: Context): String = context.packageName + ".documents"

    fun isRoot(documentId: String): Boolean = documentId == ROOT_DOC_ID

    /** A root id of another account or none: read as a document it does not exist. */
    fun staleRoot(documentId: String): Boolean = documentId.startsWith("root") && !isRoot(documentId)

    /** The folder behind a document id, null for the root. A root of another account is no folder: nothing is saved or moved there. */
    fun parentIdOf(documentId: String): String? {
        if (staleRoot(documentId)) throw FileNotFoundException("No such document")
        return if (isRoot(documentId)) null else documentId
    }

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

/** Items at or under the Backups root can't be added to, changed, renamed, moved or deleted from the picker. */
internal object ProviderBackups {
    private val cached = ConcurrentHashMap<String, Boolean>()

    suspend fun isProtected(c: LiveContext, service: FileProviderServiceHandle, id: String): Boolean {
        val path = ArrayList<String>()
        var at: String? = id
        while (at != null) {
            val cur: String = at
            cached[cur]?.let { known ->
                for (below in path) cached[below] = known
                return known
            }
            if (cur in path) return true
            path += cur
            val item = runCatching { c.core { service.item(cur) } }.getOrNull()
            // A folder another app has just made is not in the list on this phone yet: the server knows it.
            // Unknown there too counts as protected, or a file is taken in that Backups refuses later. Not remembered: the next question asks again.
            at = if (item != null) item.parentId else (runCatching { FileCore.of(c).current(cur) }.getOrNull() ?: return true).parentId
        }
        val top = path.last()
        val row = runCatching { onPhone(c, top) }.getOrNull() ?: runCatching { FileCore.of(c).current(top) }.getOrNull() ?: return true
        val protected = row.systemRole == "backups_root"
        for (one in path) cached[one] = protected
        return protected
    }

    /** The top folder as the list on this phone has it: known without a network too. */
    private suspend fun onPhone(c: LiveContext, top: String): FileData? {
        val store = FileCore.of(c).handles().store
        return c.core {
            val page = c.client.files().childrenPage(store, null, FileSortKind.NAME, null, 500u)
            try {
                page.records().firstOrNull { it.id == top }
            } finally {
                page.close()
            }
        }
    }
}

internal fun ULong.toLongSafe(): Long = if (this > Long.MAX_VALUE.toULong()) Long.MAX_VALUE else toLong()
