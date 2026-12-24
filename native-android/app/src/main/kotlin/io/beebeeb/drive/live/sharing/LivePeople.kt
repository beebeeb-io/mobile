package io.beebeeb.drive.live.sharing

import android.net.Uri
import android.util.Base64
import io.beebeeb.drive.core.*
import io.beebeeb.drive.core.DriveError.Kind
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.files.KindOf
import io.beebeeb.drive.live.toDriveError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import uniffi.beebeeb_uniffi.*
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * The people a share is with: invites, members, what happened in a shared folder, and the keys and safety numbers of
 * the other person. Kotlin form of the iPhone's `LiveSharing` people half.
 *
 * What a person said after comparing numbers is kept on the server as a sealed preference: the server can neither read
 * it nor write one. A key that changed, or numbers that did not match, stops new sharing until the person has looked.
 */
class LivePeople(private val c: LiveContext) {
    private val core: FileCore = FileCore.of(c)

    private data class Shown(val id: String, val key: ByteArray, val fingerprint: String)
    private data class Said(val match: Boolean, val key: String, val user: String?)
    private data class Contact(val userId: String, val x25519PublicKey: String?, val displayName: String?)

    /** By address, the person and the new key a warning was about. */
    private val warned = ConcurrentHashMap<String, Shown>()

    /** By address, the person and the key whose number was last on the screen. */
    private val shown = ConcurrentHashMap<String, Shown>()

    /** Names by address, for the lists; "" = this person gives none. */
    private val names = ConcurrentHashMap<String, String>()

    init {
        c.onClose { names.clear() }
        c.onSignOut("saved links", needsServer = false) {
            warned.clear()
            shown.clear()
            true
        }
    }

    // Lists

    suspend fun withMe(@Suppress("UNUSED_PARAMETER") after: String?): Page<SharedWithMe> {
        val store = c.storeOrLocked()
        val rows = c.shares { it.incomingInvites(store) }
            .filter { it.state == LinkState.APPROVED || it.state == LinkState.ACTIVE }
        val people = namesOf(rows.map { it.email })
        return Page(items = rows.map { row ->
            val name = nameOf(row)
            val role = roleOfPermission(row.permission)
            val item = FileItem(
                id = row.itemId,
                name = name,
                isFolder = row.isFolder,
                size = (row.sizeBytes ?: 0uL).toLong(),
                kind = if (row.isFolder) FileKind.Folder else KindOf.of(name, null),
                shared = true,
                readOnly = role == FolderRole.View,
            )
            SharedWithMe(
                id = row.id,
                item = item,
                from = row.email,
                date = unixDate(row.createdAt),
                role = role,
                expires = unixDate(row.expiresAt),
                fromName = people[row.email],
            )
        }, next = null)
    }

