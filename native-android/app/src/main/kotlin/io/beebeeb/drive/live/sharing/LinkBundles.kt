package io.beebeeb.drive.live.sharing

import android.net.Uri
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.DriveError.Kind
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.LinkOptions
import io.beebeeb.drive.core.LinkPreparing
import io.beebeeb.drive.core.ShareLink
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.toDriveError
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import uniffi.beebeeb_uniffi.BundleItemFfi
import uniffi.beebeeb_uniffi.CreateLinkFlow
import uniffi.beebeeb_uniffi.CreatedLinkData
import uniffi.beebeeb_uniffi.FileKeyHandle
import uniffi.beebeeb_uniffi.LinkStepFfi
import uniffi.beebeeb_uniffi.MasterKeyHandle
import uniffi.beebeeb_uniffi.OwnerFileKey

/**
 * Links that hold more than one file (DA-0403, DA-0602): a folder link on a server without shared folders, and the
 * link of several files chosen in a list. Both are a bundle made by core's create-link flow; the key handles stay
 * inside the flow, and the master key handle is closed after the flow is done.
 */
internal class LinkBundler(private val c: io.beebeeb.drive.live.LiveContext, private val links: LiveLinks) {
    private val core: FileCore = FileCore.of(c)

    /** The files in the folder as they are now, in one bundle. */
    suspend fun snapshot(folder: FileID, hours: UInt?, opens: UInt?, passphrase: String?): CreatedLinkData {
        val master = c.masterKeyOrLocked()
        val items = mutableListOf<BundleItemFfi>()
        val owners = mutableListOf<OwnerFileKey>()
        try {
            links.eachFile(folder) { row ->
                if (items.size >= MAX_FILES) {
                    throw DriveError(Kind.Refused, "A link covers up to 256 files. This folder has more.", "too_many_files")
                }
                items += bundleItem(master, owners, row.id, row.nameEncrypted, items.size)
            }
            if (items.isEmpty()) throw DriveError(Kind.Refused, "Nothing to share yet.", "empty")
            return runBundle(master, items, hours, opens, passphrase)
        } finally {
            for (item in items) runCatching { item.destroy() }
            for (owner in owners) runCatching { owner.destroy() }
            runCatching { master.close() }
        }
    }

    /** Several chosen files, none of them a folder, in one bundle. Folders are refused: they are shared one at a time. */
    suspend fun several(ids: List<FileID>, options: LinkOptions): ShareLink {
        val unique = ids.distinct()
        if (unique.isEmpty()) throw DriveError(Kind.Refused, "Nothing to share yet.", "empty")
        if (unique.size > MAX_FILES) {
            throw DriveError(Kind.Refused, "A link covers up to 256 files. This folder has more.", "too_many_files")
        }
        // The web page does not honour "Can view" yet: better no link than one that offers a download.
        if (!options.canDownload) {
            throw DriveError(Kind.Refused, "A view-only link isn't available yet. Choose Can download to make a link.")
        }
        val passphrase = options.passphrase
        if (passphrase != null && passphrase.trim().length < 4) {
            throw DriveError(Kind.Refused, "The password needs at least 4 characters.")
        }
        val hours = options.expiresInHours?.let {
            if (it <= 0) throw DriveError(Kind.Refused, "The end date isn't right.", "invalid_expiry")
            it.toUInt()
        }
        val opens = options.maxOpens?.let {
            if (it <= 0) throw DriveError(Kind.Refused, "The number of opens isn't right.", "invalid_opens")
            it.toUInt()
        }
        val files = unique.map { core.current(it) }
        if (files.any { it.isFolder }) {
            throw DriveError(
                Kind.Refused,
                "Folders can't be shared in a link with other files. Share them one at a time.",
                "folder_in_multi",
            )
        }
        for (file in files) links.shareable(file)
        val job = currentCoroutineContext()[Job]
        val created: CreatedLinkData = withContext(NonCancellable) {
            val master = c.masterKeyOrLocked()
            val items = mutableListOf<BundleItemFfi>()
            val owners = mutableListOf<OwnerFileKey>()
            try {
                links.preparingFlow.value = LinkPreparing(0, 1)
                for (file in files) {
                    items += bundleItem(master, owners, file.id, file.nameEncrypted, items.size)
                }
                runBundle(master, items, hours, opens, passphrase)
            } finally {
                links.preparingFlow.value = null
                for (item in items) runCatching { item.destroy() }
                for (owner in owners) runCatching { owner.destroy() }
                runCatching { master.close() }
            }
        }
        if (job != null && !job.isActive) {
            withContext(NonCancellable) {
                runCatching { c.shares { shares -> shares.revokeLink(created.shareId) } }
            }
            throw CancellationException("cancelled")
        }
        links.marksChanged(unique.first())
        val now = Instant.now()
        return ShareLink(
            id = created.shareId,
            item = null,
            url = runCatching { Uri.parse(created.link) }.getOrNull(),
            state = ShareLink.State.Active,
            created = now,
            expires = options.expiresInHours?.let { now.plusSeconds(it * 3600L) },
            maxOpens = options.maxOpens,
            opens = 0,
            hasPassphrase = passphrase != null,
            label = "Shared files",
            role = null,
            maxBytes = null,
            paused = false,
            canDownload = true,
            isBundle = true,
        )
    }

    /** One file's key in the bundle: the owner's key for a sealed name, else the key core derives for this phone. */
    private suspend fun bundleItem(
        master: MasterKeyHandle,
        owners: MutableList<OwnerFileKey>,
        id: FileID,
        nameEncrypted: String,
        index: Int,
    ): BundleItemFfi {
        // A name from before names were sealed has no key convention to find: core derives it.
        val key: FileKeyHandle = if (nameEncrypted.startsWith("{")) {
            val owner: OwnerFileKey = try {
                master.ownerFileKeyForName(id, nameEncrypted)
            } catch (e: CancellationException) { throw e } catch (_: Throwable) { throw links.unshareable() }
            owners += owner
            owner.key
        } else {
            try {
                master.deriveFileKey(id.toByteArray(Charsets.UTF_8))
            } catch (e: CancellationException) { throw e } catch (_: Throwable) { throw links.unshareable() }
        }
        return BundleItemFfi(id, index.toUInt(), key)
    }

    private suspend fun runBundle(
        master: MasterKeyHandle, items: List<BundleItemFfi>, hours: UInt?, opens: UInt?, passphrase: String?,
    ): CreatedLinkData {
        val flow = try {
            CreateLinkFlow.bundle(c.webApp, items, master, hours, opens, passphrase)
        } catch (e: CancellationException) { throw e } catch (e: Throwable) { throw shareError(e) }
        try {
            var request = try {
                flow.start()
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { throw shareError(e) }
            while (true) {
                currentCoroutineContext().ensureActive()
                val answer = c.send(request)
                val step = try {
                    flow.onResponse(answer)
                } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                    if (answer.status.toInt() in 200..299) throw shareError(e)
                    throw shareError(answer.toDriveError())
                }
                when (step) {
                    is LinkStepFfi.Send -> request = step.request
                    is LinkStepFfi.Created -> return CreatedLinkData(step.shareId, step.link, step.display, 0u)
                }
            }
        } finally { runCatching { flow.close() } }
    }

    private companion object {
        const val MAX_FILES = 256
    }
}
