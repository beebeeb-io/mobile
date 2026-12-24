package io.beebeeb.drive.areas.shared

import android.content.res.Resources
import io.beebeeb.drive.R
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FilesService
import io.beebeeb.drive.core.FileRequest
import io.beebeeb.drive.core.FolderRole
import io.beebeeb.drive.core.Invite
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.ShareLink
import io.beebeeb.drive.core.ShareMember
import io.beebeeb.drive.core.SharedWithMe
import io.beebeeb.drive.kit.dayText
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.opening
import io.beebeeb.drive.kit.symbol
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.AkIcon
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException

/** How the Shared lists are ordered, from DA-0404. Server order means newest first as it came in. */
enum class SharedSort { Modified, Name, Size, Kind }

/** Normal is the order that belongs to the sort (A to Z, newest first, largest first); Reverse is the other one. */
enum class SortOrder { Normal, Reverse }

/** A share done by me: the invites for one item together, with the names of the people it went to. */
data class SharedGroup(
    val itemID: FileID?,
    val name: String,
    val isFolder: Boolean,
    val people: List<String>,
    val pending: Boolean,
    val invites: List<Invite>,
    val created: Instant?,
)

fun defaultOrder(sort: SharedSort): SortOrder = SortOrder.Normal

fun sortLabelRes(sort: SharedSort): Int = when (sort) {
    SharedSort.Modified -> R.string.shared_date_changed
    SharedSort.Name -> R.string.shared_name
    SharedSort.Size -> R.string.shared_size
    SharedSort.Kind -> R.string.shared_type
}

/** The two order words under Order follow the sort, as DA-0404 says. */
fun orderLabelRes(sort: SharedSort, order: SortOrder): Int = when (sort) {
    SharedSort.Modified -> if (order == SortOrder.Reverse) R.string.shared_oldest_first else R.string.shared_newest_first
    SharedSort.Name, SharedSort.Kind -> if (order == SortOrder.Reverse) R.string.shared_z_to_a else R.string.shared_a_to_z
    SharedSort.Size -> if (order == SortOrder.Reverse) R.string.shared_smallest_first else R.string.shared_largest_first
}

private data class Sortable<T>(
    val value: T,
    val name: String,
    val isFolder: Boolean,
    val size: Long,
    val time: Instant?,
    val kind: String,
    val index: Int,
)

private fun <T> sortRows(
    items: List<T>,
    sort: SharedSort,
    order: SortOrder,
    foldersFirst: Boolean,
    name: (T) -> String,
    isFolder: (T) -> Boolean,
    size: (T) -> Long,
    time: (T) -> Instant?,
    kind: (T) -> String,
): List<T> {
    val rows = items.mapIndexed { i, v ->
        Sortable(
            value = v,
            name = name(v).lowercase(),
            isFolder = isFolder(v),
            size = size(v),
            time = time(v),
            kind = kind(v).lowercase(),
            index = i,
        )
    }
    val byKind: Comparator<Sortable<T>> = when (sort) {
        SharedSort.Modified -> compareBy { it.index }
        SharedSort.Name -> compareBy { it.name }
        SharedSort.Size -> compareByDescending { it.size }
        SharedSort.Kind -> compareBy<Sortable<T>> { if (it.isFolder) 0 else 1 }.thenBy { it.kind }.thenBy { it.name }
    }
    val ordered = if (order == SortOrder.Reverse) rows.sortedWith(byKind.reversed()) else rows.sortedWith(byKind)
    val top = if (foldersFirst && sort != SharedSort.Kind) {
        ordered.sortedWith(compareByDescending<Sortable<T>> { it.isFolder })
    } else {
        ordered
    }
    return top.map { it.value }
}

fun sortWithMe(items: List<SharedWithMe>, sort: SharedSort, order: SortOrder, foldersFirst: Boolean): List<SharedWithMe> =
    sortRows(
        items = items,
        sort = sort,
        order = order,
        foldersFirst = foldersFirst,
        name = { it.item.name },
        isFolder = { it.item.isFolder },
        size = { it.item.size },
        time = { it.item.modified },
        kind = { it.item.kind.name },
    )

fun sortLinks(items: List<ShareLink>, sort: SharedSort, order: SortOrder, foldersFirst: Boolean): List<ShareLink> =
    sortRows(
        items = items,
        sort = sort,
        order = order,
        foldersFirst = foldersFirst,
        name = { linkName(it, null) },
        isFolder = { linkIsFolder(it) },
        size = { it.item?.size ?: it.usedBytes },
        time = { it.item?.modified ?: it.created },
        kind = { it.item?.kind?.name ?: if (linkIsFolder(it)) "folder" else "link" },
    )

fun sortGroups(items: List<SharedGroup>, sort: SharedSort, order: SortOrder, foldersFirst: Boolean): List<SharedGroup> =
    sortRows(
        items = items,
        sort = sort,
        order = order,
        foldersFirst = foldersFirst,
        name = { it.name },
        isFolder = { it.isFolder },
        size = { 0L },
        time = { it.created },
        kind = { if (it.isFolder) "folder" else "file" },
    )