    /** Each person is asked for once while the app is open. A name that cannot be had leaves the address. */
    private suspend fun namesOf(emails: List<String>): Map<String, String> {
        for (email in emails.distinct()) {
            if (names.containsKey(email)) continue
            val found = try { contact(email) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
            if (found != null && c.userId != null) names[email] = found.displayName ?: ""
        }
        return names.filterValues { it.isNotEmpty() }
    }

    suspend fun invites(): List<Invite> {
        val store = c.storeOrLocked()
        val (incoming, sent) = c.shares { it.incomingInvites(store) to it.sentInvites() }
        val people = namesOf((incoming + sent).map { it.email })
        return incoming.map { inviteRow(it, incoming = true, person = people[it.email]) } +
            sent.map { inviteRow(it, incoming = false, person = people[it.email]) }
    }

    suspend fun members(id: FileID): List<ShareMember> {
        val invites = c.shares { it.sentInvites() }.filter { it.itemId == id && live(it) }
        // Someone who was invited twice is one person, with the most that any of the invites gives.
        val members = mutableListOf<ShareMember>()
        val seen = HashSet<String>()
        for (row in invites) {
            if (!seen.add(normalizeEmail(row.email))) continue
            val all = invites.filter { normalizeEmail(it.email) == normalizeEmail(row.email) }
            val through = all.any(::through)
            val roles = all.filter { !through || through(it) }.map { roleOfPermission(it.permission) }
            val name = try { contact(row.email)?.displayName } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
            members += ShareMember(
                id = row.id,
                folder = id,
                email = row.email,
                role = when {
                    roles.contains(FolderRole.Edit) -> FolderRole.Edit
                    roles.contains(FolderRole.Add) -> FolderRole.Add
                    else -> FolderRole.View
                },
                name = name,
                pending = !through,
                claimed = !through && all.any { it.state == LinkState.CLAIMED },
            )
        }
        return members
    }

    private fun live(row: ShareInviteData): Boolean = row.state == LinkState.APPROVED ||
        row.state == LinkState.ACTIVE || row.state == LinkState.PENDING || row.state == LinkState.CLAIMED

    private fun through(row: ShareInviteData): Boolean = row.state == LinkState.APPROVED || row.state == LinkState.ACTIVE

    /** Every invite of one person on one file or folder, whatever became of it. */
    private suspend fun rows(email: String, item: FileID): List<ShareInviteData> {
        val person = normalizeEmail(email)
        return c.shares { it.sentInvites() }.filter { it.itemId == item && normalizeEmail(it.email) == person }
    }

    /** The same access on each of a person's invites: the server goes by any of them. */
    private suspend fun give(role: FolderRole, rows: List<ShareInviteData>) {
        val level = permissionOf(role)
        for (id in rows.filter { live(it) && roleOfPermission(it.permission) != role }.map { it.id }) {
            c.shares { it.setInvitePermission(id, level) }
        }
    }

    suspend fun activity(folder: FileID?, @Suppress("UNUSED_PARAMETER") after: String?): Page<FolderEvent> {
        // The server keeps and hands out folder activity only where shared folders are on.
        if (!c.sharedFolders()) return Page(items = emptyList(), next = null)
        val app = c.webApp
        val ids: List<String> = if (folder != null) listOf(folder) else c.shares { shares ->
            (shares.folderLinks(app, null).map { it.itemId } + shares.sentInvites().filter { it.isFolder }.map { it.itemId })
                .distinct()
        }
        val folders = ArrayList<Pair<String, List<FolderActivityData>>>()
        for (id in ids) {
            val found = try {
                c.core { c.client.shares().folderActivity(id, 50u) }
            } catch (e: CancellationException) { throw e
            } catch (e: ServiceException.InvalidInput) {
                // A shared folder in Trash has no activity to read; the others still show theirs.
                if (folder == null) continue else throw shareError(e)
            } catch (e: Throwable) { throw shareError(e) }
            folders += id to found
        }
        // Of one folder, its name is on the page already.
        val titles = HashMap<FileID, String>()
        if (folder == null) {
            for ((id, rows) in folders) {
                if (rows.isEmpty()) continue
                val name = try { core.current(id).name } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
                if (!name.isNullOrEmpty()) titles[id] = name
            }
        }
        val events = folders.flatMap { (id, rows) ->
            rows.mapNotNull { row ->
                val kind = when (row.kind) {
                    "files_added" -> FolderEvent.Kind.Added
                    "items_renamed" -> FolderEvent.Kind.Renamed
                    "items_moved" -> FolderEvent.Kind.Moved
                    "items_deleted" -> FolderEvent.Kind.Deleted
                    else -> null
                } ?: return@mapNotNull null
                val who = (if (kind == FolderEvent.Kind.Added) row.label ?: row.actor else row.actor) ?: ""
                val first = unixDate(row.firstAt) ?: Instant.MIN
                FolderEvent(
                    id = row.id,
                    kind = kind,
                    who = who,
                    count = row.itemCount.toInt(),
                    first = first,
                    last = unixDate(row.lastAt) ?: first,
                    folder = titles[id],
                )
            }
        }.sortedByDescending { it.last }
        return Page(items = events, next = null)
    }

    // Invites and people

    suspend fun answer(invite: Invite, accept: Boolean) {
        val store = c.storeOrLocked()
        // Approving hands over the key, as inviting does.
        if (accept && !invite.incoming) {
            notStopped(invite.email)
            val item = invite.itemID
            if (item != null && !invite.isFolder) shareable(core.get(item))
        }
        stored(c.shares { it.answerInvite(store, invite.id, accept, invite.itemID, invite.email) })
    }

    suspend fun invite(email: String, to: FileID, role: FolderRole) {
        notStopped(email)
        val store = c.storeOrLocked()
        val file = core.get(to)
        // A second invite would be a second access: who has one only gets the role that was chosen.
        val here = rows(email, to).filter(::live)
        if (here.isNotEmpty()) {
            if (file.isFolder) give(role, here)
            if (here.any(::through)) return
            val claimed = here.firstOrNull { it.state == LinkState.CLAIMED }
            if (claimed != null) {
                if (!file.isFolder) shareable(file)
                stored(c.shares { it.answerInvite(store, claimed.id, true, claimed.itemId, claimed.email) })
            } else {
                // Not answered yet: the email goes out again.
                val waiting = here.first().id
                c.http.json("POST", "/api/v1/shares/invites/$waiting/resend")
            }
            return
        }
        shareable(file)
        val answer: InviteAnswer = if (file.isFolder) {
            // Read now; unreadable stops the invite.
            val write = c.sharedFolders()
            val custody = FolderCustody.of(c.app)
            val memory = custody.memory()
            try {
                c.shares {
                    it.createFolderInvite(store, to, email, write, memory.seen, memory.unreadable, custody)
                }
            } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                val mapped = if (e is DriveError) e else shareError(e)
                throw inviteLimit(to, mapped) ?: misplaced(file, mapped) ?: mapped
            }
        } else {
            try {
                c.shares { it.createInvite(store, to, email) }
            } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                val mapped = if (e is DriveError) e else shareError(e)
                throw inviteLimit(to, mapped) ?: mapped
            }
        }
        val invite = stored(answer)
        marksChanged(to)
        if (file.isFolder && role != FolderRole.View) {
            c.shares { it.setInvitePermission(invite, permissionOf(role)) }
        }
    }

    /** The server's own limits on invites, which waiting half a minute does not lift. */
    private suspend fun inviteLimit(item: FileID, error: DriveError): DriveError? {
        if (error.kind !is Kind.WaitSeconds) return null
        val sent = try { c.shares { it.sentInvites() } } catch (e: CancellationException) { throw e } catch (_: Throwable) { return null }
        if (sent.count { it.itemId == item } >= 20) {
            return DriveError(Kind.Refused, "This has the most invites it can have. Remove someone first.")
        }
        val now = Instant.now().epochSecond
        fun since(seconds: Long): Int = sent.count { (it.createdAt ?: 0L) > now - seconds }
        if (since(86_400) >= 200) return DriveError(Kind.Refused, "You've sent the most invites for one day. Try again tomorrow.")
        if (since(3_600) >= 50) return DriveError(Kind.Refused, "You've sent the most invites for one hour. Try again in an hour.")
        return null
    }

    suspend fun setRole(member: ShareMember, role: FolderRole) {
        give(role, rows(member.email, member.folder))
    }

    /** Done only when every invite of this person on this item is gone. */
    suspend fun remove(member: ShareMember) {
        // An invite whose item is not known is taken back by itself.
        val ids = if (member.folder.isEmpty()) listOf(member.id) else rows(member.email, member.folder).map { it.id }
        var failed: DriveError? = null
        for (id in ids) {
            try {
                c.shares { it.removeInvite(id) }
            } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                if (failed == null) failed = if (e is DriveError) e else shareError(e)
            }
        }
        marksChanged(member.folder)
        val last = failed ?: return
        // One that another device took away first is gone too.
        val left = c.shares { it.sentInvites() }.map { it.id }
        if (ids.any { it in left }) throw last
    }

    suspend fun leave(shared: SharedWithMe) {
        c.http.json("POST", "/api/v1/shares/invites/${shared.id}/hide")
    }

    /** The share mark in the file lists, fetched without holding up the screen that made the change. */
    private fun marksChanged(@Suppress("UNUSED_PARAMETER") id: FileID) {
        core.announce()
        c.filesChanged()
    }

    // Keys

    /**
     * A file sent in by someone else is sealed under a key of its own, and an older one under another form of its id.
     * Core would hand on the key derived from the id as it is now, and the other person could not open it.
     */
    private suspend fun shareable(file: FileData) {
        val master = c.masterKeyOrLocked()
        try {
            if (!file.isFolder) {
                if (opens(master, file.id, file.nameEncrypted)) return
                throw DriveError(
                    Kind.Refused,
                    "Files someone else sent in and some older files can't be shared from this phone yet.",
                    "unshareable",
                )
            }
            var shared: Set<FileID>? = null
            eachFile(file.id) { row ->
                if (opens(master, row.id, row.nameEncrypted)) return@eachFile
                // Added by someone the folder is shared with: its key is in the folder already, and the server keeps it.
                if (shared == null) shared = keys(file.id)
                if (shared?.contains(row.id) != true) throw unshareable()
            }
        } finally { runCatching { master.close() } }
    }

    private fun opens(master: MasterKeyHandle, id: FileID, nameEncrypted: String): Boolean {
        if (!nameEncrypted.startsWith("{")) return true
        return try {
            val owner: OwnerFileKey = master.ownerFileKeyForName(id, nameEncrypted)
            try { owner.convention == OwnerKeyConvention.STRING } finally { runCatching { owner.destroy() } }
        } catch (e: CancellationException) { throw e } catch (_: Throwable) { false }
    }

    private fun unshareable(): DriveError = DriveError(
        Kind.Refused, "This folder has files that can't be shared yet, such as files received through a file request.", "unshareable",
    )

    /** The files a shared folder already holds a key for; none when it is not shared. */
    private suspend fun keys(folder: FileID): Set<FileID> {
        val found = HashSet<FileID>()
        var cursor: String? = null
        try {
            do {
                currentCoroutineContext().ensureActive()
                val after = if (cursor.isNullOrEmpty()) "" else "&cursor=" + Uri.encode(cursor, "-._")
                val answer = c.http.json("GET", "/api/v1/shared-folders/$folder/keys?limit=1000$after")
                val rows = answer.optJSONArray("keys") ?: JSONArray()
                for (i in 0 until rows.length()) {
                    rows.optJSONObject(i)?.textOf("file_id", "fileId")?.let { found += it }
                }
                cursor = answer.textOf("next_cursor", "nextCursor")
            } while (!cursor.isNullOrEmpty())
        } catch (e: CancellationException) { throw e } catch (e: Throwable) {
            val mapped = shareError(e)
            if (mapped.kind != Kind.NotFound) throw mapped
        }
        return found
    }

    private data class ListedFile(val id: String, val nameEncrypted: String)

    /** Every file in a folder and in the folders below it, as the server has them now. */
    private suspend fun eachFile(folder: FileID, run: suspend (ListedFile) -> Unit) {
        val folders = ArrayDeque<FileID>()
        folders.addLast(folder)
        while (folders.isNotEmpty()) {
            val parent = folders.removeLast()
            var cursor: String? = null
            do {
                currentCoroutineContext().ensureActive()
                val after = if (cursor.isNullOrEmpty()) "" else "&cursor=" + Uri.encode(cursor, "-._")
                val path = "/api/v1/files?parent_id=${Uri.encode(parent, "-._")}&limit=500$after"
                val answer = c.http.json("GET", path)
                val files = answer.optJSONArray("files") ?: JSONArray()
                for (i in 0 until files.length()) {
                    val row = files.optJSONObject(i) ?: continue
                    if (row.flagOf("is_trashed", "isTrashed") == true) continue
                    val id = row.textOf("id") ?: continue
                    if (row.flagOf("is_folder", "isFolder") == true) folders.addLast(id)
                    else run(ListedFile(id, row.textOf("name_encrypted", "nameEncrypted").orEmpty()))
                }
                cursor = answer.textOf("next_cursor", "nextCursor")
            } while (!cursor.isNullOrEmpty())
        }
    }

    /** Why the server takes no share of this folder, when that is for where it is: core passes on only that it refused. */
    private suspend fun misplaced(folder: FileData, error: DriveError): DriveError? {
        if (error.kind != Kind.Other || error.code.isNotEmpty()) return null
        val ancestors = above(folder.id)
        if ((ancestors + folder).any { it.systemRole == "backups_root" }) {
            return DriveError(
                Kind.Refused, "Folders in Backups can't be shared. You can share a single file.", "backups_root",
            )
        }
        val app = c.webApp
        val shared: Set<FileID>? = try {
            c.shares { shares ->
                val invites = shares.sentInvites().filter { it.isFolder && live(it) }.map { it.itemId }
                val links = shares.folderLinks(app, null).filter { it.state != LinkState.REVOKED }.map { it.itemId }
                (invites + links).toSet()
            }
        } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
        val others = shared?.minus(folder.id) ?: return null
        var nested = ancestors.any { it.id in others }
        if (!nested) {
            for (id in others) {
                if (above(id).any { it.id == folder.id }) {
                    nested = true
                    break
                }
            }
        }
        return if (nested) {
            DriveError(
                Kind.Refused, "A folder inside or above this one is already shared. Stop sharing that one first.", "folder_nested",
            )
        } else {
            null
        }
    }

    /** The folders an item is in. */
    private suspend fun above(id: FileID): List<FileData> {
        val chain = mutableListOf<FileData>()
        var next = try { core.current(id).parentId } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
        while (next != null && chain.size < 64) {
            val folder = try { core.current(next) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null } ?: break
            chain += folder
            next = folder.parentId
        }
        return chain
    }

    // A person's key

    private companion object {
        const val MATCH_KEY = "safety_numbers"
        fun checkAgain(): DriveError = DriveError(Kind.Refused, "Check this person's new number again.")
        fun noNumber(): DriveError = DriveError(Kind.NotFound, "This person has no safety number yet.")
        fun nameOf(row: ShareInviteData): String = row.name ?: (if (row.isFolder) "Shared folder" else "Encrypted item")
    }

    /**
     * What the person said after comparing, per contact and per address, sealed under this account's key: the server
     * keeps it and can neither read it nor write one.
     */
    private suspend fun marks(): Map<String, String> {
        val answer = try {
            c.http.json("GET", "/api/v1/preferences/$MATCH_KEY")
        } catch (e: CancellationException) { throw e } catch (e: Throwable) {
            val mapped = if (e is DriveError) e else e.toDriveError()
            if (mapped.kind == Kind.NotFound) return emptyMap()
            throw shareError(mapped)
        }
        val value = answer.opt("value") ?: answer
        val obj = when (value) {
            is String -> try { JSONObject(value) } catch (e: CancellationException) { throw e } catch (_: Throwable) { return emptyMap() }
            is JSONObject -> value
            else -> return emptyMap()
        }
        val out = LinkedHashMap<String, String>()
        for (key in obj.keys()) {
            val text = obj.opt(key)
            if (text !is String) return emptyMap()
            out[key] = text
        }
        return out
    }

    private suspend fun setPreference(value: Map<String, String>) {
        val json = JSONObject()
        for ((key, text) in value) json.put(key, text)
        c.http.json("PUT", "/api/v1/preferences/$MATCH_KEY", JSONObject().put("value", json))
    }

    /** The answer, the key it was said about, and in an address's answer whose key that is. */
    private fun said(marks: Map<String, String>, about: String, master: MasterKeyHandle): Said? {
        // Only a sealed envelope counts: core reads anything else as a plain name.
        val sealed = marks[about] ?: return null
        if (!sealed.startsWith("{")) return null
        val text = try {
            master.decryptName(about, sealed)
        } catch (e: CancellationException) { throw e } catch (_: Throwable) { return null }
        val parts = text.split(' ').filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        return Said(parts[0] == "match", parts[1], parts.getOrNull(2))
    }

    /** The account's master key for the block, or null when the vault is locked. */
    private suspend fun <T> withMaster(work: suspend (MasterKeyHandle) -> T): T? {
        val master = try { c.masterKeyOrLocked() } catch (e: CancellationException) { throw e } catch (_: Throwable) { return null }
        return try { work(master) } finally { runCatching { master.close() } }
    }

    private suspend fun stopped(marks: Map<String, String>, email: String, user: String?): Boolean {
        val about = listOfNotNull(normalizeEmail(email), user)
        if (about.isEmpty()) return false
        return withMaster { master -> about.any { said(marks, it, master)?.match == false } } ?: false
    }

    /** Read now: an answer that cannot be had stops what is being shared. */
    private suspend fun notStopped(email: String) {
        val marks = marks()
        val about = listOfNotNull(normalizeEmail(email), contact(email)?.userId)
        // No key, no answer: that stops the sharing, it never lets it through.
        val master = c.masterKeyOrLocked()
        val refused = try {
            about.any { said(marks, it, master)?.match == false }
        } finally {
            runCatching { master.close() }
        }
        if (refused) {
            throw DriveError(
                Kind.Refused,
                "Your safety numbers didn't match, so this person can't be invited until they do.",
                "safety_stopped",
            )
        }
    }

    /**
     * The person behind an address with their key now. The server names contacts only; someone who is none any more is
     * asked for by the id kept with what was said about them.
     */
    private suspend fun person(email: String): Contact? {
        contact(email)?.let { return it }
        val id = withMaster { master -> said(marks(), normalizeEmail(email), master)?.user } ?: return null
        val answer = try {
            c.http.json("GET", "/api/v1/auth/public-key/$id")
        } catch (e: CancellationException) { throw e } catch (e: Throwable) {
            val mapped = if (e is DriveError) e else e.toDriveError()
            if (mapped.kind == Kind.NotFound) return null
            throw shareError(mapped)
        }
        return Contact(userId = id, x25519PublicKey = answer.textOf("public_key", "publicKey"), displayName = null)
    }

    /** The key of a person, and core's safety number for the two of us. */
    private suspend fun number(person: Contact): Pair<Shown, String>? {
        val own = c.userId ?: return null
        val peerText = person.x25519PublicKey ?: return null
        val peer = try { Base64.decode(peerText, Base64.DEFAULT) } catch (e: CancellationException) { throw e } catch (_: Throwable) { return null }
        val id = person.userId
        val number = withMaster { master ->
            try {
                c.core { shareSafetyNumber(master, own, id, peer) }
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { throw shareError(e) }
        } ?: return null
        val fingerprint = Base64.encodeToString(number.peerFingerprint, Base64.NO_WRAP)
        return Shown(id, peer, fingerprint) to number.digits
    }

    private fun groups(digits: String): List<String> {
        val only = digits.filter { it in '0'..'9' }
        return only.chunked(5)
    }

    suspend fun safetyNumber(email: String): SafetyNumber {
        val person = person(email) ?: throw noNumber()
        val found = number(person) ?: throw noNumber()
        val marks = marks()
        val answer = withMaster { master -> said(marks, person.userId, master) }
        val stopped = stopped(marks, email, person.userId)
        // A page that is gone does not change the number another one shows.
        currentCoroutineContext().ensureActive()
        shown[normalizeEmail(email)] = found.first
        return SafetyNumber(
            groups = groups(found.second),
            // "They match" holds only for the key it was said about.
            compared = !stopped && answer?.match == true && answer.key == found.first.fingerprint,
            stopped = stopped,
        )
    }

    /** About the key whose number was on the screen, not one asked for again. */
    suspend fun setSafetyMatch(email: String, match: Boolean) {
        val address = normalizeEmail(email)
        val seen = shown[address] ?: throw checkAgain()
        val all = marks().toMutableMap()
        val master = c.masterKeyOrLocked()
        try {
            val answer = "${if (match) "match" else "differ"} ${seen.fingerprint}"
            try {
                all[seen.id] = master.encryptName(seen.id, answer, null)
                all[address] = master.encryptName(address, "$answer ${seen.id}", null)
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { throw shareError(e) }
        } finally { runCatching { master.close() } }
        setPreference(all)
    }

    suspend fun keyWarning(email: String): KeyWarning? {
        val address = normalizeEmail(email)
        warned.remove(address)
        shown.remove(address)
        val person = person(email) ?: return null
        val store = c.storeOrLocked()
        val id = person.userId
        val now = Instant.now().epochSecond
        val trust = try {
            c.core {
                val contacts = c.client.contacts(store)
                try { contacts.observe(id, now) } finally { runCatching { contacts.close() } }
            }
        } catch (e: CancellationException) { throw e } catch (e: Throwable) { throw shareError(e) }
        if (trust != "key_changed") return null
        val found = number(person) ?: throw DriveError(Kind.Refused, "This person's key changed. Nothing was shared.")
        warned[address] = found.first
        return KeyWarning(email = email, now = groups(found.second).joinToString(" "), name = person.displayName)
    }

    /** The key of the warning, and only when a number that was compared since is of that same key. */
    suspend fun accept(warning: KeyWarning) {
        val address = normalizeEmail(warning.email)
        val seen = shown[address]
        val trusted = warned[address] ?: seen ?: throw checkAgain()
        if (seen != null && (seen.id != trusted.id || !seen.key.contentEquals(trusted.key))) throw checkAgain()
        val store = c.storeOrLocked()
        val now = Instant.now().epochSecond
        try {
            c.core {
                val contacts = c.client.contacts(store)
                try { contacts.accept(trusted.id, trusted.key, now) } finally { runCatching { contacts.close() } }
            }
        } catch (e: CancellationException) { throw e } catch (e: Throwable) { throw shareError(e) }
    }

    private suspend fun contact(email: String): Contact? {
        val query = Uri.encode(normalizeEmail(email), "-._")
        val answer = c.http.json("GET", "/api/v1/contacts/resolve?query=$query")
        val row = answer.optJSONObject("contact") ?: return null
        val userId = row.textOf("user_id", "userId") ?: return null
        return Contact(
            userId = userId,
            x25519PublicKey = row.textOf("x25519_public_key", "x25519PublicKey"),
            displayName = row.textOf("display_name", "displayName"),
        )
    }

    private fun stored(answer: InviteAnswer): String = when (answer) {
        is InviteAnswer.Stored -> answer.inviteId
        is InviteAnswer.ContactKeyChanged -> throw DriveError(
            Kind.Refused, "This person's key changed. Nothing was shared.", "peer_key_changed",
        )
    }

    private fun inviteRow(row: ShareInviteData, incoming: Boolean, person: String?): Invite {
        val status = when (row.state) {
            LinkState.PENDING -> Invite.Status.Pending
            LinkState.CLAIMED -> Invite.Status.Claimed
            LinkState.APPROVED, LinkState.ACTIVE -> Invite.Status.Approved
            LinkState.DENIED -> Invite.Status.Denied
            LinkState.EXPIRED -> Invite.Status.Expired
            LinkState.REVOKED -> Invite.Status.Revoked
        }
        return Invite(
            id = row.id,
            name = nameOf(row),
            isFolder = row.isFolder,
            email = row.email,
            incoming = incoming,
            status = status,
            created = unixDate(row.createdAt),
            expires = unixDate(row.expiresAt),
            // What this account shared, it can open: By me needs it to list and remove the people.
            itemID = if (incoming || row.itemId.isEmpty()) null else row.itemId,
            personName = person,
        )
    }
}
