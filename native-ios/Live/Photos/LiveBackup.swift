import Contacts
import DriveCore
import EventKit
import Foundation
import Network
import Observation
import Photos
import UIKit

@Observable @MainActor final class LiveBackup: BackupService {
    private(set) var status = BackupStatus()
    private(set) var settings = BackupSettings(wifiOnly: true)

    @ObservationIgnored private let c: LiveContext
    @ObservationIgnored private let path = NWPathMonitor()
    @ObservationIgnored private var poll: Task<Void, Never>?
    /// The engine is started once; a lock and unlock do not start it again.
    @ObservationIgnored private var started = false
    @ObservationIgnored private var expensive = false
    @ObservationIgnored private var heldForWifi = false
    /// "Back up anyway" on mobile data, until Wi-Fi is back.
    @ObservationIgnored private var mobileAllowed = false
    /// Why a kind that is on could not start, until it does.
    @ObservationIgnored private var problems: [Part: String] = [:]
    @ObservationIgnored private var starting = false
    /// The engine exists. Making it can block for seconds, so nothing on the main thread is the first to touch it.
    @ObservationIgnored private var built = false
    private let launched = Date.now
    @ObservationIgnored private var refusedAt: Date?
    @ObservationIgnored private var opening = false
    @ObservationIgnored private var signedOut = false
    /// When the account's file list was last compared with the manifest.
    @ObservationIgnored private var compared = Date.distantPast
    /// A pause is being put in place: the item on its way is finished first.
    @ObservationIgnored private var pausing = false
    /// The last of the calls that wait for the engine's list (`offMain`).
    @ObservationIgnored private var atWork: Task<Void, Never>?
    /// Goes up at every stop of the engine: a start asked for before it does not count.
    @ObservationIgnored private var stops = 0

    private enum Part { case photos, contacts, calendar }

    private var engine: NativeBackupEngine { .shared }
    private static let unread = "Your backup setting could not be read, so nothing is backed up. Turn it on again."

