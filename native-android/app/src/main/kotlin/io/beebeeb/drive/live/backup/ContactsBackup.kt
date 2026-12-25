package io.beebeeb.drive.live.backup
import android.Manifest
import android.content.*
import android.database.ContentObserver
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import io.beebeeb.drive.core.BackupStatus
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.files.SyncDevice
import io.beebeeb.drive.live.system.Networks
import io.beebeeb.drive.live.transfers.UploadBackground
import java.io.*
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.beebeeb_uniffi.*
internal sealed class CategoryGate {
    data class Proceed(val stored: Int?) : CategoryGate()
    data class Refuse(val code: String, val refused: Int, val stored: Int?) : CategoryGate()
}

/** Per-account state for one category: digests, last run, verified counts and the category folder. */
internal class CategoryLedger(app: Context, accountId: String, group: String) {
    private val prefs = app.getSharedPreferences(CategoryBackup.PREFS, Context.MODE_PRIVATE)
    private val key = CategoryBackup.sha256Hex(accountId).take(32) + "." + group + "."
    private fun has(n: String) = prefs.contains(key + n)
    val parentFolder: String? get() = prefs.getString(key + "folder", null)
    val lastRunStatus: String? get() = prefs.getString(key + "last_status", null)
    val lastRunAt: Long? get() = prefs.getLong(key + "last_run_at", 0L).takeIf { it > 0L }
    val lastUploadAt: Long? get() = prefs.getLong(key + "last_upload_at", 0L).takeIf { it > 0L }
    val lastScanCount: Int? get() = if (has("scan")) prefs.getInt(key + "scan", 0) else null
    val lastError: String? get() = prefs.getString(key + "error", null)
    val refusedCount: Int? get() = if (has("refused")) prefs.getInt(key + "refused", 0) else null
    val verifiedCount: Int? get() = if (has("verified")) prefs.getInt(key + "verified", 0) else null
    fun setParentFolder(id: String) {
        if (parentFolder == id) return
        val edit = prefs.edit()
        if (parentFolder != null) for (k in prefs.all.keys) if (k.startsWith(key)) edit.remove(k)
        edit.putString(key + "folder", id).apply()
    }
    fun setVerified(count: Int) { prefs.edit().putInt(key + "verified", count).apply() }
    fun setItemCount(item: String, n: Int) { prefs.edit().putInt(key + "item." + item, n).apply() }
    fun itemCount(item: String): Int? = if (has("item." + item)) prefs.getInt(key + "item." + item, 0) else null
    fun digest(state: String): String? = prefs.getString(key + "hash." + state, null)
    fun putDigest(state: String, v: String) { prefs.edit().putString(key + "hash." + state, v).apply() }
    fun recordScan(n: Int) { prefs.edit().putInt(key + "scan", n).apply() }
    fun recordSuccess(n: Int, uploaded: Boolean) {
        val now = System.currentTimeMillis()
        prefs.edit().putString(key + "last_status", "ok").putLong(key + "last_run_at", now).putInt(key + "verified", n)
            .putInt(key + "scan", n).remove(key + "error").remove(key + "refused")
            .also { if (uploaded) it.putLong(key + "last_upload_at", now) }.apply()
    }
    fun recordFailure(code: String, refused: Int? = null, verified: Int? = null) {
        val e = prefs.edit().putString(key + "last_status", "failed")
            .putLong(key + "last_run_at", System.currentTimeMillis()).putString(key + "error", code)
        if (refused != null) e.putInt(key + "refused", refused) else e.remove(key + "refused")
        if (verified != null) e.putInt(key + "verified", verified)
        e.apply()
    }
}

