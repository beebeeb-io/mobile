import AVFoundation
import Contacts
import DriveCore
import EventKit
import Network
import Observation
import Photos
import PhotosUI
import UIKit
import UniformTypeIdentifiers
import UserNotifications
import WidgetKit

@Observable @MainActor final class LiveSystem: SystemService {
    private(set) var filesLocation = FilesLocation.isOn
    private(set) var filesLocationOff = false
    private(set) var announcement: Announcement?
    private(set) var online = true
    private(set) var onMobileData = false

    @ObservationIgnored private let c: LiveContext
    @ObservationIgnored private let path = NWPathMonitor()
    private(set) var filesAsked = false

    init(_ c: LiveContext) {
        self.c = c
        path.pathUpdateHandler = { [weak self] update in
            Task { @MainActor in
                self?.online = update.status == .satisfied
                self?.onMobileData = update.usesInterfaceType(.cellular)
            }
        }
        path.start(queue: .global(qos: .utility))
        // Also when the session takes the location away.
        FilesLocation.changed = { [weak self] in
            self?.filesLocation = FilesLocation.isOn
            Task { await self?.readSwitch() }
        }
        NotificationCenter.default.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in
                // The switch is in Files, so it can have moved whenever the app was away.
                await self?.readSwitch()
                await self?.readAnnouncement()
                await self?.writeWidgetData()
            }
        }
        // The share sheet runs without the app: it reads from the app group whether the app lock is off.
        NotificationCenter.default.addObserver(forName: UIApplication.willResignActiveNotification, object: nil, queue: .main) { _ in
            UserDefaults(suiteName: "group.io.beebeeb.shared")?.set(!(LiveDefaults.shared.lockOn ?? true), forKey: "beebeeb_app_lock_off")
            MainActor.assumeIsolated { FilesLocation.leaving() }
        }
        SystemInbox.shared.onPushToken = { [weak self] in Task { @MainActor in await self?.registerPush() } }
        // Not awaited: the app opens while iOS is still busy with Files.
        c.onOpen { [weak self] in Task { @MainActor in await self?.opened() } }
        c.onSignOut("Files location") { [weak self] in
            self?.filesAsked = false
            try await FilesLocation.unmount()
        }
        c.onSignOut("widgets") { try Self.clearWidgets() }
        c.onSignOut("push notifications", needsServer: true) { [weak self] in try await self?.unregisterPush() }
        watchSignedOut()
        Task { await readAnnouncement() }
    }

    private func readSwitch() async {
        let off = await FilesLocation.switchedOff()
        if off != filesLocationOff { filesLocationOff = off }
    }

    /// The app also ends up signed out without the button: the server's answer closed it, or a start found neither a
    /// session nor a kept account. What shows outside the app goes then too.
    private func watchSignedOut() {
        let signedOut = withObservationTracking { c.session?.state == .signedOut } onChange: { [weak self] in
            Task { @MainActor in self?.watchSignedOut() }
        }
        guard signedOut else { return }
        filesAsked = false
        Task {
            try? Self.clearWidgets()
            // As when the session ends: a change iOS has not uploaded is not dropped.
            if let waiting = try? await FilesLocation.pending(), waiting.count == 0 { try? await FilesLocation.unmount() }
        }
    }

    private func opened() async {
        guard let user = c.userID else { return }
        // Read first: a mount may empty the cache it is in.
        let asked = FilesLocation.takeAuthRequired()
        // On by default: only this account's own "off" keeps it off.
        if FilesLocation.isOn || LiveDefaults.shared[account: user].filesOff != true {
            // Told once Files has the key.
            if (try? await mount(user, reset: !FilesLocation.isOn)) != nil {
                if asked, c.userID == user { filesAsked = true }
                // After it: this asks the server, and the message does not wait for that.
                await FilesLocation.publishBackupsRoot(c)
            }
        }
        if await permissionState(.notifications).allows, !LiveDefaults.shared.notificationsOff {
            UIApplication.shared.registerForRemoteNotifications()
            await registerPush()
        }
        await writeWidgetData()
    }

    // MARK: Files

    private func mount(_ user: String, reset: Bool) async throws {
        try await FilesLocation.mount(reset: reset) { [c] in c.userID == user }
        await readSwitch()
        if c.userID == user, let key = c.vaultKey { await FilesLocation.unlocked(key, user: user) }
    }

    func setFilesLocation(_ on: Bool) async throws {
        guard let user = c.userID else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        do {
            if on {
                try await mount(user, reset: true)
                await FilesLocation.publishBackupsRoot(c)
                LiveDefaults.shared[account: user].filesOff = false
            } else {
                // Stored first, so the next unlock cannot undo a half-made off.
                LiveDefaults.shared[account: user].filesOff = true
                try await FilesLocation.unmount()
            }
        } catch { throw DriveError(error) }
    }

    func takeFilesUnlockRequest() -> Bool {
        defer { filesAsked = false }
        return filesAsked && filesLocation
    }

    /// What iOS still holds for Files: made or changed there and not uploaded. The extension keeps no record of
    /// failures, so there are no problems to list.
    func filesStatus() async throws -> FilesAppStatus {
        guard filesLocation else { return FilesAppStatus() }
        let pending = try await FilesLocation.pending()
        return FilesAppStatus(syncing: pending.count > 0, waitingCount: pending.bytes == nil ? nil : pending.count,
                              waitingBytes: pending.bytes ?? 0)
    }

    // MARK: This iPhone

    var freeSpace: Int64? {
        (try? URL.homeDirectory.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]))?
            .volumeAvailableCapacityForImportantUsage
    }

    var coreVersion: String? {
        (Bundle.main.object(forInfoDictionaryKey: "BBCoreVersion") as? String).flatMap { $0.isEmpty ? nil : $0 }
    }

    // MARK: Permissions

    func permission(_ permission: Permission) async throws -> PermissionState { await permissionState(permission) }

    private func permissionState(_ permission: Permission) async -> PermissionState {
        switch permission {
        case .photos:
            switch PHPhotoLibrary.authorizationStatus(for: .readWrite) {
            case .authorized: .granted
            case .limited: .limited
            case .notDetermined: .notAsked
            default: .denied
            }
        case .contacts:
            switch CNContactStore.authorizationStatus(for: .contacts) {
            case .authorized: .granted
            case .limited: .limited
            case .notDetermined: .notAsked
            default: .denied
            }
        case .calendar:
            switch EKEventStore.authorizationStatus(for: .event) {
            case .fullAccess: .granted
            case .notDetermined: .notAsked
            default: .denied
            }
        case .camera:
            switch AVCaptureDevice.authorizationStatus(for: .video) {
            case .authorized: .granted
            case .notDetermined: .notAsked
            default: .denied
            }
        case .notifications:
            switch await UNUserNotificationCenter.current().notificationSettings().authorizationStatus {
            case .authorized, .provisional, .ephemeral: .granted
            case .notDetermined: .notAsked
            default: .denied
            }
        }
    }

    func ask(_ permission: Permission) async throws -> PermissionState {
        // A refusal throws for some of these; the state read afterwards says it.
        switch permission {
        case .photos: _ = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
        case .contacts: _ = try? await CNContactStore().requestAccess(for: .contacts)
        case .calendar: _ = try? await EKEventStore().requestFullAccessToEvents()
        case .camera: _ = await AVCaptureDevice.requestAccess(for: .video)
        case .notifications:
            if (try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge])) == true {
                LiveDefaults.shared.notificationsOff = false
                UIApplication.shared.registerForRemoteNotifications()
                await registerPush()
            }
        }
        return await permissionState(permission)
    }

    func openSettings() {
        guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
        UIApplication.shared.open(url)
    }

    func pickMorePhotos() async throws {
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        guard var top = scene?.keyWindow?.rootViewController else { return }
        while let next = top.presentedViewController { top = next }
        _ = await PHPhotoLibrary.shared().presentLimitedLibraryPicker(from: top)
    }

    // MARK: Links, clipboard, announcement

    var routes: AsyncStream<Route> { SystemInbox.shared.routes }

    func copySecret(_ text: String) {
        UIPasteboard.general.setItems([[UTType.utf8PlainText.identifier: text]],
                                      options: [.localOnly: true, .expirationDate: Date(timeIntervalSinceNow: 60)])
    }

    /// Core's door drops headers, so the announcement is read from the open health check.
    private func readAnnouncement() async {
        var request = URLRequest(url: c.apiBase.appending(path: "health"))
        request.cachePolicy = .reloadIgnoringLocalCacheData
        guard let (_, response) = try? await URLSession.shared.data(for: request), let http = response as? HTTPURLResponse else { return }
        let header = http.value(forHTTPHeaderField: "X-Beebeeb-Announcement")
        announcement = header.map { let text = $0.removingPercentEncoding ?? $0; return Announcement(id: text, text: text) }
    }

    // MARK: Push

    private struct Answer: Decodable {}

    /// The one id of this iPhone; one that is here is never replaced.
    private var deviceID: String {
        var id = ""
        LiveDefaults.shared.update {
            id = $0.syncDeviceID ?? LiveDefaults.oldBackupDeviceID ?? $0.pushDeviceID ?? UUID().uuidString.lowercased()
            if $0.syncDeviceID == nil { $0.syncDeviceID = id }
        }
        return id
    }

    private func registerPush() async {
        guard c.userID != nil, !LiveDefaults.shared.notificationsOff, let token = SystemInbox.shared.pushToken else { return }
        #if DEBUG
        let environment = "sandbox"
        #else
        let environment = "production"
        #endif
        var body = ["token": token, "platform": "ios", "device_id": deviceID, "token_kind": "apns", "apns_env": environment]
        body["client_device_id"] = LiveDefaults.shared.registeredDeviceID
        _ = try? await c.json("POST", "/api/v1/notifications/register-device", body) as Answer
    }

    private func unregisterPush() async throws {
        // Asked also with notifications off: an earlier launch may have registered this iPhone.
        do { _ = try await c.json("DELETE", "/api/v1/notifications/unregister-device", ["device_id": deviceID]) as Answer }
        catch {
            // A failure is worth a word only where an alert could show.
            let allowed = await permissionState(.notifications).allows
            if SystemInbox.shared.pushToken != nil || allowed { throw error }
        }
    }

    // MARK: Widgets

    private static func widgetFile(_ name: String) -> URL? {
        FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: "group.io.beebeeb.shared")?.appendingPathComponent(name)
    }

    private struct Usage: Decodable { let usedBytes: Int64; let planLimitBytes: Int64 }

    /// Storage for the widget. Backup progress and the Lock Screen activity are the backup engine's own.
    private func writeWidgetData() async {
        guard let user = c.userID, let usage: Usage = try? await c.json("GET", "/api/v1/files/usage"), c.userID == user,
              let url = Self.widgetFile("widget-data.json"),
              let out = try? JSONSerialization.data(withJSONObject: [
                  "storageUsed": usage.usedBytes, "storageTotal": usage.planLimitBytes, "recentFiles": [String]()]),
              (try? out.write(to: url, options: .atomic)) != nil else { return }
        PlaintextStorageProtection.protect(url)
        WidgetCenter.shared.reloadTimelines(ofKind: "io.beebeeb.widget.storage")
    }

    private static func clearWidgets() throws {
        for name in ["widget-data.json", "backup-status.json"] {
            if let url = widgetFile(name), FileManager.default.fileExists(atPath: url.path) { try FileManager.default.removeItem(at: url) }
        }
        WidgetCenter.shared.reloadAllTimelines()
    }
}
