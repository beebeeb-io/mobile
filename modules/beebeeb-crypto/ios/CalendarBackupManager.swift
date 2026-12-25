import Foundation
import EventKit
import CryptoKit

final class CalendarBackupManager {
  static let shared = CalendarBackupManager()
  private static let lastHashPrefix = "io.beebeeb.calendarBackupLastHash."
  private static let lastScanAtKey = "io.beebeeb.calendarBackupLastScanAt"
  private static let lastScanCountKey = "io.beebeeb.calendarBackupLastScanCount"
  private static let lastUploadAtKey = "io.beebeeb.calendarBackupLastUploadAt"
  /// Per-calendar dedup keys fold the stable EventKit calendar identifier AND
  /// the account id into one digest, so there is no single "has THIS account ever
  /// successfully uploaded" key to check directly — unlike
  /// `ContactsBackupManager.hashKey(for:)`, which IS already scoped to just
  /// the account. Recorded on every successful upload (`recordUploadSuccess`
  /// below) so `enable()`'s warm-up path can tell "never successfully
  /// uploaded for this account" apart from "uploaded, just no NEW calendar
  /// changes since" WITHOUT enumerating every calendar before EventKit
  /// access has even been granted.
  private static let lastUploadedAccountKey = "io.beebeeb.calendarBackupLastUploadedAccount"

  private static let runAccountKey = "io.beebeeb.calendarBackupRunAccount"
  /// The ids of the files this phone wrote, per account and calendar.
  private static let ownFilesPrefix = "io.beebeeb.calendarBackupFiles."
  private static let identityVersionPrefix = "io.beebeeb.calendarBackupIdentityVersion."

  /// Progress of the run in flight, read by `status()`. In memory only: a
  /// run that dies with the process must not leave "running" behind.
  private let stateLock = NSLock()
  private var isRunning = false
  private var _waitsForWifi = false
  private var missedRun = false

  /// "Wi-Fi only" while on mobile data: a run waits, and starts by itself when
  /// this ends. Never set = off; the old app does not use it.
  var waitsForWifi: Bool {
    get { stateLock.lock(); defer { stateLock.unlock() }; return _waitsForWifi }
    set {
      stateLock.lock()
      _waitsForWifi = newValue
      let runs = !newValue && missedRun
      if runs { missedRun = false }
      stateLock.unlock()
      if runs { backup() }
    }
  }

  private func mustWaitForWifi() -> Bool {
    stateLock.lock(); defer { stateLock.unlock() }
    if _waitsForWifi { missedRun = true }
    return _waitsForWifi
  }
  private var progressDone = 0
  private var progressTotal = 0

  /// Record of the last runs, scoped to the bound account so an account
  /// switch never shows the previous account's backup as this one's.
  private var ledger: CategoryRunLedger {
    let id = accountId ?? UserDefaults.standard.string(forKey: Self.runAccountKey)
    return CategoryRunLedger(
      defaults: .standard,
      prefix: "io.beebeeb.calendarBackupRun.\(id.map(Self.accountDigest) ?? "unbound")."
    )
  }

  /// Asked for while a run was going, which may have read the calendar before
  /// the change: one more run follows it. The value is that run's `force`.
  private var rerun: Bool?

  private func beginRun(force: Bool) -> Bool {
    stateLock.lock(); defer { stateLock.unlock() }
    if isRunning {
      rerun = force || rerun == true
      return false
    }
    isRunning = true
    progressDone = 0
    progressTotal = 0
    return true
  }

  private func setProgress(done: Int, total: Int) {
    stateLock.lock(); defer { stateLock.unlock() }
    progressDone = done
    progressTotal = total
  }

  private func endRun() {
    stateLock.lock()
    isRunning = false
    let next = rerun
    rerun = nil
    stateLock.unlock()
    if let next { backup(force: next) }
  }

  private static var isPermissionDenied: Bool {
    let status = EKEventStore.authorizationStatus(for: .event)
    if status == .denied || status == .restricted { return true }
    if #available(iOS 17.0, *), status == .writeOnly { return true }
    return false
  }