/** Shared steps of contacts and calendar backup: folder, gate, upload, digest and status words. */
internal object CategoryBackup {
    const val PREFS = "drive_category_backup"
    private const val MAX_PAGES = 2000
    private const val MAX_BYTES = 64 * 1024 * 1024
    private const val WAIT_MS = 180_000L
    private const val HEX = "0123456789abcdef"
    private const val ACCESS = "No access to "
    private const val LIMITED = "Beebeeb can only see some contacts. Allow access to all your contacts to back up every contact."
    private const val BASELINE = "Couldn't check your existing backup, nothing was uploaded"
    private const val VERIFY = "Backup didn't pass its check, previous backup kept"
    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))
    fun sha256Hex(bytes: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(d.size * 2)
        for (b in d) { val v = b.toInt() and 0xff; out.append(HEX[v ushr 4]).append(HEX[v and 0x0f]) }
        return out.toString()
    }
    fun granted(c: LiveContext, permission: String): Boolean =
        c.app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    /** Refuses an export that lost most items against a known good count; [force] lifts only that rule. */
    fun gate(count: Int, localBaseline: Int, hasExisting: Boolean, force: Boolean): CategoryGate {
        if (force) {
            if (count == 0 && localBaseline <= 0 && !hasExisting) return CategoryGate.Refuse("nothing_to_back_up", 0, 0)
            return CategoryGate.Proceed(localBaseline.takeIf { it > 0 })
        }
        if (localBaseline > 0) {
            if (count == 0 || count * 2 < localBaseline) return CategoryGate.Refuse("incomplete_export", count, localBaseline)
        } else if (hasExisting) {
            if (count == 0) return CategoryGate.Refuse("incomplete_export", 0, 0)
        } else if (count == 0) return CategoryGate.Refuse("nothing_to_back_up", 0, 0)
        return CategoryGate.Proceed(null)
    }

    fun category(
        accountId: String?, enabled: Boolean, denied: Boolean, limited: Boolean,
        running: Boolean, waitingForWifi: Boolean, ledger: CategoryLedger, kind: BackupStatus.Kind,
    ): BackupStatus.Category? {
        if (accountId == null || !enabled) return null
        val noun = if (kind == BackupStatus.Kind.Contacts) "contacts" else "calendar"
        val ok = ledger.lastRunStatus == "ok"
        val at = if (ok) ledger.lastRunAt else ledger.lastUploadAt
        val base = BackupStatus.Category(
            count = ledger.verifiedCount ?: ledger.lastScanCount ?: 0,
            lastBackup = at?.let { Instant.ofEpochMilli(it) }, running = running, waitingForWifi = waitingForWifi,
        )
        if (denied) return base.copy(problem = ACCESS + noun, fix = BackupStatus.Fix.OpenSettings)
        if (limited && kind == BackupStatus.Kind.Contacts) return base.copy(problem = LIMITED, fix = BackupStatus.Fix.OpenSettings)
        if (ok) return base
        val contacts = kind == BackupStatus.Kind.Contacts
        val retry = BackupStatus.Fix.Retry
        return when (ledger.lastError) {
            "incomplete_export" -> base.copy(
                problem = if (contacts) "Contacts look incomplete on this phone; the last good backup was kept"
                else "Your calendars look incomplete on this phone; the last good backup was kept",
                fix = if ((ledger.refusedCount ?: 0) > 0) BackupStatus.Fix.Anyway else retry,
            )
            "nothing_to_back_up" -> base.copy(problem = if (contacts) "No contacts to back up yet" else "No calendar events to back up yet", nothing = true)
            "baseline_unavailable" -> base.copy(problem = BASELINE, fix = retry)
            "verify_failed" -> base.copy(problem = VERIFY, fix = retry)
            "export_failed" -> base.copy(problem = "Couldn't read " + noun, fix = retry)
            "permission_denied" -> base.copy(problem = ACCESS + noun, fix = retry)
            else -> base.copy(problem = "Couldn't upload", fix = retry)
        }
    }
    /** True when the network rules allow sending now; [waiting] hears when a Wi-Fi-only phone is on mobile data. */
    fun canSend(c: LiveContext, wifiOnly: Boolean, waiting: (Boolean) -> Unit): Boolean {
        val net = runCatching { Networks.of(c.app) }.getOrNull() ?: return true
        if (!net.online.value) return false
        if (wifiOnly && net.onMobileData.value) { waiting(true); return false }
        return true
    }
    /** The `Backups/<device name>/<category>` folder, found or made, kept unless it is gone. */
    suspend fun folder(c: LiveContext, ledger: CategoryLedger, category: String): String? {
        val cached = ledger.parentFolder
        if (!cached.isNullOrBlank()) try {
            val still = c.core { c.client.files().get(cached) }
            if (still.isFolder && !still.isTrashed) return cached
        } catch (e: CancellationException) { throw e } catch (_: Throwable) { /* look it up below */ }
        val files = c.core { c.client.files() }
        val top = children(c, files, null).filter { it.isFolder }
        val candidates = top.map { BackupRootCandidate(it.id, it.name, it.isTrashed, it.createdAtMs ?: 0L, it.systemRole) }
        val rootId = BackupFolder.root(c, c.core { backupResolveRoot(candidates) })
        val deviceId = SyncDevice.id(c)
        val deviceName = BackupFolder.deviceName(c.app)
        val rootChildren = children(c, files, rootId).filter { it.isFolder }
        var deviceFolder = rootChildren.firstOrNull { it.name == backupDeviceFolderName(deviceName, deviceId, emptyList()) }?.id
        if (deviceFolder == null) {
            val devCandidates = rootChildren.map { BackupDeviceFolderCandidate(it.id, it.name, null) }
            val choice = c.core { backupFindDeviceFolder(BackupDeviceSelf(deviceId, deviceName, "android"), devCandidates) }
            deviceFolder = when (choice) {
                is BackupDeviceFolderChoice.Existing -> choice.folderId
                is BackupDeviceFolderChoice.AdoptLegacy -> choice.folderId
                is BackupDeviceFolderChoice.Create -> BackupFolder.make(c, choice.name, rootId)
            }
        }
        val found = children(c, files, deviceFolder).firstOrNull { it.isFolder && it.name == category }?.id
            ?: BackupFolder.make(c, category, requireNotNull(deviceFolder))
        ledger.setParentFolder(found)
        return found
    }

    suspend fun children(c: LiveContext, files: FileServiceHandle, parentId: String?): List<FileData> {
        val out = ArrayList<FileData>()
        var cursor: String? = null
        var guard = 0
        while (guard++ < MAX_PAGES) {
            val page = c.core { files.listPage(parentId, false, cursor, FileCore.SERVER_PAGE) }
            val records: List<FileData>; val next: String?
            try { records = page.records(); next = page.nextCursor() } finally { page.close() }
            out += records; cursor = next
            if (cursor == null) break
        }
        return out
    }
    suspend fun filesByName(c: LiveContext, folder: String): Map<String, FileData> {
        val files = c.core { c.client.files() }
        val out = HashMap<String, FileData>()
        for ((name, rows) in children(c, files, folder).filter { !it.isFolder && !it.isTrashed }.groupBy { it.name }) {
            out[name] = rows.reduce { a, b -> if ((a.createdAtMs ?: 0L) >= (b.createdAtMs ?: 0L)) a else b }
        }
        return out
    }
    /** Uploads [bytes] as a new file or the next version of [existing]; true only when core reports it saved. */
    suspend fun upload(c: LiveContext, folder: String, fileName: String, mime: String, existing: FileData?, bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        return try {
            val dir = File(File(c.app.noBackupFilesDir, "backup"), "export").also { it.mkdirs() }
            val target = File(dir, UUID.randomUUID().toString() + "-" + fileName)
            target.writeBytes(bytes)
            val uploads = FileCore.of(c).handles().uploads
            val id = if (existing != null) {
                val file = c.core { c.client.files().get(existing.id) }
                c.core {
                    uploads.enqueueReplacement(UploadReplacementData(
                        sourcePath = target.absolutePath, name = file.name, mimeType = file.mimeType ?: mime,
                        fileId = existing.id, baseVersionNumber = file.versionNumber ?: 1, currentNameEncrypted = file.nameEncrypted,
                        ownBackup = true,
                    ))
                }
            } else {
                c.core {
                    uploads.enqueue(UploadEnqueueData(
                        sourcePath = target.absolutePath, name = fileName, mimeType = mime, parentId = folder, sharedFolderId = null,
                        ownBackup = true,
                    ))
                }
            }
            UploadBackground.start(c.app)
            val deadline = System.currentTimeMillis() + WAIT_MS
            var saved = false
            while (System.currentTimeMillis() < deadline) {
                delay(600)
                val row = c.core { uploads.list() }.firstOrNull { it.id == id } ?: continue
                if (row.state == "succeeded") { saved = true; break }
                if (row.state == "failed" || row.state == "cancelled") break
            }
            if (saved) runCatching { target.delete() }
            saved
        } catch (e: CancellationException) { throw e } catch (_: Throwable) { false }
    }
    fun readLimited(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_BYTES) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}

