package io.beebeeb.drive.live.sharing

import android.net.Uri
import io.beebeeb.drive.core.FileRequest
import io.beebeeb.drive.core.Page
import io.beebeeb.drive.core.RequestOptions
import io.beebeeb.drive.core.RequestsService
import io.beebeeb.drive.live.LiveContext
import uniffi.beebeeb_uniffi.LinkState
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * File requests: ask for files from someone without giving them a folder. Kotlin form of the iPhone's `LiveRequests`.
 *
 * Each request's upload link carries its key, so the links stay in memory only and are cleared when the session ends.
 */
class LiveRequests(private val c: LiveContext) : RequestsService {
    private val urls = ConcurrentHashMap<String, Uri>()

    init {
        c.onClose { urls.clear() }
    }

    override suspend fun list(@Suppress("UNUSED_PARAMETER") after: String?): Page<FileRequest> {
        val app = c.webApp
        val rows = c.shares { it.fileRequests(app) }
        for (row in rows) {
            val url = row.url?.let { runCatching { Uri.parse(it) }.getOrNull() }
            if (url == null) urls.remove(row.id) else urls[row.id] = url
        }
        return Page(items = rows.map { row ->
            FileRequest(
                id = row.id,
                title = row.title,
                note = row.description,
                folder = row.targetFolderId,
                maxFiles = (row.maxFiles ?: 0uL).toInt(),
                maxBytes = row.maxTotalBytes?.toLong(),
                files = row.filesReceived.toInt(),
                bytes = row.totalBytesReceived.toLong(),
                created = unixDate(row.createdAt),
                expires = unixDate(row.expiresAt),
                closed = row.state == LinkState.REVOKED,
            )
        }, next = null)
    }

    override suspend fun create(options: RequestOptions): FileRequest {
        val app = c.webApp
        val created = c.shares {
            it.createFileRequest(
                app,
                options.title,
                options.note,
                options.folder,
                options.maxFiles?.toUInt(),
                options.maxBytes?.toULong(),
                options.expiresInSeconds?.toULong(),
            )
        }
        runCatching { Uri.parse(created.link) }.getOrNull()?.let { urls[created.shareId] = it }
        val now = Instant.now()
        return FileRequest(
            id = created.shareId,
            title = options.title,
            note = options.note,
            folder = options.folder,
            maxFiles = options.maxFiles ?: 0,
            maxBytes = options.maxBytes,
            created = now,
            expires = options.expiresInSeconds?.let { now.plusSeconds(it.toLong()) },
            closed = false,
        )
    }

    override suspend fun link(request: FileRequest): Uri? {
        if (urls[request.id] == null) list(after = null)
        return urls[request.id]
    }

    override suspend fun close(request: FileRequest) {
        c.shares { it.closeFileRequest(request.id) }
    }

    /** Hidden, not deleted: what came in through a request opens with that request's key. */
    override suspend fun remove(request: FileRequest) {
        c.http.json("POST", "/api/v1/file-requests/${request.id}/hide")
        urls.remove(request.id)
    }
}