  private let store = EKEventStore()
  /// Written and read on several threads, like the state above.
  private var _authToken: String?
  private var _accountId: String?
  private var authToken: String? {
    get { stateLock.lock(); defer { stateLock.unlock() }; return _authToken }
    set { stateLock.lock(); _authToken = newValue; stateLock.unlock() }
  }
  /// Task 1531 [P0]: the account `authToken` belongs to. Set alongside
  /// `authToken` by `enable(authToken:userId:)`, cleared alongside it by
  /// `disable()`. Passed to `NativeEncryptedBackupUploader` on every upload
  /// so a stale in-flight export can't land in the wrong account's vault
  /// after an account switch — see `NativeEncryptedBackupUploader.upload`.
  private var accountId: String? {
    get { stateLock.lock(); defer { stateLock.unlock() }; return _accountId }
    set { stateLock.lock(); _accountId = newValue; stateLock.unlock() }
  }

  /// Whether this manager currently believes Calendar backup is enabled
  /// (has a bound account). Read by `disablePhotoBackup`
  /// (BeebeebCryptoModule.swift) — task 1531 [P1-A follow-up], round 5 —
  /// to decide whether turning off Camera Roll backup ALONE may also clear
  /// the shared `NativeBackupEngine.currentAccountId` that Calendar backup
  /// now binds to via `bindAccount`.
  var isBound: Bool { accountId != nil }

  private var parentFolderId: String? {
    get { UserDefaults.standard.string(forKey: "io.beebeeb.calendarBackupParentFolderId") }
    set {
      if let newValue, !newValue.isEmpty {
        UserDefaults.standard.set(newValue, forKey: "io.beebeeb.calendarBackupParentFolderId")
      } else {
        UserDefaults.standard.removeObject(forKey: "io.beebeeb.calendarBackupParentFolderId")
      }
    }
  }

  // Server URL is keychain-only (task 0430). No localhost fallback (task 0442) —
  // workspace rule forbids defaulting to dev hosts in production code paths.
  // Returns nil when the keychain slot is empty; the upload site guards and
  // aborts cleanly.
  private var serverBaseURL: String? {
    KeychainManager.loadString(key: "io.beebeeb.serverURL")
  }

  private init() {
    NotificationCenter.default.addObserver(
      forName: Notification.Name.EKEventStoreChanged,
      object: nil,
      queue: .main
    ) { [weak self] _ in
      guard self?.authToken != nil, self?.accountId != nil else { return }
      self?.backup()
    }
  }

  /// Bind the manager and shared native engine to an account without asking
  /// for permission and without starting an export. Manual UI actions use this
  /// before `backupNow`, so a forced request cannot race an automatic run.
  func prepare(authToken: String, userId: String) {
    self.authToken = authToken
    self.accountId = userId
    UserDefaults.standard.set(userId, forKey: Self.runAccountKey)
    // Task 1531 [P2] round 6 (delta review 3, finding N3): also mirror the
    // token into the ENGINE's own Keychain slot (`io.beebeeb.backupToken`,
    // via `NativeBackupEngine.token`'s setter) — not just this manager's
    // private `authToken` above. See `ContactsBackupManager.enable`'s
    // matching comment for the full rationale: without this, a
    // Calendar-only user (Camera Roll backup never enabled) left that
    // Keychain slot nil forever, so every later `mirrorSessionToAppGroup`
    // call compared a nil `previousToken` against the current token, always
    // saw a "change", and spuriously unbound `currentAccountId` + dropped
    // the cached master-key handle.
    NativeBackupEngine.shared.token = authToken
    // Task 1531 [P1-A] (round 5 delta review): bind at the ENGINE level
    // too — `NativeEncryptedBackupUploader.requireAccountBinding` reads
    // `NativeBackupEngine.shared.currentAccountId`, NOT this class's own
    // `accountId` above. Without this call a Calendar-only user (Camera
    // Roll backup never enabled) had `currentAccountId == nil` forever and
    // every upload refused with `.accountMismatch`. Also purges any staged
    // Camera-Roll ciphertext left by a DIFFERENT previous account on this
    // device as a side effect — the same purge `enablePhotoBackup` already
    // triggers via `start()`, now guaranteed regardless of which backup
    // surface is enabled first.
    NativeBackupEngine.shared.bindAccount(userId: userId)
    RuntimeTrace.event("backup.calendar.prepare")
  }