/**
 * Contacts backup: the address book as `contacts.vcf` in `Backups/<device>/Contacts`, made with Android's own
 * vCard export. It is sent only when the content changed; an export that lost most contacts is refused until
 * the person says to go on. A later export is a new version of the same file.
 */
object ContactsBackup {
    private const val SP = "drive_backup"
    private const val KEY = "contacts_enabled"
    private const val WIFI = "wifi_only"
    private const val FOLDER = "Contacts"
    private const val FILE = "contacts.vcf"
    private const val MIME = "text/vcard"
    private const val STATE = "contacts.v1"
    private const val GROUP = "contacts"
    private const val DUE_MS = 5 * 60 * 1000L
    private const val MAX_EXPORT = 64L * 1024 * 1024
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val running = AtomicBoolean(false)
    @Volatile private var installed: LiveContext? = null
    @Volatile private var observer: ContentObserver? = null
    @Volatile private var job: Job? = null
    @Volatile private var waitingForWifi = false
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key != KEY && key != WIFI) return@OnSharedPreferenceChangeListener
        val c = installed ?: return@OnSharedPreferenceChangeListener
        if (prefs(c).getBoolean(KEY, false)) { observe(c); schedule() } else stopObserver()
    }

    /** Hooks the backup to a vault; call once from the backup service's setup. */
    fun start(c: LiveContext) {
        if (installed === c) return
        installed = c
        runCatching { c.app.getSharedPreferences(SP, Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(listener) }
        c.onOpen { open() }
        c.onClose { close() }
        c.onSignOut("contacts backup", needsServer = false) { clear() }
        c.onRevoked { close() }
        if (c.userId != null) scope.launch { open() }
    }

    /** What the backup screen shows for contacts, or null when contacts backup is off or signed out. */
    fun category(c: LiveContext? = installed): BackupStatus.Category? {
        val ctx = c ?: installed ?: return null
        val uid = ctx.userId ?: return null
        if (!prefs(ctx).getBoolean(KEY, false)) return null
        return CategoryBackup.category(
            uid, enabled = true, denied = !CategoryBackup.granted(ctx, Manifest.permission.READ_CONTACTS),
            limited = false, running = running.get(), waitingForWifi = waitingForWifi,
            ledger = CategoryLedger(ctx.app, uid, GROUP), kind = BackupStatus.Kind.Contacts,
        )
    }

    /** A screen asked for contacts now; [force] lifts the incomplete-export refusal. */
    suspend fun runNow(force: Boolean = false, ignoreWifi: Boolean = false) { backup(force, ignoreWifi) }
    /** The "Back up anyway" choice on a refused export. */
    suspend fun replaceRefused() { backup(force = true) }

    suspend fun backup(force: Boolean = false, ignoreWifi: Boolean = false): Boolean {
        val c = installed ?: return false
        val uid = c.userId ?: return false
        if (!running.compareAndSet(false, true)) return false
        waitingForWifi = false
        return try {
            withContext(Dispatchers.IO) { mutex.withLock { runPass(c, uid, force, ignoreWifi) } }
        } catch (e: CancellationException) { throw e } catch (_: Throwable) { false } finally {
            running.set(false); waitingForWifi = false
        }
    }

    private suspend fun runPass(c: LiveContext, uid: String, force: Boolean, ignoreWifi: Boolean = false): Boolean {
        val p = prefs(c)
        if (!p.getBoolean(KEY, false)) return false
        val ledger = CategoryLedger(c.app, uid, GROUP)
        val denied = { !CategoryBackup.granted(c, Manifest.permission.READ_CONTACTS) }
        if (denied()) { ledger.recordFailure("permission_denied"); return false }
        if (!CategoryBackup.canSend(c, p.getBoolean(WIFI, true) && !ignoreWifi) { waitingForWifi = it }) return false
        if (c.userId != uid) return false
        val export = try { exportAll(c) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
        if (export == null) { ledger.recordFailure(if (denied()) "permission_denied" else "export_failed"); return false }
        val (data, asked) = export
        val count = countVCards(data)
        if (count < asked || !verifyVCards(data, count)) { ledger.recordFailure("verify_failed"); return false }
        val folder = try { CategoryBackup.folder(c, ledger, FOLDER) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
        if (folder == null) { ledger.recordFailure("upload_failed"); return false }
        val existing = try { CategoryBackup.filesByName(c, folder)[FILE] } catch (e: CancellationException) { throw e } catch (_: Throwable) {
            ledger.recordFailure("upload_failed"); return false
        }
        // No count of our own yet: a much smaller file than the one in Drive is not a better one.
        if (!force && (ledger.verifiedCount ?: 0) <= 0 && existing != null && data.size * 2L < existing.sizeBytes.toLong()) {
            ledger.recordFailure("incomplete_export", refused = count)
            return false
        }
        when (val gate = CategoryBackup.gate(count, ledger.verifiedCount ?: 0, existing != null, force)) {
            is CategoryGate.Refuse -> { ledger.recordFailure(gate.code, gate.refused, gate.stored); return false }
            is CategoryGate.Proceed -> gate.stored?.let { ledger.setVerified(it) }
        }
        ledger.recordScan(count)
        val digest = CategoryBackup.sha256Hex(data)
        // Only when the copy is still there: it can have been deleted in Drive.
        if (existing != null && ledger.digest(STATE) == digest) { ledger.recordSuccess(count, uploaded = false); return true }
        if (c.userId != uid) return false
        if (!CategoryBackup.upload(c, folder, FILE, MIME, existing, data)) { ledger.recordFailure("upload_failed"); return false }
        ledger.putDigest(STATE, digest)
        ledger.recordSuccess(count, uploaded = true)
        return true
    }

    private fun countVCards(data: ByteArray): Int =
        String(data, Charsets.UTF_8).split("\r\n", "\n").count { it.trim().equals("BEGIN:VCARD", ignoreCase = true) }

    /** The whole address book as vCards, 50 contacts at a time, and how many contacts were asked for. */
    private fun exportAll(c: LiveContext): Pair<ByteArray, Int>? {
        val resolver = c.app.contentResolver
        val keys = LinkedHashSet<String>()
        val rows = resolver.query(
            ContactsContract.Contacts.CONTENT_URI, arrayOf(ContactsContract.Contacts.LOOKUP_KEY),
            null, null, ContactsContract.Contacts._ID + " ASC",
        ) ?: throw IllegalStateException("contacts gave no answer")
        rows.use { while (it.moveToNext()) { val k = it.getString(0); if (!k.isNullOrEmpty()) keys += k } }
        val out = ByteArrayOutputStream()
        for (chunk in keys.toList().chunked(50)) {
            val uri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_MULTI_VCARD_URI, Uri.encode(chunk.joinToString(":")))
            val part = resolver.openInputStream(uri)?.use { CategoryBackup.readLimited(it) } ?: return null
            if (out.size().toLong() + part.size > MAX_EXPORT) return null
            out.write(part, 0, part.size)
        }
        return out.toByteArray() to keys.size
    }

    private fun verifyVCards(data: ByteArray, expected: Int): Boolean {
        var begin = 0; var end = 0; var depth = 0
        for (raw in String(data, Charsets.UTF_8).split("\r\n", "\n")) {
            when (raw.trim().uppercase()) {
                "BEGIN:VCARD" -> { begin++; depth++ }
                "END:VCARD" -> { end++; depth--; if (depth < 0) return false }
            }
        }
        return begin == expected && end == expected && depth == 0
    }

    private suspend fun open() {
        val c = installed ?: return
        val uid = c.userId ?: return
        if (!prefs(c).getBoolean(KEY, false)) return
        observe(c)
        val ledger = CategoryLedger(c.app, uid, GROUP)
        val last = ledger.lastRunAt
        if (ledger.lastRunStatus == "ok" && last != null && System.currentTimeMillis() - last < DUE_MS) return
        schedule()
    }
    private fun close() { stopObserver(); job?.cancel(); job = null }
    private fun clear(): Boolean { close(); return true }
    private fun schedule() {
        if (installed == null || running.get()) return
        job?.cancel()
        job = scope.launch { backup(false) }
    }
    private fun changed() {
        val c = installed ?: return
        if (prefs(c).getBoolean(KEY, false)) schedule()
    }
    private fun observe(c: LiveContext) {
        if (observer != null) return
        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { changed() }
            override fun onChange(selfChange: Boolean, uri: Uri?) { changed() }
        }
        runCatching { c.app.contentResolver.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, obs) }
            .onSuccess { observer = obs }
    }
    private fun stopObserver() {
        val obs = observer ?: return
        observer = null
        runCatching { installed?.app?.contentResolver?.unregisterContentObserver(obs) }
    }
    private fun prefs(c: LiveContext): SharedPreferences = c.app.getSharedPreferences(SP, Context.MODE_PRIVATE)
}