fun groupKey(group: SharedGroup): String = "g:" + (group.itemID ?: group.name)

fun linkIsFolder(link: ShareLink): Boolean = link.item?.isFolder == true || link.role != null

fun linkExpired(link: ShareLink): Boolean = link.state == ShareLink.State.Expired

/** Revoked links are gone at once; expired ones stay in the list for 30 days. */
fun visibleLinks(links: List<ShareLink>, now: Instant): List<ShareLink> {
    val cutoff = now.toEpochMilliseconds() - 30L * 86_400_000L
    return links.filter { link ->
        when (link.state) {
            ShareLink.State.Revoked -> false
            ShareLink.State.Expired -> {
                val end = link.expires?.toEpochMilliseconds()
                end == null || end >= cutoff
            }
            ShareLink.State.Active -> true
        }
    }
}

fun linkName(link: ShareLink, resources: Resources?): String {
    val stored = link.item?.name?.takeIf { it.isNotBlank() }
        ?: link.label?.takeIf { it.isNotBlank() }
    return stored ?: resources?.getString(R.string.shared_shared_file) ?: "Shared file"
}

fun linkIcon(link: ShareLink): AkIcon = link.item?.symbol
    ?: if (linkIsFolder(link)) AkIcon.Folder else AkIcon.Link

/** "Expires in 12 days", "Expires within a day" or "Expired 3 Oct". */
fun expiryPhrase(expires: Instant, now: Instant, zone: ZoneId, res: Resources): String {
    val millis = expires.toEpochMilliseconds() - now.toEpochMilliseconds()
    if (millis <= 0L) return res.getString(R.string.shared_expired_on, expires.dayText(now, zone))
    if (millis < 86_400_000L) return res.getString(R.string.shared_expires_within_day)
    val days = ((millis + 86_399_999L) / 86_400_000L).toInt()
    return res.getString(R.string.shared_expires_in_days, days)
}

fun lineWithMe(shared: SharedWithMe, res: Resources, now: Instant, zone: ZoneId): String {
    val who = shared.fromName?.takeIf { it.isNotBlank() } ?: shared.from
    val parts = mutableListOf(res.getString(R.string.shared_from, who))
    val item = shared.item
    if (item.isFolder) {
        item.itemCount?.let { count ->
            val n = count.toInt()
            parts += res.getQuantityString(R.plurals.shared_items, n, n)
        }
    } else {
        parts += formatSize(item.size)
    }
    shared.expires?.let { parts += expiryPhrase(it, now, zone, res) }
    return parts.joinToString(" · ")
}

fun lineLink(link: ShareLink, res: Resources, now: Instant, zone: ZoneId): String {
    val expired = linkExpired(link)
    val maxOpens = link.maxOpens
    val allUsed = maxOpens != null && link.opens >= maxOpens
    var base = when {
        expired && allUsed && (link.expires?.let { it > now } ?: true) ->
            res.getString(R.string.shared_all_opens_used)
        expired -> link.expires?.let { res.getString(R.string.shared_expired_on, it.dayText(now, zone)) }
            ?: res.getString(R.string.shared_expired)
        else -> link.expires?.let { expiryPhrase(it, now, zone, res) }
            ?: res.getString(R.string.shared_never_expires)
    }
    if (link.hasPassphrase) base += res.getString(R.string.shared_with_password)
    val more = mutableListOf<String>()
    if (maxOpens != null) {
        val n = link.opens
        more += res.getQuantityString(R.plurals.shared_of_views, n, n, maxOpens)
    } else if (link.opens > 0) {
        val n = link.opens
        more += res.getQuantityString(R.plurals.shared_views, n, n)
    }
    link.maxBytes?.let { max ->
        more += res.getString(R.string.shared_bytes_of, formatSize(link.usedBytes), formatSize(max))
    }
    if (linkIsFolder(link) && link.item != null) {
        link.label?.takeIf { it.isNotBlank() }?.let { more += it }
    }
    if (link.url == null) more += res.getString(R.string.shared_not_on_phone)
    return if (more.isEmpty()) base else base + " · " + more.joinToString(" · ")
}

fun requestExpired(request: FileRequest, now: Instant): Boolean =
    request.expires?.let { it < now } ?: false

fun requestIsOpen(request: FileRequest, now: Instant): Boolean = !request.closed && !requestExpired(request, now)

fun requestFull(request: FileRequest): Boolean =
    (request.maxFiles > 0 && request.files >= request.maxFiles) ||
        request.maxBytes?.let { request.bytes >= it } ?: false

fun requestTagRes(request: FileRequest, now: Instant): Int = when {
    request.closed -> R.string.shared_tag_closed
    requestExpired(request, now) -> R.string.shared_tag_expired
    requestFull(request) -> R.string.shared_tag_full
    else -> R.string.shared_tag_open
}

fun requestCountLine(request: FileRequest, res: Resources): String {
    val n = request.files
    val max = request.maxFiles
    return when {
        n == 0 -> res.getString(R.string.shared_no_files)
        max in 1 until 1000 -> if (max == 1) {
            res.getString(R.string.shared_of_one_file, n)
        } else {
            res.getString(R.string.shared_of_files, n, max)
        }
        else -> res.getQuantityString(R.plurals.shared_files, n, n)
    }
}