  func enable(authToken: String, userId: String, runNow: Bool = true) {
    prepare(authToken: authToken, userId: userId)
    if runNow { NativeBackupEngine.shared.clearAuxiliaryAccountRefusal(accountId: userId) }
    RuntimeTrace.event("backup.calendar.enable", ["runNow": runNow])
    // Task 1531 [P2] round 6 (finding N2): see the matching comment in
    // ContactsBackupManager.enable — a refused/failed upload never records
    // success state (P1-B, round 5), but the warm-up path
    // (`resumeCalendarBackup`, `runNow: false`) skips `backup()` entirely,
    // so a refused export sits un-retried until the next real calendar
    // edit fires an EventKit notification. Run once on warm-up too when
    // this account has never recorded a successful calendar upload at all.
    let hasUploadedForThisAccount =
      UserDefaults.standard.string(forKey: Self.lastUploadedAccountKey) == Self.accountDigest(userId)
    let needsIdentityMigration = Self.identityMigrationRequired(accountId: userId)
    requestAccessAndBackup(runNow: runNow || !hasUploadedForThisAccount || needsIdentityMigration)
  }

  func disable() {
    authToken = nil
    accountId = nil
    stateLock.lock(); defer { stateLock.unlock() }
    missedRun = false
    rerun = nil
  }

  /// Task 0819: self-heal after the server-side backup copy is gone. Clears the
  /// scan/upload timestamps AND EVERY per-calendar SHA dedup digest (all keys
  /// under `lastHashPrefix`) so the next run RE-UPLOADS each calendar instead of
  /// being suppressed as "unchanged", and the status tile resets. Data-safe —
  /// only local UserDefaults bookkeeping is cleared; the calendars themselves and
  /// the configured parent folder are kept.
  func reset() {
    let defaults = UserDefaults.standard
    for key in defaults.dictionaryRepresentation().keys where key.hasPrefix(Self.lastHashPrefix) || key.hasPrefix(Self.ownFilesPrefix) {
      defaults.removeObject(forKey: key)
    }
    defaults.removeObject(forKey: Self.lastScanAtKey)
    defaults.removeObject(forKey: Self.lastScanCountKey)
    defaults.removeObject(forKey: Self.lastUploadAtKey)
    if let id = accountId ?? defaults.string(forKey: Self.runAccountKey) {
      defaults.removeObject(forKey: Self.identityVersionKey(accountId: id))
    }
    ledger.reset()
    RuntimeTrace.event("backup.calendar.reset")
  }

  /// The file this phone wrote last, per calendar (`CalendarBackupIdentity.itemKey`).
  var newestFiles: [String: String] {
    let defaults = UserDefaults.standard
    var files: [String: String] = [:]
    for key in defaults.dictionaryRepresentation().keys where key.hasPrefix(Self.ownFilesPrefix) {
      files[String(key.dropFirst(Self.ownFilesPrefix.count))] = defaults.stringArray(forKey: key)?.last
    }
    return files
  }

  /// The server no longer has the file of this calendar: the next run sends it
  /// again, however few events there are now.
  func forget(_ itemKey: String) {
    UserDefaults.standard.removeObject(forKey: Self.ownFilesPrefix + itemKey)
    UserDefaults.standard.removeObject(forKey: Self.stateKey(itemKey))
    ledger.setItemCount(0, for: itemKey)
  }

  /// Version the digest namespace with the filename projection. When that
  /// projection changes, an older digest cannot suppress the one-time
  /// migration upload under the new stable filename.
  private static func stateKey(_ itemKey: String) -> String {
    lastHashPrefix + "v\(CalendarBackupIdentity.currentVersion)." + itemKey
  }

  func configure(parentFolderId: String?) {
    self.parentFolderId = parentFolderId
    RuntimeTrace.event("backup.calendar.configure", [
      "hasParentFolder": !(parentFolderId?.isEmpty ?? true),
    ])
  }