    init(_ c: LiveContext) {
        self.c = c
        path.pathUpdateHandler = { [weak self] update in
            // No network at all says nothing about its cost: a hold stays through a tunnel.
            guard update.status == .satisfied else { return }
            Task { @MainActor in
                guard let self else { return }
                self.network(expensive: update.isExpensive)
                // What could not start without a connection starts now.
                if !self.problems.isEmpty || (self.settings.photos && !self.started) { await self.opened() }
            }
        }
        path.start(queue: .global(qos: .utility))
        NotificationCenter.default.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in await self?.opened() }
        }
        c.onOpen { [weak self] in Task { @MainActor in await self?.opened() } }
        c.onClose { [weak self] in
            guard let self else { return }
            poll?.cancel()
            poll = nil
            signedOut = false
            // The session ended from another device: a pause belongs to the sign-in, not the account.
            if self.c.token == nil { self.clearPaused() }
            let locked = LiveDefaults.shared.keepUnlocked != true
            if locked { BeebeebCryptoBridge.clearCachedMasterKey() }
            // The engine holds a key of its own, so behind the lock it only goes on where that was allowed. And when the
            // server ended the session it has nothing to upload with until a new sign-in.
            if built, locked || self.c.token == nil {
                // A start that was on its way may have read the key again.
                await halt { if locked { BeebeebCryptoBridge.clearCachedMasterKey() } }
            }
        }
        c.onSignOut("camera roll, contacts and calendar backup", needsServer: true) { [weak self] in try await self?.signOut() }
    }

    private func build() async {
        guard !built else { return }
        await Task.detached { _ = NativeBackupEngine.shared }.value
        built = true
    }

    /// The engine's calls that wait for its list, one after another and never on the main thread: a scan of the whole
    /// library holds that list for a second or more. After sign-out began nothing more of this runs.
    @discardableResult private func offMain(if wanted: @escaping @MainActor () -> Bool = { true },
                                            _ work: @escaping @Sendable () -> Void) -> Task<Void, Never> {
        let before = atWork
        let task = Task {
            await before?.value
            guard !signedOut, wanted() else { return }
            await Task.detached(operation: work).value
        }
        atWork = task
        return task
    }

    /// Stops the engine, also when its start is still on the way.
    private func halt(then after: @escaping @Sendable () -> Void) async {
        stops += 1
        (started, heldForWifi) = (false, false)
        let engine = engine
        await offMain { engine.stop(); after() }.value
    }

    // MARK: Settings

    private func read() {
        guard let user = c.userID else { return }
        adoptChoice(user)
        let a = LiveDefaults.shared[account: user], albums = a.backupAlbums ?? []
        // The engine has one choice for the whole iPhone: it gets this account's.
        if engine.selectedPhotoAlbumIds != albums { engine.selectedPhotoAlbumIds = albums }
        settings = BackupSettings(
            photos: a.backupPhotos ?? false, contacts: a.backupContacts ?? false, calendar: a.backupCalendar ?? false,
            videos: a.backupVideos ?? true, wifiOnly: a.backupWifiOnly ?? true,
            albums: chosenAlbums(), whileLocked: LiveDefaults.shared.keepUnlocked ?? false,
            paused: Self.isPaused(user))
        // A pause stops the engine's own background starts too; while it is being put in place the item on its way finishes.
        engine.photosOff = !settings.photos || (settings.paused && !pausing)
    }

    // MARK: Pause

    /// The pause is the sign-in's on this iPhone: sign-out clears it.
    private static func pausedKey(_ user: String) -> String { "io.beebeeb.backupPaused.\(user)" }

    private static func isPaused(_ user: String) -> Bool { UserDefaults.standard.bool(forKey: pausedKey(user)) }

    private func setPausedStore(_ on: Bool, user: String) {
        if on { UserDefaults.standard.set(true, forKey: Self.pausedKey(user)) }
        else { UserDefaults.standard.removeObject(forKey: Self.pausedKey(user)) }
    }

    private func clearPaused() {
        if let user = c.userID { setPausedStore(false, user: user) }
        for key in UserDefaults.standard.dictionaryRepresentation().keys
        where key.hasPrefix("io.beebeeb.backupPaused.") { UserDefaults.standard.removeObject(forKey: key) }
        settings.paused = false
        pausing = false
    }

    func setPaused(_ on: Bool) async {
        guard let user = c.userID else { return }
        pausing = on
        setPausedStore(on, user: user)
        read()
        if on {
            await stopAfterCurrent()
        } else {
            network(expensive: expensive)
            do { try await runNow(force: false) } catch {
                // The page shows what is wrong; the backup stays on and resumes when it can.
                pausing = false
                _ = await startAll(runNow: true)
                await refresh()
                return
            }
            pausing = false
        }
        await refresh()
    }

    /// Finishes the item being sent, then stops the engine and the next ones; nothing starts in the background.
    private func stopAfterCurrent() async {
        await build()
        if built {
            // The engine goes straight on to the next item, so the end of ONE is waited for, not a moment without any.
            let ended = engine.itemsEnded
            // Resumed or signed out meanwhile (both clear `paused`): this pause is over. A lock of the app is not that.
            while settings.paused, !Task.isCancelled, engine.isRunning, engine.isSendingItem, engine.itemsEnded == ended {
                try? await Task.sleep(for: .milliseconds(250))
            }
            guard settings.paused else { return }
            let engine = engine
            await offMain { engine.pause() }.value
        }
        engine.photosOff = !settings.photos || settings.paused
        // Contacts and calendar: a run on its way ends, then none starts by itself.
        while settings.paused, !Task.isCancelled,
              ContactsBackupManager.shared.status()["running"] as? Bool == true
                || CalendarBackupManager.shared.status()["running"] as? Bool == true {
            try? await Task.sleep(for: .milliseconds(250))
        }
        guard settings.paused else { return }
        problems[.contacts] = nil
        problems[.calendar] = nil
        // Both at once: resuming meanwhile starts them after this.
        await offMain {
            ContactsBackupManager.shared.disable()
            CalendarBackupManager.shared.disable()
        }.value
        guard settings.paused else { return }
        pausing = false
    }

    /// Once per account: the albums and videos the engine kept from before they were an account's belong to the accounts
    /// that backed up here. Any other account starts with everything.
    private func adoptChoice(_ user: String) {
        guard LiveDefaults.shared[account: user].backupAlbums == nil else { return }
        let albums = engine.selectedPhotoAlbumIds, videos = engine.includeVideos
        // A folder in use is this account's: signing out clears it.
        let mine = engine.parentFolderId != nil
        LiveDefaults.shared.update {
            for (id, a) in $0.accounts where a.backupAlbums == nil && (a.backupPhotos != nil || (id == user && mine)) {
                $0.accounts[id]?.backupAlbums = albums
                $0.accounts[id]?.backupVideos = a.backupVideos ?? videos
            }
            var a = $0.accounts[user] ?? LiveDefaults.Account()
            if a.backupAlbums == nil {
                a.backupAlbums = mine ? albums : []
                if mine { a.backupVideos = a.backupVideos ?? videos }
            }
            $0.accounts[user] = a
        }
    }

    func update(_ new: BackupSettings) async throws {
        guard let user = c.userID else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        await build()
        // Before this choice is written: it would make an earlier account's albums look like this one's.
        adoptChoice(user)
        let old = settings
        if new.photos, !old.photos {
            let access = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
            guard access == .authorized || access == .limited else {
                throw DriveError(kind: .refused, text: "Beebeeb Drive needs access to your photos. Allow it in Settings.")
            }
        }
        LiveDefaults.shared.update {
            var a = $0.accounts[user] ?? LiveDefaults.Account()
            // Only what was chosen here: an unread choice stays unread.
            if new.photos != old.photos { a.backupPhotos = new.photos }
            if new.contacts != old.contacts { a.backupContacts = new.contacts }
            if new.calendar != old.calendar { a.backupCalendar = new.calendar }
            a.backupVideos = new.videos
            a.backupWifiOnly = new.wifiOnly
            // Empty is "none of the chosen albums is there", never a choice: written, it would mean the whole library.
            if new.albums != old.albums, new.albums?.isEmpty != true { a.backupAlbums = new.albums ?? [] }
            $0.accounts[user] = a
            $0.keepUnlocked = new.whileLocked
        }
        read()
        if new.videos != old.videos {
            let engine = engine
            await offMain { engine.includeVideos = new.videos }.value
        }
        network(expensive: expensive)
        if new.photos == old.photos, new.albums != old.albums || new.videos != old.videos { await rescan() }
        let paused = settings.paused
        var failure: Error?
        if new.photos {
            // Also when it was on and never started: asking again tries again. A paused backup starts nothing.
            if !paused, !old.photos || !started { failure = await begin(.photos) { try await self.startPhotos() } }
        } else if old.photos { await stopPhotos() }
        if new.contacts != old.contacts {
            if new.contacts {
                let failed = paused ? nil : await begin(.contacts) { try await self.startContacts(runNow: true) }
                failure = failure ?? failed
            } else { await stop(.contacts) }
        }
        if new.calendar != old.calendar {
            if new.calendar {
                let failed = paused ? nil : await begin(.calendar) { try await self.startCalendar(runNow: true) }
                failure = failure ?? failed
            } else { await stop(.calendar) }
        }
        // Starting one kind can release a pause that mobile data needs.
        network(expensive: expensive)
        await refresh()
        // The choice is saved and the page says what is wrong; told again only to who asked for a start.
        let asked = new == old || new.photos != old.photos || new.contacts != old.contacts || new.calendar != old.calendar
        guard asked else { return }
        if let failure { throw failure }
        if new.photos, !started, !paused { throw DriveError(kind: .other, text: status.blocked ?? Self.notStarted) }
    }

    private static let notStarted = "Backup could not start."
    private static let albumGone = "Beebeeb Drive can't find the album you chose. Choose again what to back up."

    /// Starts one kind and keeps why it could not. Returns that reason.
    private func begin(_ part: Part, _ start: @MainActor () async throws -> Void) async -> Error? {
        do {
            try await start()
            problems[part] = nil
            return nil
        } catch {
            let text = DriveError(error).text
            problems[part] = text.isEmpty ? Self.notStarted : text
            return error
        }
    }

    private func stop(_ part: Part) async {
        problems[part] = nil
        // After a start that is still on its way.
        await offMain {
            if part == .contacts { ContactsBackupManager.shared.disable() } else { CalendarBackupManager.shared.disable() }
        }.value
    }

    /// Everything that is on. Returns the first reason something did not start.
    private func startAll(runNow: Bool) async -> Error? {
        guard !settings.paused else { return nil }
        var failure: Error?
        if settings.photos { failure = await begin(.photos) { try await self.startPhotos() } }
        if settings.contacts {
            let failed = await begin(.contacts) { try await self.startContacts(runNow: runNow) }
            failure = failure ?? failed
        }
        if settings.calendar {
            let failed = await begin(.calendar) { try await self.startCalendar(runNow: runNow) }
            failure = failure ?? failed
        }
        return failure
    }

    // MARK: Engine

    /// At every open and every return to the app.
    private func opened() async {
        guard c.userID != nil, !opening, !signedOut else { return }
        opening = true
        defer { opening = false }
        var closes: Int
        // A lock and unlock during a slow opening stops what it had started, and the unlock's own call returns above:
        // this one runs once more.
        repeat {
            closes = c.closes
            await build()
            guard c.userID != nil, !signedOut else { return }
            read()
            network(expensive: expensive)
            startPoll()
            _ = await startAll(runNow: false)
            forgetRefusal()
            await refresh()
        } while closes != c.closes && c.userID != nil && !signedOut
        // Reads the whole account, which can take minutes: nothing waits for it.
        Task { await reconcile() }
    }

    private func startPoll() {
        poll?.cancel()
        poll = Task { [weak self] in
            while !Task.isCancelled {
                if UIApplication.shared.applicationState == .active { await self?.refresh() }
                let busy = self.map { $0.status.phase == .uploading || $0.status.contacts?.running == true
                    || $0.status.calendar?.running == true } ?? false
                try? await Task.sleep(for: .seconds(busy ? 2 : 5))
            }
        }
    }

    private func account() throws -> (user: String, token: String) {
        guard let user = c.userID, let token = c.token else { throw DriveError(kind: .signedOut, text: "Sign in again to back up.") }
        return (user, token)
    }

    private func startPhotos() async throws {
        guard !settings.paused else { return }
        let (user, token) = try account(), engine = engine
        engine.token = token
        await offMain { engine.bindAccount(userId: user) }.value
        guard c.userID == user, settings.photos, !signedOut else { return }
        engine.apiBaseUrl = c.apiBase.absoluteString.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let device = LiveDefaults.shared.syncDeviceID ?? LiveDefaults.oldBackupDeviceID ?? UUID().uuidString.lowercased()
        LiveDefaults.shared.syncDeviceID = device
        _ = engine.acceptBackupDeviceId(device, persisted: true)
        // Writing it drops the engine's list of the library, so only a change is written, and then scanned again.
        let videos = settings.videos, videosChanged = engine.includeVideos != videos
        if videosChanged { await offMain { engine.includeVideos = videos }.value }
        engine.backupClientSessionId = LiveDefaults.shared.backupClientSessionID ?? engine.backupClientSessionId
        engine.onBatchComplete = { [weak self] _, _, _ in Task { @MainActor in await self?.refresh() } }
        starting = true
        defer { starting = false }
        // The folder first: nothing is sent towards one that is gone.
        let folder = try await c.backupFolder("Camera Roll", current: engine.parentFolderId)
        // Turned off, locked or signed out while the server was asked.
        guard c.userID == user, settings.photos, !signedOut else { return }
        engine.parentFolderId = folder
        if !started {
            let asked = stops, hold = expensive && settings.wifiOnly && !mobileAllowed
            await offMain(if: { [weak self] in self?.stops == asked }) {
                engine.start()
                if hold { engine.pause() }
            }.value
            // Locked, signed out or turned off meanwhile: that stops the engine after this start.
            guard asked == stops, !signedOut else { return }
            // It refuses without a key or its list; the next open tries again.
            started = engine.isRunning
            // Paused with that start for mobile data: when Wi-Fi came meanwhile, `network` lets it go on.
            if hold, !settings.paused { heldForWifi = true }
            network(expensive: expensive)
        } else if videosChanged {
            await rescan()
        }
        await register(device)
    }

    private struct Row: Decodable {
        let id: String
        let deviceId, sessionType, name, status: String?
    }

    private struct Sessions: Decodable {
        let sessions: [Row]
    }

    /// Lets the web show this iPhone's backup. Missing is not a reason to stop.
    private func register(_ device: String) async {
        let name = UIDevice.current.name
        if LiveDefaults.shared.registeredDeviceID == nil {
            let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "1.0.0"
            let row: Row? = try? await c.json("POST", "/api/v1/clients/devices", ["hostname": name, "platform": "ios", "bb_version": version])
            LiveDefaults.shared.registeredDeviceID = row?.id
        }
        let title = "iPhone Camera Roll Backup", owner = LiveDefaults.shared.registeredDeviceID ?? device
        // Not listed = not made: a second session for this iPhone would show twice.
        if engine.backupClientSessionId == nil, let list: Sessions = try? await c.json("GET", "/api/v1/clients/sessions") {
            struct Session: Encodable {
                let device_id, name, session_type, local_path, remote_path: String
                let heartbeat_interval_secs = 30, alert_after_missed = 4
            }
            var id = list.sessions.first {
                $0.deviceId == owner && $0.sessionType == "backup" && $0.name == title && $0.status != "stopped"
            }?.id
            if id == nil {
                let made: Row? = try? await c.json("POST", "/api/v1/clients/sessions", Session(
                    device_id: owner, name: title, session_type: "backup", local_path: "Camera Roll",
                    remote_path: "/Backups/Camera Roll"))
                id = made?.id
            }
            LiveDefaults.shared.backupClientSessionID = id
            engine.backupClientSessionId = id
        }
    }

    private func stopPhotos() async {
        (problems[.photos], refusedAt) = (nil, nil)
        LiveDefaults.shared.backupClientSessionID = nil
        let engine = engine
        await halt {
            engine.clearBackupStatus()
            engine.backupClientSessionId = nil
            if !ContactsBackupManager.shared.isBound, !CalendarBackupManager.shared.isBound { engine.clearAccountAndPurgeStaged() }
        }
    }

    /// What changed while Beebeeb was closed is only seen by looking, so every open looks; not twice within five minutes.
    /// A run that finds nothing new sends nothing.
    private func due(_ status: [String: Any]) -> Bool {
        if status["running"] as? Bool == true { return false }
        guard status["lastRunStatus"] as? String == "ok",
              let last = (status["lastRunAt"] as? String).flatMap(Manifest.date) else { return true }
        return last < launched || Date.now.timeIntervalSince(last) > 300
    }

    private func startContacts(runNow: Bool) async throws {
        guard !settings.paused else { return }
        let (user, token) = try account()
        let last = ContactsBackupManager.shared.status(), current = last["parentFolderId"] as? String
        let folder = try await c.backupFolder("Contacts", current: current)
        guard c.userID == user, settings.contacts, !signedOut else { return }
        // What was sent went to another folder: send it again.
        if let current, current != folder { ContactsBackupManager.shared.reset() }
        ContactsBackupManager.shared.configure(parentFolderId: folder)
        let run = runNow || due(last)
        await offMain { ContactsBackupManager.shared.enable(authToken: token, userId: user, runNow: run) }.value
    }

    private func startCalendar(runNow: Bool) async throws {
        guard !settings.paused else { return }
        let (user, token) = try account()
        let last = CalendarBackupManager.shared.status(), current = last["parentFolderId"] as? String
        let folder = try await c.backupFolder("Calendar", current: current)
        guard c.userID == user, settings.calendar, !signedOut else { return }
        if let current, current != folder { CalendarBackupManager.shared.reset() }
        CalendarBackupManager.shared.configure(parentFolderId: folder)
        let run = runNow || due(last)
        await offMain { CalendarBackupManager.shared.enable(authToken: token, userId: user, runNow: run) }.value
    }

    private func network(expensive: Bool) {
        self.expensive = expensive
        if !expensive { mobileAllowed = false }
        // The first answer comes while the app starts; opening it asks again.
        guard built else { return }
        let engine = engine
        let wait = expensive && settings.wifiOnly && !mobileAllowed
        ContactsBackupManager.shared.waitsForWifi = wait
        CalendarBackupManager.shared.waitsForWifi = wait
        let hold = engine.isRunning && (wait || (settings.paused && !pausing))
        let held = heldForWifi
        heldForWifi = hold
        // For what the engine starts by itself: iOS's background task, and going on when the network is back.
        engine.wifiOnly = settings.wifiOnly && !mobileAllowed
        if hold {
            // Said every time, and once more: a start, and the engine's own path monitor, unpause it.
            offMain { engine.pause() }
            Task { [weak self] in
                try? await Task.sleep(for: .seconds(1))
                if self?.heldForWifi == true { self?.offMain { engine.pause() } }
            }
        } else if held, started {
            let asked = stops
            offMain(if: { [weak self] in self?.stops == asked }) { engine.resume() }
        }
    }

    /// A billing or trial refusal pauses the engine. The account may be fine again; if not, the next request pauses it anew.
    private func forgetRefusal() {
        guard let user = c.userID else { return }
        let engine = engine
        offMain { engine.clearAuxiliaryAccountRefusal(accountId: user) }
        network(expensive: expensive)
    }

    /// The engine does not scan on a change of what to back up.
    private func rescan() async {
        guard started, settings.photos else { return }
        _ = try? await engine.triggerManualBackup(limit: 50)
        network(expensive: expensive)
    }

    private static var canReadPhotos: Bool {
        let access = PHPhotoLibrary.authorizationStatus(for: .readWrite)
        return access == .authorized || access == .limited
    }

    /// The chosen albums this iPhone shows; nil = all photos. Empty = none of them is there: deleted, or out of sight under
    /// limited access. The engine keeps the choice and so finds nothing; the person is asked, and it is never "all photos".
    private func chosenAlbums() -> [String]? {
        let ids = engine.selectedPhotoAlbumIds
        guard !ids.isEmpty else { return nil }
        guard Self.canReadPhotos else { return ids }
        var shown: [String] = []
        PHAssetCollection.fetchAssetCollections(withLocalIdentifiers: ids, options: nil).enumerateObjects { album, _, _ in
            shown.append(album.localIdentifier)
        }
        return shown
    }

    // MARK: What the account still has

    /// What was trashed or deleted elsewhere is sent again. Only a whole list counts: core walks the account page by page,
    /// so one of any size answers.
    private func reconcile() async {
        guard let user = c.userID, Date.now.timeIntervalSince(compared) > 300 else { return }
        // A walk that fails is not tried again at every return either.
        compared = .now
        // Read before the server is asked: what is sent meanwhile is not in the answer.
        let sentRows = await Task.detached { Manifest.sent(by: user) }.value
        let camera = engine.parentFolderId
        let contacts = ContactsBackupManager.shared.status()["parentFolderId"] as? String
        let calendar = CalendarBackupManager.shared.status()["parentFolderId"] as? String
        let contactsFile = ContactsBackupManager.shared.newestFile, calendarFiles = CalendarBackupManager.shared.newestFiles
        let files = FileCore.of(c)
        guard let present = try? await files.liveIDs(), c.userID == user, !signedOut else { return }
        func gone(_ folder: String?) -> Bool { folder.map { !present.contains($0) } ?? false }
        if gone(camera) {
            engine.parentFolderId = settings.photos ? try? await c.backupFolder("Camera Roll", current: nil) : nil
        }
        // A run on its way ends first: what it records would say the new folder has it.
        func quiet(_ status: () -> [String: Any]) async {
            while status()["running"] as? Bool == true { try? await Task.sleep(for: .seconds(1)) }
        }
        // The walk may have passed before a file was sent, so the server has the last word on one.
        func lostFile(_ file: String?) async -> Bool { gone(file) ? await files.isGone(file ?? "") : false }
        let contactsLost = await lostFile(contactsFile)
        if gone(contacts) || contactsLost {
            await quiet(ContactsBackupManager.shared.status)
            // A newer file since is not the lost one.
            if gone(contacts) || ContactsBackupManager.shared.newestFile == contactsFile {
                ContactsBackupManager.shared.reset()
                if gone(contacts) { ContactsBackupManager.shared.configure(parentFolderId: nil) }
                if c.userID == user, !signedOut, settings.contacts { _ = await begin(.contacts) { try await self.startContacts(runNow: true) } }
            }
        }
        if !gone(calendar), settings.calendar {
            var again = false
            for (item, file) in calendarFiles {
                guard await lostFile(file) else { continue }
                await quiet(CalendarBackupManager.shared.status)
                guard c.userID == user, !signedOut, CalendarBackupManager.shared.newestFiles[item] == file else { continue }
                CalendarBackupManager.shared.forget(item)
                again = true
            }
            if again, c.userID == user, !signedOut, settings.calendar {
                _ = await begin(.calendar) { try await self.startCalendar(runNow: true) }
            }
        }
        if gone(calendar) {
            await quiet(CalendarBackupManager.shared.status)
            CalendarBackupManager.shared.reset()
            CalendarBackupManager.shared.configure(parentFolderId: nil)
            if c.userID == user, !signedOut, settings.calendar { _ = await begin(.calendar) { try await self.startCalendar(runNow: true) } }
        }
        let lost = sentRows.filter { !present.contains($0.file) }
        guard !lost.isEmpty, c.userID == user else { return }
        await Task.detached { Manifest.sendAgain(lost) }.value
        engine.wakeForManifestChange()
    }

    /// Nothing is sent while the person has paused the backup, and the page says so.
    private func going() async throws {
        guard settings.paused else { return }
        await refresh()
        throw DriveError(kind: .refused, text: "Backup is paused. Resume it first.")
    }

    func runNow(force: Bool) async throws {
        _ = try account()
        try await going()
        if settings.wifiOnly, expensive, !force { throw DriveError(kind: .refused, text: "Waiting for Wi-Fi.") }
        if expensive, settings.wifiOnly, force { mobileAllowed = true }
        forgetRefusal()
        let failure = await startAll(runNow: true)
        if settings.photos, problems[.photos] == nil { _ = try await engine.triggerManualBackup(limit: 50) }
        await refresh()
        if let failure { throw failure }
    }

    func replaceRefused(_ category: BackupStatus.Kind) async throws {
        let (user, token) = try account()
        try await going()
        if settings.wifiOnly, expensive, !mobileAllowed { throw DriveError(kind: .refused, text: "Waiting for Wi-Fi.") }
        switch category {
        case .contacts:
            await offMain {
                ContactsBackupManager.shared.prepare(authToken: token, userId: user)
                _ = ContactsBackupManager.shared.backupNow(force: true)
            }.value
        case .calendar:
            await offMain {
                CalendarBackupManager.shared.prepare(authToken: token, userId: user)
                _ = CalendarBackupManager.shared.backupNow(force: true)
            }.value
        }
        await refresh()
    }

    func retry(_ failureID: String) async throws {
        _ = try account()
        try await going()
        let engine = engine
        await offMain { engine.retryFailedUpload(assetId: failureID) }.value
        try await runNow(force: false)
    }

    // MARK: Devices and Mail Backup

    private struct Devices: Decodable {
        struct Device: Decodable { let name, kind: String? }
        let devices: [Device]
    }

    func devices() async throws -> [BackupDevice] {
        let own = engine.parentFolderId, name = UIDevice.current.name
        let folders = try await c.core { client in
            let files = client.files()
            guard let root = try files.backupsRoot() else { return [(folder: FileData, own: Bool, roll: [FileData]?, bytes: Int64, last: Int64?)]() }
            return try files.allChildren(of: root).filter(\.isFolder).compactMap { device in
                let inside = try files.allChildren(of: device.id)
                let camera = inside.first { $0.isFolder && $0.name == "Camera Roll" }
                // Mail Backup's folder is not a device.
                if device.managedBy == "mail_backup" { return nil }
                let all = try files.files(under: device.id)
                return (folder: device, own: camera.map { $0.id == own } ?? false, roll: try camera.map { try files.files(under: $0.id) },
                        bytes: all.reduce(0) { $0 + Int64(clamping: $1.sizeBytes) }, last: all.compactMap { $0.createdAtMs }.max())
            }
        }
        // Signed in or not is only known when the account's list of devices could be read.
        let known: Devices? = try? await c.json("GET", "/api/v1/account/devices")
        return folders.map { entry in
            let this = entry.own || entry.folder.name == name
            let match = known?.devices.first { $0.name == entry.folder.name }
            let kind = match?.kind?.lowercased() ?? ""
            let shown: BackupDevice.Kind = this ? .phone
                : kind.contains("ipad") || kind.contains("tablet") ? .tablet
                : kind.contains("phone") || kind.contains("ios") || kind.contains("android") || kind.contains("mobile") ? .phone
                : ["desktop", "mac", "windows", "linux", "computer", "cli"].contains { kind.contains($0) } ? .computer : .other
            return BackupDevice(id: entry.folder.id, name: entry.folder.name, kind: shown, thisDevice: this,
                                signedIn: this ? true : match != nil ? true : nil, photos: entry.roll?.count, bytes: entry.bytes,
                                lastBackup: entry.last.map { Date(timeIntervalSince1970: Double($0) / 1000) })
        }
    }

    func mailBackup() async throws -> MailBackup? {
        let found = try await c.core { client -> (folder: String, bytes: Int64, last: Int64?)? in
            let files = client.files()
            var level = try files.allChildren(of: nil).filter(\.isFolder)
            // It sits inside Backups; three levels is as deep as it is ever made.
            for _ in 0..<3 {
                if let mail = level.first(where: { $0.managedBy == "mail_backup" }) {
                    let all = try files.files(under: mail.id)
                    return (mail.id, all.reduce(0) { $0 + Int64(clamping: $1.sizeBytes) }, all.compactMap { $0.createdAtMs }.max())
                }
                let root = try files.backupsRoot()
                level = try level.filter { $0.id == root || $0.parentId != nil }
                    .flatMap { try files.allChildren(of: $0.id).filter(\.isFolder) }
            }
            return nil
        }
        guard let found else { return nil }
        let last = found.last.map { Date(timeIntervalSince1970: Double($0) / 1000) }
        // The server cannot be asked whether it is on: off is what was turned off here and has not backed up since.
        let off = LiveDefaults.shared.mailBackupOff
        return MailBackup(on: off.map { (last ?? .distantPast) > $0 } ?? true, folder: found.folder, bytes: found.bytes, lastBackup: last)
    }

    func turnOffMailBackup(moveToTrash: Bool) async throws {
        struct Answer: Decodable {}
        let _: Answer = try await c.json("POST", "/api/v1/services/mail_backup/disable", ["move_to_trash": moveToTrash])
        LiveDefaults.shared.mailBackupOff = .now
    }

    func retryFailed() async throws {
        try await going()
        let engine = engine
        await offMain { engine.resetRetryExhaustedUploadsForManualRun() }.value
        try await runNow(force: false)
    }

    private func signOut() async throws {
        signedOut = true
        await build()
        // What was already running ends first, so that nothing binds the account again after the reset.
        await atWork?.value
        compared = .distantPast
        poll?.cancel()
        ContactsBackupManager.shared.configure(parentFolderId: nil)
        ContactsBackupManager.shared.reset()
        ContactsBackupManager.shared.disable()
        CalendarBackupManager.shared.configure(parentFolderId: nil)
        CalendarBackupManager.shared.reset()
        CalendarBackupManager.shared.disable()
        _ = await engine.flushServerMarksForSignOut()
        let engine = engine
        let emptied = await Task.detached {
            !engine.prepareForStoragePurge().resetFailed || engine.finishStoragePurgeAfterFailedReset(allowUnlink: true).ok
        }.value
        stops += 1
        (started, heldForWifi, mobileAllowed, problems, refusedAt) = (false, false, false, [:], nil)
        (status, settings) = (BackupStatus(), BackupSettings(wifiOnly: true))
        clearPaused()
        engine.photosOff = true
        if !emptied { throw DriveError(kind: .other, text: "The backup list could not be emptied.") }
    }

    // MARK: Status

    private func refresh() async {
        guard let user = c.userID else { return }
        let engine = engine
        let p = await Task.detached { engine.currentProgress() }.value
        guard c.userID == user else { return }
        if p["accountMismatchReason"] is String { c.accountMismatch() }
        func number(_ key: String) -> Int { p[key] as? Int ?? 0 }
        var next = BackupStatus(done: number("completed"), total: number("total"), failed: number("failed"),
                                lastBackup: (p["lastBackupAt"] as? String).flatMap(Manifest.date), waiting: number("pending"))
        let refused = p["accountRefusalReason"] as? String
        retryRefused(refused != nil)
        let refusal = ["accountMismatchReason", "ownerUnconfirmedReason", "accountRefusalReason", "manifestUnavailableReason"]
            .lazy.compactMap { p[$0] as? String }.first
        if settings.photos {
            let looked = p["lastFullScanAt"] is String
            switch p["state"] as? String {
            case "uploading": next.phase = .uploading
            case "preparing": next.phase = .scanning
            case "waitingForWifi": next.phase = .waitingForWifi
            case "pausedByUser", "paused": next.phase = .paused; next.blocked = p["reason"] as? String
            case "needsAttention" where p["manifestUnavailableReason"] is String: next.phase = .blocked
            case "waitingForAppOpen": next.phase = .idle; next.waitingForApp = true
            // Nothing in the list says nothing until the library was looked through.
            default: next.phase = looked ? .idle : .scanning
            }
            if !Self.canReadPhotos {
                (next.phase, next.blocked, next.noAccess) = (.blocked, "Beebeeb Drive is not allowed to read your photos.", true)
            } else if let reason = refusal ?? problems[.photos] ?? (settings.albums?.isEmpty == true ? Self.albumGone : nil) {
                (next.phase, next.blocked) = (.blocked, reason)
            } else if p["isRunning"] as? Bool != true {
                (next.phase, next.blocked) = opening || starting ? (.scanning, nil) : (.blocked, Self.notStarted)
            } else if heldForWifi { (next.phase, next.blocked) = (.waitingForWifi, nil) }
        } else if let refused, settings.contacts || settings.calendar {
            (next.phase, next.blocked) = (.blocked, refused)
        } else if LiveDefaults.shared[account: user].backupPhotos == nil, engine.parentFolderId != nil {
            (next.phase, next.blocked) = (.paused, Self.unread)
        }
        let a = LiveDefaults.shared[account: user]
        next.contacts = category("contacts", ContactsBackupManager.shared.status(), chosen: a.backupContacts,
                                 notStarted: problems[.contacts], refused: refused != nil)
        next.calendar = category("calendar", CalendarBackupManager.shared.status(), chosen: a.backupCalendar,
                                 notStarted: problems[.calendar], refused: refused != nil)
        if settings.paused { (next.phase, next.blocked) = (.paused, nil) }
        status = next
    }

    /// A full account or a lapsed plan is asked again every minute while the app is open, so freed space is noticed.
    private func retryRefused(_ refused: Bool) {
        guard refused else { return refusedAt = nil }
        guard let since = refusedAt else { return refusedAt = .now }
        if Date.now.timeIntervalSince(since) > 60 {
            refusedAt = nil
            forgetRefusal()
        }
    }

    private func category(_ noun: String, _ s: [String: Any], chosen: Bool?, notStarted: String?, refused: Bool) -> BackupStatus.Category? {
        let count = s["verifiedCount"] as? Int ?? s["lastScanCount"] as? Int ?? 0
        let ok = s["lastRunStatus"] as? String == "ok"
        let last = (s[ok ? "lastRunAt" : "lastUploadAt"] as? String).flatMap(Manifest.date)
        if chosen == nil, s["hasParentFolder"] as? Bool == true {
            return .init(count: count, lastBackup: last, problem: "Paused: turn \(noun) backup on again.")
        }
        guard chosen == true else { return nil }
        var result = BackupStatus.Category(count: count, lastBackup: last, running: s["running"] as? Bool ?? false)
        let denied = noun == "contacts" ? CNContactStore.authorizationStatus(for: .contacts) == .denied
            : EKEventStore.authorizationStatus(for: .event) == .denied
        if result.running { return result }
        if denied || s["permissionDenied"] as? Bool == true {
            (result.problem, result.fix) = ("No access to \(noun)", .openSettings)
        } else if s["limitedAccess"] as? Bool == true {
            (result.problem, result.fix) = ("Beebeeb Drive can only see some \(noun). Allow full access to back up all of them", .openSettings)
        } else if let notStarted {
            (result.problem, result.fix) = (notStarted, .retry)
        } else if s["waitingForWifi"] as? Bool == true {
            result.waitingForWifi = true
        } else if !ok, let error = s["lastError"] as? String {
            switch error {
            case "incomplete_export":
                let looks = noun == "contacts" ? "Contacts look" : "Calendar looks"
                result.problem = "\(looks) incomplete on this iPhone; the last good backup was kept"
                if s["verifiedCount"] is Int, s["refusedCount"] is Int { result.fix = .anyway }
            case "nothing_to_back_up": (result.problem, result.nothing) = ("No \(noun) to back up yet", true)
            // The page's own line says why nothing is sent.
            case "upload_failed" where refused: break
            case "baseline_unavailable": (result.problem, result.fix) = ("Couldn't check your existing backup, nothing was uploaded", .retry)
            case "verify_failed": (result.problem, result.fix) = ("Backup didn't pass its check, previous backup kept", .retry)
            case "export_failed": (result.problem, result.fix) = ("Couldn't read \(noun)", .retry)
            // Access was given since; the next run clears it.
            case "permission_denied", "limited_access": result.fix = .retry
            default: (result.problem, result.fix) = ("Couldn't upload", .retry)
            }
        }
        return result
    }

    // MARK: Details

    func albums() async throws -> [BackupAlbum] {
        read()
        let videos = settings.videos
        return await Task.detached {
            let options = PHFetchOptions()
            options.predicate = videos
                ? NSPredicate(format: "mediaType == %d OR mediaType == %d", PHAssetMediaType.image.rawValue, PHAssetMediaType.video.rawValue)
                : NSPredicate(format: "mediaType == %d", PHAssetMediaType.image.rawValue)
            var albums: [BackupAlbum] = []
            PHAssetCollection.fetchAssetCollections(with: .album, subtype: .any, options: nil).enumerateObjects { album, _, _ in
                let count = PHAsset.fetchAssets(in: album, options: options).count
                if count > 0 {
                    albums.append(BackupAlbum(id: album.localIdentifier, name: album.localizedTitle ?? "Untitled album", count: count))
                }
            }
            return albums.sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
        }.value
    }

    func insights() async throws -> BackupInsights {
        let videos = settings.videos, some = settings.albums != nil, scan = engine.lastFullScanAt
        return await Task.detached {
            var files: [String: Int] = [:], bytes: Int64 = 0
            for row in Manifest.rows("""
                SELECT status, COUNT(*), SUM(file_size) FROM backup_assets
                WHERE COALESCE(selected_for_backup, 1) = 1 GROUP BY status
                """) {
                files[row[0]] = Int(row[1])
                if row[0] == "uploaded" { bytes = Int64(row[2]) ?? 0 }
            }
            // With albums chosen the rest of the library is not waiting for anything.
            let onDevice = some ? files.filter { $0.key != "local_missing" }.values.reduce(0, +)
                : PHAsset.fetchAssets(with: .image, options: nil).count
                + (videos ? PHAsset.fetchAssets(with: .video, options: nil).count : 0)
            let day = DateFormatter()
            day.locale = Locale(identifier: "en_US_POSIX")
            day.dateFormat = "yyyy-MM-dd"
            let recent = Manifest.rows("""
                SELECT substr(uploaded_at, 1, 10), COUNT(*), SUM(file_size) FROM backup_assets
                WHERE status = 'uploaded' AND substr(uploaded_at, 1, 10) >= date('now', '-7 days') GROUP BY 1 ORDER BY 1 DESC
                """).compactMap { row in
                    day.date(from: row[0]).map { BackupInsights.Day(day: $0, count: Int(row[1]) ?? 0, bytes: Int64(row[2]) ?? 0) }
                }
            let verified = Manifest.rows("SELECT MAX(verified_at) FROM backup_verification WHERE success = 1").first?[0]
            let waiting = ["pending_upload", "pending_reupload", "staging", "staged_upload", "uploading"]
            return BackupInsights(
                onDevice: onDevice, backedUp: files["uploaded"] ?? 0, waiting: waiting.reduce(0) { $0 + (files[$1] ?? 0) },
                localMissing: files["local_missing"] ?? 0, bytes: bytes, lastScan: scan, lastVerified: verified.flatMap(Manifest.date),
                recent: recent, failures: Self.failures())
        }.value
    }

    private nonisolated static func failures() -> [BackupInsights.Failure] {
        Manifest.rows("""
            SELECT local_asset_id, error_message FROM backup_assets
            WHERE COALESCE(selected_for_backup, 1) = 1
                AND (status = 'failed' OR (status NOT IN ('local_missing', 'uploaded') AND COALESCE(retry_count, 0) >= 10))
            ORDER BY last_attempt_at DESC LIMIT 100
            """).map { row in
                let asset = PHAsset.fetchAssets(withLocalIdentifiers: [row[0]], options: nil).firstObject
                let name = asset.flatMap { PHAssetResource.assetResources(for: $0).first?.originalFilename }
                return .init(id: row[0], name: name ?? "Photo", reason: row[1].isEmpty ? "Upload failed" : row[1])
            }
    }

    func exportLog() async throws -> URL {
        let engine = engine
        return try await Task.detached {
            let failures = Self.failures().map { "\($0.name): \($0.reason)" }.joined(separator: "\n")
            let url = URL.temporaryDirectory.appending(path: "beebeeb-backup-log.txt")
            try "\(engine.diagnosticSnapshot())\n\n\(failures)\n".write(to: url, atomically: true, encoding: .utf8)
            return url
        }.value
    }

    func requestGuide(_ app: String) async throws {
        struct Answer: Decodable {}
        let _: Answer = try await c.json("POST", "/api/v1/feedback/app-requests", ["app_name": String(app.prefix(100))])
    }
}
