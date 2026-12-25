package io.beebeeb.drive.live.backup

import android.Manifest
import android.content.*
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import io.beebeeb.drive.core.BackupStatus
import io.beebeeb.drive.live.LiveContext
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Calendar backup: one iCalendar file per calendar in `Backups/<device>/Calendar`, named
 * `Calendar--<digest of the calendar identity>.ics` like the phone app's own names. Each file is sent only when
 * its content changed; an export that lost most events is refused until the person says to go on. A changed
 * calendar is a new version of the same file. Events run from five years back to two years ahead.
 */
object CalendarBackup {
    private const val SP = "drive_backup"
    private const val KEY = "calendar_enabled"
    private const val WIFI = "wifi_only"
    private const val FOLDER = "Calendar"
    private const val MIME = "text/calendar"
    private const val GROUP = "calendar"
    private const val DUE_MS = 5 * 60 * 1000L
    private const val YEARS_BACK = 5L
    private const val YEARS_AHEAD = 2L

    private val utcDateTime: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    private val utcDate: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)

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
        c.onSignOut("calendar backup", needsServer = false) { clear() }
        c.onRevoked { close() }
        if (c.userId != null) scope.launch { open() }
    }

    /** What the backup screen shows for calendars, or null when calendar backup is off or signed out. */
    fun category(c: LiveContext? = installed): BackupStatus.Category? {
        val ctx = c ?: installed ?: return null
        val uid = ctx.userId ?: return null
        if (!prefs(ctx).getBoolean(KEY, false)) return null
        return CategoryBackup.category(
            uid, enabled = true, denied = !CategoryBackup.granted(ctx, Manifest.permission.READ_CALENDAR),
            limited = false, running = running.get(), waitingForWifi = waitingForWifi,
            ledger = CategoryLedger(ctx.app, uid, GROUP), kind = BackupStatus.Kind.Calendar,
        )
    }

    /** A screen asked for calendars now; [force] lifts the incomplete-export refusal. */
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
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        } finally {
            running.set(false); waitingForWifi = false
        }
    }

    private data class Cal(val id: Long, val name: String, val account: String, val type: String)
    private data class Ev(
        val id: Long, val title: String, val start: Long, val end: Long?,
        val allDay: Boolean, val desc: String?, val loc: String?,
    )

    private suspend fun runPass(c: LiveContext, uid: String, force: Boolean, ignoreWifi: Boolean = false): Boolean {
        val p = prefs(c)
        if (!p.getBoolean(KEY, false)) return false
        val ledger = CategoryLedger(c.app, uid, GROUP)
        if (!CategoryBackup.granted(c, Manifest.permission.READ_CALENDAR)) { ledger.recordFailure("permission_denied"); return false }
        if (!CategoryBackup.canSend(c, p.getBoolean(WIFI, true) && !ignoreWifi) { waitingForWifi = it }) return false
        if (c.userId != uid) return false
        val now = Instant.now().atZone(ZoneOffset.UTC).truncatedTo(java.time.temporal.ChronoUnit.DAYS)
        val from = now.minusYears(YEARS_BACK).toInstant().toEpochMilli()
        val to = now.plusYears(YEARS_AHEAD).toInstant().toEpochMilli()
        val calendars = try { listCalendars(c.app) } catch (e: CancellationException) { throw e } catch (_: Throwable) {
            ledger.recordFailure(if (!CategoryBackup.granted(c, Manifest.permission.READ_CALENDAR)) "permission_denied" else "export_failed")
            return false
        }
        val batches = ArrayList<Pair<Cal, List<Ev>>>()
        for (cal in calendars) {
            val events = try { eventsOf(c.app, cal.id, from, to) } catch (e: CancellationException) { throw e } catch (_: Throwable) {
                ledger.recordFailure(if (!CategoryBackup.granted(c, Manifest.permission.READ_CALENDAR)) "permission_denied" else "export_failed")
                return false
            }
            if (events.isNotEmpty()) batches += cal to events
        }
        val scanned = batches.sumOf { it.second.size }
        if (scanned == 0) {
            ledger.recordScan(0)
            val verified = ledger.verifiedCount ?: 0
            if (verified > 0) ledger.recordFailure("incomplete_export", refused = 0, verified = verified)
            else ledger.recordFailure("nothing_to_back_up", refused = 0, verified = 0)
            return false
        }
        val folder = try { CategoryBackup.folder(c, ledger, FOLDER) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
        if (folder == null) { ledger.recordFailure("upload_failed"); return false }
        val existingByName = try { CategoryBackup.filesByName(c, folder) } catch (e: CancellationException) { throw e } catch (_: Throwable) {
            ledger.recordFailure("upload_failed"); return false
        }
        val verified = ledger.verifiedCount ?: 0
        if (!force && verified > 0 && scanned * 2 < verified) {
            ledger.recordScan(scanned)
            ledger.recordFailure("incomplete_export", refused = scanned, verified = verified)
            return false
        }
        var uploadedAny = false
        var refusedCode: String? = null
        var failureCode: String? = null
        var baselineTotal = 0
        for ((cal, events) in batches) {
            if (c.userId != uid) return false
            val calId = cal.account + "\u0000" + cal.type + "\u0000" + cal.id
            val itemKey = CategoryBackup.sha256Hex(uid + "\u0000" + calId)
            val fileName = "Calendar--" + CategoryBackup.sha256Hex(calId) + ".ics"
            val localCount = ledger.itemCount(itemKey) ?: 0
            val existing = existingByName[fileName]
            val data = buildICal(cal.name.ifBlank { "Calendar" }, events, calId).toByteArray(Charsets.UTF_8)
            if (!force && localCount <= 0 && existing != null && data.size * 2L < existing.sizeBytes.toLong()) {
                refusedCode = "incomplete_export"
                continue
            }
            when (val gate = CategoryBackup.gate(events.size, localCount, existing != null, force)) {
                is CategoryGate.Refuse -> {
                    if (gate.stored != null) ledger.setItemCount(itemKey, gate.stored)
                    baselineTotal += gate.stored ?: localCount
                    if (gate.code == "incomplete_export") refusedCode = gate.code
                    else if (failureCode == null) failureCode = gate.code
                    continue
                }
                is CategoryGate.Proceed -> {
                    if (gate.stored != null) ledger.setItemCount(itemKey, gate.stored)
                    baselineTotal += gate.stored ?: localCount.takeIf { it > 0 } ?: events.size
                }
            }
            if (!verifyICal(data, events.size)) { if (failureCode == null) failureCode = "verify_failed"; continue }
            val stateKey = "v1." + itemKey
            val digest = CategoryBackup.sha256Hex(data)
            if (existing != null && ledger.digest(stateKey) == digest) { ledger.setItemCount(itemKey, events.size); continue }
            if (CategoryBackup.upload(c, folder, fileName, MIME, existing, data)) {
                uploadedAny = true
                ledger.putDigest(stateKey, digest)
                ledger.setItemCount(itemKey, events.size)
            } else if (failureCode == null) failureCode = "upload_failed"
        }
        ledger.recordScan(scanned)
        return when {
            refusedCode != null -> {
                ledger.setVerified(baselineTotal)
                ledger.recordFailure(refusedCode, refused = scanned, verified = baselineTotal)
                false
            }
            failureCode != null -> { ledger.recordFailure(failureCode); false }
            else -> { ledger.recordSuccess(scanned, uploaded = uploadedAny); true }
        }
    }

    private fun listCalendars(app: Context): List<Cal> {
        val projection = arrayOf(
            CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_NAME, CalendarContract.Calendars.ACCOUNT_TYPE,
        )
        val out = ArrayList<Cal>()
        val answer = app.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, projection, null, null, null)
            ?: throw IllegalStateException("no answer from the calendar")
        answer.use { cursor ->
            while (cursor.moveToNext()) {
                out += Cal(cursor.getLong(0), cursor.getString(1) ?: "", cursor.getString(2) ?: "", cursor.getString(3) ?: "")
            }
        }
        return out
    }

    private fun eventsOf(app: Context, calendarId: Long, from: Long, to: Long): List<Ev> {
        // Every occurrence on its own, so a repeating event is complete.
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().appendPath(from.toString()).appendPath(to.toString()).build()
        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.EVENT_LOCATION,
        )
        val order = CalendarContract.Instances.BEGIN + " ASC, " + CalendarContract.Instances.EVENT_ID + " ASC"
        val out = ArrayList<Ev>()
        val answer = app.contentResolver.query(
            uri, projection, CalendarContract.Instances.CALENDAR_ID + " = ?", arrayOf(calendarId.toString()), order,
        ) ?: throw IllegalStateException("no answer from the calendar")
        answer.use { cursor ->
            while (cursor.moveToNext()) {
                out += Ev(
                    id = cursor.getLong(0), title = cursor.getString(1) ?: "",
                    start = cursor.getLong(2), end = if (cursor.isNull(3)) null else cursor.getLong(3),
                    allDay = cursor.getInt(4) != 0, desc = cursor.getString(5), loc = cursor.getString(6),
                )
            }
        }
        return out
    }

    private fun buildICal(name: String, events: List<Ev>, calId: String): String {
        val sb = StringBuilder()
        fun line(text: String) { sb.append(fold(text)) }
        line("BEGIN:VCALENDAR"); line("VERSION:2.0"); line("PRODID:-//Beebeeb//Drive//EN")
        line("CALSCALE:GREGORIAN"); line("METHOD:PUBLISH")
        line("X-WR-CALNAME:" + escapeText(name))
        for (e in events) {
            line("BEGIN:VEVENT")
            line("UID:" + CategoryBackup.sha256Hex(calId + "\u0000" + e.id + "\u0000" + e.start) + "@beebeeb")
            line("DTSTAMP:" + utcDateTime.format(Instant.ofEpochMilli(e.start)))
            if (e.allDay) {
                line("DTSTART;VALUE=DATE:" + utcDate.format(Instant.ofEpochMilli(e.start)))
                if (e.end != null && e.end > e.start) line("DTEND;VALUE=DATE:" + utcDate.format(Instant.ofEpochMilli(e.end)))
            } else {
                line("DTSTART:" + utcDateTime.format(Instant.ofEpochMilli(e.start)))
                if (e.end != null && e.end > e.start) line("DTEND:" + utcDateTime.format(Instant.ofEpochMilli(e.end)))
            }
            if (e.title.isNotBlank()) line("SUMMARY:" + escapeText(e.title))
            if (!e.desc.isNullOrBlank()) line("DESCRIPTION:" + escapeText(e.desc))
            if (!e.loc.isNullOrBlank()) line("LOCATION:" + escapeText(e.loc))
            line("END:VEVENT")
        }
        line("END:VCALENDAR")
        return sb.toString()
    }

    private fun verifyICal(data: ByteArray, expected: Int): Boolean {
        var beginV = 0; var endV = 0; var beginCal = 0; var endCal = 0
        for (raw in String(data, Charsets.UTF_8).split("\r\n")) {
            when (raw) {
                "BEGIN:VEVENT" -> beginV++
                "END:VEVENT" -> endV++
                "BEGIN:VCALENDAR" -> beginCal++
                "END:VCALENDAR" -> endCal++
            }
        }
        return beginV == expected && endV == expected && beginCal == 1 && endCal == 1
    }

    private fun escapeText(value: String): String {
        val out = StringBuilder(value.length + 8)
        for (ch in value) {
            when (ch) {
                '\\' -> out.append("\\\\")
                ';' -> out.append("\\;")
                ',' -> out.append("\\,")
                '\r' -> {}
                '\n' -> out.append("\\n")
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    /** Folds [line] at 75 octets of UTF-8 with CRLF line endings (RFC 5545). */
    private fun fold(line: String): String {
        val out = StringBuilder(line.length + 8)
        var bytes = 0
        for (cp in line.codePoints().toArray()) {
            val piece = StringBuilder().appendCodePoint(cp).toString()
            val size = piece.toByteArray(Charsets.UTF_8).size
            if (bytes + size > 75) { out.append("\r\n "); bytes = 1 }
            out.append(piece)
            bytes += size
        }
        out.append("\r\n")
        return out.toString()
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
        if (!prefs(c).getBoolean(KEY, false)) return
        schedule()
    }

    private fun observe(c: LiveContext) {
        if (observer != null) return
        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { changed() }
            override fun onChange(selfChange: Boolean, uri: Uri?) { changed() }
        }
        runCatching { c.app.contentResolver.registerContentObserver(CalendarContract.Events.CONTENT_URI, true, obs) }
            .onSuccess { observer = obs }
    }

    private fun stopObserver() {
        val obs = observer ?: return
        observer = null
        runCatching { installed?.app?.contentResolver?.unregisterContentObserver(obs) }
    }

    private fun prefs(c: LiveContext): SharedPreferences = c.app.getSharedPreferences(SP, Context.MODE_PRIVATE)
}