  @discardableResult
  func backup(force: Bool = false) -> CategoryBackupRunAdmission {
    guard !NativeBackupEngine.shared.accountUploadRefused else { return .accountRefused }
    guard let token = authToken, let accountId, !accountId.isEmpty else { return .notBound }
    guard !mustWaitForWifi() else { return .waitingForWifi }
    guard beginRun(force: force) else { return .alreadyRunning }
    RuntimeTrace.event("backup.calendar.start")
    let runLedger = ledger
    DispatchQueue.global(qos: .background).async { [weak self] in
      guard let self else { return }
      if Self.isPermissionDenied {
        runLedger.recordFailure(code: "permission_denied")
        self.endRun()
        return
      }
      let calendars = self.store.calendars(for: .event)
      RuntimeTrace.event("backup.calendar.enumerated", ["calendarCount": calendars.count])
      // Read every calendar first so progress can say "120 of 512".
      var batches: [(cal: EKCalendar, events: [EKEvent])] = []
      for cal in calendars {
        let events = self.events(of: cal)
        if !events.isEmpty { batches.append((cal, events)) }
      }
      let scannedEventCount = batches.reduce(0) { $0 + $1.events.count }
      // Zero events, or far fewer than the last verified backup, is more
      // likely a calendar store that is off or still syncing: keep the backup.
      // This total check is the coarse guard; each calendar is also checked
      // against its own baseline below, so one calendar cannot shrink behind
      // the others.
      if let reason = BackupExportVerification.incompleteReason(count: scannedEventCount, lastVerified: runLedger.lastVerifiedCount, force: force) {
        RuntimeTrace.event("backup.calendar.incomplete", ["count": scannedEventCount, "lastVerified": runLedger.lastVerifiedCount ?? -1])
        runLedger.recordFailure(code: reason, refusedCount: scannedEventCount)
        self.endRun()
        return
      }
      self.setProgress(done: 0, total: scannedEventCount)
      var done = 0
      var failureCode: String?
      var uploadedAny = false
      var totalBytes = 0
      var refusedCode: String?
      var baselineTotal = 0
      var fetcher: CategoryBackupBaselineFetcher?
      AsyncSerialPipeline.forEach(
        batches,
        start: { calAndEvents, next in
          let (cal, events) = calAndEvents
          let finishBatch = {
            done += events.count
            self.setProgress(done: done, total: scannedEventCount)
            next()
          }
          let ical = self.exportICal(calendar: cal, events: events)
          guard let data = ical.data(using: .utf8) else {
            failureCode = failureCode ?? "export_failed"
            finishBatch()
            return
          }
          // Parse the file back before it leaves the device: a mismatch or a
          // file that does not parse fails this calendar and its previous
          // backup stays in place.
          let outcome = BackupExportVerification.verifyICal(data, expected: events.count)
          guard outcome.ok else {
            RuntimeTrace.event("backup.calendar.verify_failed", ["reason": outcome.reason ?? "unknown"])
            failureCode = "verify_failed"
            finishBatch()
            return
          }
          // Per-calendar baseline: this device's verified count for this
          // calendar, or, when it has none, the calendar's file on the server.
          let identity = CalendarBackupIdentity(
            accountId: accountId,
            calendarIdentifier: cal.calendarIdentifier
          )
          let itemKey = identity.itemKey
          let localCount = runLedger.itemCount(for: itemKey)
          let gate = BackupExportVerification.gate(
            count: events.count,
            localBaseline: localCount,
            force: force,
            serverBaseline: {
              guard let base = self.serverBaseURL, let folder = self.parentFolderId, !folder.isEmpty else { return .unavailable }
              if fetcher == nil { fetcher = CategoryBackupBaselineFetcher(apiUrl: base, token: token, parentFolderId: folder) }
              return fetcher!.baseline(fileName: identity.fileName, count: BackupExportVerification.countICalEvents)
            })
          switch gate {
          case .refuse(let code, _, let stored):
            if let stored { runLedger.setItemCount(stored, for: itemKey) }
            baselineTotal += stored ?? localCount ?? events.count
            RuntimeTrace.event("backup.calendar.refused", ["code": code, "eventCount": events.count])
            if code == "incomplete_export" { refusedCode = code } else if refusedCode == nil { failureCode = code }
            finishBatch()
            return
          case .proceed(let stored):
            if let stored { runLedger.setItemCount(stored, for: itemKey) }
            baselineTotal += stored ?? localCount ?? events.count
          }
          totalBytes += data.count
          // The per-calendar dedup key also folds in `accountId` — an
          // account switch (A → B) with an identical calendar must still
          // upload once for B, not skip because it hash-matches A's last
          // upload of the SAME calendar title.
          let stateKey = Self.stateKey(identity.itemKey)
          let digest = Self.contentDigest(data: data)
          guard self.shouldUpload(digest: digest, stateKey: stateKey) else {
            RuntimeTrace.event("backup.calendar.skipped_unchanged", ["eventCount": events.count])
            runLedger.setItemCount(events.count, for: itemKey)
            finishBatch()
            return
          }
          let fileName = identity.fileName
          let uploadStarted = BackupExportVerification.uploadIfVerified(outcome) {
            self.upload(data: data, fileName: fileName, token: token, accountId: accountId, stateKey: stateKey, digest: digest, ownFilesKey: Self.ownFilesPrefix + itemKey) { ok in
              if ok { uploadedAny = true; runLedger.setItemCount(events.count, for: itemKey) } else { failureCode = "upload_failed" }
              finishBatch()
            }
          }
          if !uploadStarted {
            failureCode = "verify_failed"
            finishBatch()
          }
        },
        completion: {
          self.recordScan(count: scannedEventCount)
          if let refusedCode {
            // The numbers the "Back up anyway" prompt shows: what the calendars
            // held before this run against what this run found.
            runLedger.setVerifiedCount(baselineTotal)
            runLedger.recordFailure(code: refusedCode, refusedCount: scannedEventCount)
          } else if let failureCode {
            runLedger.recordFailure(code: failureCode)
          } else {
            runLedger.recordSuccess(count: scannedEventCount, bytes: totalBytes, uploaded: uploadedAny)
            Self.recordIdentityVersion(accountId: accountId)
          }
          self.endRun()
        }
      )
    }
    return .started
  }