/** "3 files · Into Documents", "12 of 50 files · Expires 14 Nov". A null folder name leaves the Into part out. */
fun requestLine(request: FileRequest, folderName: String?, res: Resources, now: Instant, zone: ZoneId): String {
    val parts = mutableListOf(requestCountLine(request, res))
    val expires = request.expires
    if (expires != null && !request.closed) {
        parts += if (expires < now) res.getString(R.string.shared_expired_on, expires.dayText(now, zone))
        else res.getString(R.string.shared_expires_on, expires.dayText(now, zone))
    } else if (folderName != null) {
        parts += res.getString(R.string.shared_into, folderName)
    }
    request.maxBytes?.let { max ->
        parts += res.getString(R.string.shared_bytes_of, formatSize(request.bytes), formatSize(max))
    }
    return parts.joinToString(" · ")
}

/** Requests are ordered by the same menu as the other lists; server order is newest first as it came in. */
fun sortRequests(items: List<FileRequest>, sort: SharedSort, order: SortOrder): List<FileRequest> =
    sortRows(
        items = items,
        sort = sort,
        order = order,
        foldersFirst = false,
        name = { it.title },
        isFolder = { false },
        size = { it.bytes },
        time = { it.created },
        kind = { if (it.closed) "closed" else "open" },
    )

/** Who the invite is from or to, as the list reads it. */
fun inviteWho(invite: Invite): String = invite.personName?.takeIf { it.isNotBlank() } ?: invite.email

/** Invites that came to me and still wait for my accept. */
fun waitingIncoming(invites: List<Invite>): List<Invite> =
    invites.filter { it.incoming && (it.status == Invite.Status.Pending || it.status == Invite.Status.Claimed) }
        .sortedByDescending { it.created }

/** What someone accepted after I invited them, and that still needs my approval. Files only; folders are approved on the web. */
fun approvalsSent(invites: List<Invite>): List<Invite> {
    val approved = invites.filter { !it.incoming && it.status == Invite.Status.Approved }
        .map { it.itemID to it.email.lowercase() }.toSet()
    return invites.filter {
        !it.incoming && it.status == Invite.Status.Claimed &&
            (it.itemID to it.email.lowercase()) !in approved
    }.sortedByDescending { it.created }
}

/** What I shared with people, one row per item. */
fun buildGroups(invites: List<Invite>): List<SharedGroup> =
    invites.filter {
        !it.incoming && (it.status == Invite.Status.Pending || it.status == Invite.Status.Claimed ||
            it.status == Invite.Status.Approved)
    }
        .groupBy { it.itemID }
        .map { (itemID, list) ->
            val first = list.minByOrNull { it.created }
            SharedGroup(
                itemID = itemID,
                name = first?.name.orEmpty(),
                isFolder = first?.isFolder ?: false,
                people = list.map { inviteWho(it) }.distinct(),
                pending = list.none { it.status == Invite.Status.Approved },
                invites = list,
                created = first?.created,
            )
        }

/** A readable line out of any failure, never empty. */
fun errorLine(e: Throwable, fallback: String): String =
    (e as? DriveError)?.text?.takeIf { it.isNotBlank() } ?: e.words?.takeIf { it.isNotBlank() } ?: fallback

/** Opens a received or shared item the way Files does: a folder goes up, a file opens over the screen. */
suspend fun openSharedItem(files: FilesService, item: FileItem, router: Router) {
    if (item.locked && !files.unlock(item.id)) return
    if (item.isFolder) {
        router.push(Route.Folder(item.id))
    } else {
        router.cover(opening(item, listOf(item)))
    }
}

/** Opens an item known only by its id (a share done by me to one file). */
suspend fun openSharedId(files: FilesService, id: FileID, router: Router) {
    val item = try {
        files.unlocking(id) { files.item(id) }
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        return
    }
    openSharedItem(files, item, router)
}

/** Members to remove when stop sharing is tapped on a share done with people. Pending invites count as members too. */
suspend fun stopPeopleSharing(services: Services, group: SharedGroup): Boolean {
    val itemID = group.itemID
    val others: List<ShareMember> = if (itemID != null) {
        try {
            services.sharing.members(itemID).filter { !it.isOwner }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            emptyList()
        }
    } else {
        emptyList()
    }
    val toRemove: List<ShareMember> = if (others.isNotEmpty()) {
        others
    } else {
        group.invites.map { invite ->
            ShareMember(
                id = invite.id,
                folder = itemID.orEmpty(),
                email = invite.email,
                role = FolderRole.View,
                isOwner = false,
                name = invite.personName,
                pending = invite.status == Invite.Status.Pending,
                claimed = invite.status == Invite.Status.Claimed,
            )
        }
    }
    if (toRemove.isEmpty()) return false
    try {
        toRemove.forEach { services.sharing.remove(it) }
    } catch (c: CancellationException) {
        throw c
    } catch (e: Throwable) {
        try { services.sharing.byMe(null) } catch (c: CancellationException) { throw c } catch (_: Throwable) {}
        throw e
    }
    return true
}