  /// Run now: used by "Back up now" and when access is granted after a denial.
  @discardableResult
  func backupNow(force: Bool = false) -> CategoryBackupRunAdmission {
    backup(force: force)
  }

  func status() -> [String: Any] {
    let defaults = UserDefaults.standard
    let hasCalendarHash = defaults.dictionaryRepresentation().keys.contains { key in
      key.hasPrefix(Self.lastHashPrefix)
    }
    let hasKnownBackupState =
      hasCalendarHash ||
      defaults.string(forKey: Self.lastScanAtKey) != nil ||
      defaults.string(forKey: Self.lastUploadAtKey) != nil
    stateLock.lock()
    let running = isRunning, done = progressDone, total = progressTotal, waiting = _waitsForWifi && missedRun
    stateLock.unlock()
    var result: [String: Any] = [
      "running": running,
      "waitingForWifi": waiting,
      "progressDone": done,
      "progressTotal": total,
      "permissionDenied": Self.isPermissionDenied,
      "lastScanAt": defaults.string(forKey: Self.lastScanAtKey) as Any? ?? NSNull(),
      "lastScanCount": defaults.integer(forKey: Self.lastScanCountKey),
      "lastUploadAt": defaults.string(forKey: Self.lastUploadAtKey) as Any? ?? NSNull(),
      "hasParentFolder": !(parentFolderId?.isEmpty ?? true),
      // Task 0819: the category folder id (Calendar/) so the reconcile can detect
      // it's gone from /files/index and trigger a self-heal reset.
      "parentFolderId": parentFolderId as Any? ?? NSNull(),
      "hasKnownBackupState": hasKnownBackupState
    ]
    for (key, value) in ledger.fields() { result[key] = value }
    return result
  }

  private func requestAccessAndBackup(runNow: Bool) {
    if #available(iOS 17.0, *) {
      store.requestFullAccessToEvents { [weak self] granted, _ in
        RuntimeTrace.event("backup.calendar.permission", ["granted": granted])
        guard granted else {
          self?.ledger.recordFailure(code: "permission_denied")
          return
        }
        if runNow {
          self?.backup()
        }
      }
    } else {
      store.requestAccess(to: .event) { [weak self] granted, _ in
        RuntimeTrace.event("backup.calendar.permission", ["granted": granted])
        guard granted else {
          self?.ledger.recordFailure(code: "permission_denied")
          return
        }
        if runNow {
          self?.backup()
        }
      }
    }
  }

  /// The window that is saved: 1990 to at least two years ahead, on whole
  /// calendar years, so an unchanged calendar gives the same file every day.
  /// The start never moves: a new file replaces the one before, so what falls
  /// out of the window would be lost.
  /// EventKit answers at most four years per question and silently leaves out
  /// the rest, so it is asked in parts; an event on a border comes back twice.
  private func events(of cal: EKCalendar) -> [EKEvent] {
    let years = Calendar(identifier: .gregorian)
    let thisYear = years.dateInterval(of: .year, for: Date())!.start
    let end = years.date(byAdding: .year, value: 3, to: thisYear)!
    var borders = [years.date(from: DateComponents(year: 1990, month: 1, day: 1))!]
    while borders.last! < end { borders.append(min(end, years.date(byAdding: .year, value: 3, to: borders.last!)!)) }
    var seen = Set<String>()
    var found: [EKEvent] = []
    for (start, end) in zip(borders, borders.dropFirst()) {
      for event in store.events(matching: store.predicateForEvents(withStart: start, end: end, calendars: [cal])) {
        let slot = (event.occurrenceDate ?? event.startDate).timeIntervalSince1970
        if seen.insert("\(Self.identifier(event))|\(slot)|\(event.startDate.timeIntervalSince1970)").inserted { found.append(event) }
      }
    }
    return found
  }

  private static func identifier(_ event: EKEvent) -> String {
    event.eventIdentifier ?? event.calendarItemIdentifier
  }

  /// Build an RFC 5545 iCalendar file for a single EKCalendar.
  /// - One file per calendar, DTSTAMP on every VEVENT (§3.6.1), 75-octet line
  ///   folding (§3.1), `METHOD:PUBLISH` + `X-WR-CALNAME` for client interop.
  /// - Every occurrence of a repeating event is an event of its own: its UID is
  ///   the event's id plus the start it has in the series. A moved occurrence
  ///   keeps that start in its UID and carries its new time; a deleted one is
  ///   not listed by EventKit and so not in the file.
  /// - A time is written in UTC, whatever zone the event was made in: the same
  ///   moment. An event without a zone ("floating") keeps its clock time.
  /// - A whole day is a date in the phone's own zone; DTEND is the day after.
  /// - Nothing in the file depends on when it was made, so the same calendar
  ///   gives the same bytes and is not sent again.
  private func exportICal(calendar: EKCalendar, events: [EKEvent]) -> String {
    var days = Calendar(identifier: .gregorian)
    days.timeZone = .current
    func formatter(_ format: String, _ zone: TimeZone) -> DateFormatter {
      let formatter = DateFormatter()
      formatter.locale = Locale(identifier: "en_US_POSIX")
      formatter.calendar = days
      formatter.timeZone = zone
      formatter.dateFormat = format
      return formatter
    }
    let utc = formatter("yyyyMMdd'T'HHmmss'Z'", TimeZone(identifier: "UTC")!)
    let clock = formatter("yyyyMMdd'T'HHmmss", days.timeZone)
    let day = formatter("yyyyMMdd", days.timeZone)

    var times: [String: Int] = [:]
    for event in events { times[Self.identifier(event), default: 0] += 1 }
    let listed = events.map { event -> (uid: String, event: EKEvent) in
      let id = Self.identifier(event)
      guard event.hasRecurrenceRules || event.isDetached || times[id, default: 0] > 1 else { return (id, event) }
      let slot: Date = event.occurrenceDate ?? event.startDate
      return ("\(id)-\((event.isAllDay ? day : event.timeZone == nil ? clock : utc).string(from: slot))", event)
    }.sorted { ($0.event.startDate, $0.uid) < ($1.event.startDate, $1.uid) }

    var lines: [String] = []
    lines.append("BEGIN:VCALENDAR")
    lines.append("VERSION:2.0")
    lines.append("PRODID:-//Beebeeb//EN")
    lines.append("CALSCALE:GREGORIAN")
    lines.append("METHOD:PUBLISH")
    lines.append("X-WR-CALNAME:\(icalEscape(calendar.title))")

    for (uid, event) in listed {
      let start: Date = event.startDate, end: Date = max(event.startDate, event.endDate)
      lines.append("BEGIN:VEVENT")
      lines.append("UID:\(icalEscape(uid))")
      lines.append("DTSTAMP:\(utc.string(from: event.lastModifiedDate ?? event.creationDate ?? start))")
      lines.append("SUMMARY:\(icalEscape(event.title ?? ""))")

      if event.isAllDay {
        // EventKit ends a whole day at its last second; an end at midnight belongs to the day before.
        let last = max(start, end.addingTimeInterval(-1))
        let after = days.date(byAdding: .day, value: 1, to: days.startOfDay(for: last)) ?? end
        lines.append("DTSTART;VALUE=DATE:\(day.string(from: start))")
        lines.append("DTEND;VALUE=DATE:\(day.string(from: after))")
      } else {
        let time = event.timeZone == nil ? clock : utc
        lines.append("DTSTART:\(time.string(from: start))")
        lines.append("DTEND:\(time.string(from: end))")
      }

      if event.status == .canceled { lines.append("STATUS:CANCELLED") }
      if let notes = event.notes, !notes.isEmpty {
        lines.append("DESCRIPTION:\(icalEscape(notes))")
      }
      if let location = event.location, !location.isEmpty {
        lines.append("LOCATION:\(icalEscape(location))")
      }
      if let url = event.url { lines.append("URL:\(url.absoluteString)") }
      // Guests are left out: a calendar that reads the file could invite them again.
      for alarm in event.alarms ?? [] where alarm.structuredLocation == nil {
        let seconds = Int(alarm.relativeOffset)
        lines.append("BEGIN:VALARM")
        lines.append("ACTION:DISPLAY")
        lines.append("DESCRIPTION:\(icalEscape(event.title ?? ""))")
        lines.append(alarm.absoluteDate.map { "TRIGGER;VALUE=DATE-TIME:\(utc.string(from: $0))" }
          ?? "TRIGGER:\(seconds < 0 ? "-" : "")PT\(abs(seconds))S")
        lines.append("END:VALARM")
      }
      lines.append("END:VEVENT")
    }

    lines.append("END:VCALENDAR")
    return lines.map { foldLine($0) }.joined(separator: "\r\n")
  }

  /// RFC 5545 §3.1 line folding: lines MUST NOT exceed 75 octets. Long lines
  /// are split between any two characters by inserting CRLF + a single space
  /// (or HTAB). The continuation's leading space is part of the 75-octet
  /// limit, so continuation chunks carry up to 74 octets of content.
  ///
  /// Splits on Unicode scalar boundaries so a multi-byte UTF-8 sequence is
  /// never sliced — a literal byte-count split would corrupt characters like
  /// emoji or accented letters that legitimately appear in calendar notes.
  private func foldLine(_ line: String) -> String {
    if line.utf8.count <= 75 { return line }

    var result = ""
    var currentChunk = ""
    var currentBytes = 0
    var isFirstChunk = true

    for scalar in line.unicodeScalars {
      let scalarBytes = String(scalar).utf8.count
      let chunkLimit = isFirstChunk ? 75 : 74
      if currentBytes + scalarBytes > chunkLimit {
        if isFirstChunk {
          result = currentChunk
          isFirstChunk = false
        } else {
          result += "\r\n " + currentChunk
        }
        currentChunk = String(scalar)
        currentBytes = scalarBytes
      } else {
        currentChunk += String(scalar)
        currentBytes += scalarBytes
      }
    }

    if isFirstChunk {
      result = currentChunk
    } else if !currentChunk.isEmpty {
      result += "\r\n " + currentChunk
    }
    return result
  }

  private static func contentDigest(data: Data) -> String {
    SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
  }

  /// Task 1531 [P2] round 6 (finding N2): SHA-256 hex digest of a bare
  /// account id — see `lastUploadedAccountKey`'s doc comment. Deliberately
  /// a SEPARATE hash from `CalendarBackupIdentity.itemKey` (which mixes in the
  /// stable EventKit identifier too): this must be reproducible from `userId` alone, before
  /// any calendar has even been enumerated.
  private static func accountDigest(_ accountId: String) -> String {
    SHA256.hash(data: Data(accountId.utf8)).map { String(format: "%02x", $0) }.joined()
  }

  private static func identityVersionKey(accountId: String) -> String {
    identityVersionPrefix + accountDigest(accountId)
  }

  private static func identityMigrationRequired(accountId: String) -> Bool {
    let stored = UserDefaults.standard.object(forKey: identityVersionKey(accountId: accountId)) as? Int
    return CalendarBackupIdentity.requiresMigration(storedVersion: stored)
  }

  private static func recordIdentityVersion(accountId: String) {
    UserDefaults.standard.set(
      CalendarBackupIdentity.currentVersion,
      forKey: identityVersionKey(accountId: accountId)
    )
  }

  /// Task 1531 [P1-B] (round 5 delta review): READ-ONLY — reports whether
  /// `digest` differs from the digest last SUCCESSFULLY uploaded for this
  /// `stateKey` (already scoped by stable calendar id + account). The previous version wrote the digest here,
  /// BEFORE the upload ran, so a refused/failed upload (network error,
  /// account-mismatch refusal, no cached master key — see
  /// `NativeEncryptedBackupUploader`) was indistinguishable from a
  /// completed one: the export was silently treated as "already backed up"
  /// forever, or until that calendar changed again. State is now written
  /// only by `recordUploadSuccess`, from the upload's own success callback.
  private func shouldUpload(digest: String, stateKey: String) -> Bool {
    UserDefaults.standard.string(forKey: stateKey) != digest
  }

  private func recordScan(count: Int) {
    let now = ISO8601DateFormatter().string(from: Date())
    let defaults = UserDefaults.standard
    defaults.set(now, forKey: Self.lastScanAtKey)
    defaults.set(count, forKey: Self.lastScanCountKey)
    RuntimeTrace.event("backup.calendar.scan_recorded", [
      "eventCount": count,
      "lastScanAt": now
    ])
  }

  /// Task 1531 [P1-B] (round 5 delta review): records the dedup digest ONLY
  /// on confirmed upload success — see `upload()`'s `.success` branch, the
  /// sole caller. `shouldUpload` above never writes state itself.
  ///
  /// Task 1531 [P2] round 6 (finding N2): also records `accountId` — hashed
  /// via `accountDigest` — under `lastUploadedAccountKey`, so `enable()`'s
  /// warm-up path can tell "this account has uploaded at least one
  /// calendar successfully" without needing to enumerate every calendar's
  /// own `CalendarBackupIdentity.itemKey` first.
  private func recordUploadSuccess(digest: String, stateKey: String, accountId: String) {
    let now = ISO8601DateFormatter().string(from: Date())
    let defaults = UserDefaults.standard
    defaults.set(now, forKey: Self.lastUploadAtKey)
    defaults.set(digest, forKey: stateKey)
    defaults.set(Self.accountDigest(accountId), forKey: Self.lastUploadedAccountKey)
  }

  private func icalEscape(_ s: String) -> String {
    s.replacingOccurrences(of: "\\", with: "\\\\")
     .replacingOccurrences(of: "\r\n", with: "\\n")
     .replacingOccurrences(of: "\r", with: "\\n")
     .replacingOccurrences(of: "\n", with: "\\n")
     .replacingOccurrences(of: ";", with: "\\;")
     .replacingOccurrences(of: ",", with: "\\,")
  }

  // TODO: Migrate to Rust uploadEncryptedFile() — requires encrypting chunks to
  // temp files and calling the Rust upload function instead of the Swift HTTP
  // uploader. NativeBackupEngine already demonstrates the pattern. For now this
  // continues using the legacy Swift uploader which still works correctly.
  private func upload(data: Data, fileName: String, token: String, accountId: String, stateKey: String, digest: String, ownFilesKey: String, completion: @escaping (Bool) -> Void) {
    guard let serverBaseURL else {
      RuntimeTrace.event("backup.calendar.upload_aborted", ["reason": "missing_server_url"])
      NSLog("[BeebeebBackup] calendar upload aborted: serverURL not configured in keychain (sign in again to set)")
      completion(false)
      return
    }
    guard let parentFolderId, !parentFolderId.isEmpty else {
      RuntimeTrace.event("backup.calendar.upload_aborted", ["reason": "missing_parent_folder"])
      NSLog("[BeebeebBackup] calendar upload of \(fileName) aborted: backup destination folder not configured")
      completion(false)
      return
    }
    let mimeType = "text/calendar"
    NativeEncryptedBackupUploader.shared.upload(
      plaintext: data,
      fileName: fileName,
      mimeType: mimeType,
      parentFolderId: parentFolderId,
      authToken: token,
      serverBaseURL: serverBaseURL,
      accountId: accountId,
      ownFilesKey: ownFilesKey
    ) { result in
      switch result {
      case .success:
        self.recordUploadSuccess(digest: digest, stateKey: stateKey, accountId: accountId)
        RuntimeTrace.event("backup.calendar.upload_success")
        NSLog("[BeebeebBackup] calendar upload succeeded")
        completion(true)
      case .failure(let error):
        RuntimeTrace.event("backup.calendar.upload_failed", ["error": error.localizedDescription])
        NSLog("[BeebeebBackup] calendar upload of \(fileName) failed: \(error.localizedDescription)")
        completion(false)
      }
    }
  }
}
