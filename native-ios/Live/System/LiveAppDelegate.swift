import DriveCore
import UIKit
import UserNotifications

/// What iOS tells the app. The app adapts it (`@UIApplicationDelegateAdaptor`); it also does the launch work today's
/// backup engine needs, which `BeebeebAppDelegate.swift` did.
public final class LiveAppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    public func application(_ application: UIApplication,
                            didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        URLCache.shared = LegacyURLCacheCleanup.zeroCapacityURLCache(directoryName: "bb-no-http-cache")
        LegacyURLCacheCleanup.clearLegacyDefaultStoreOffMainThread()
        PlaintextStorageProtection.hardenAll()
        BackupGateLifecycle.shared.start(isBackground: application.applicationState == .background)
        // Never `NativeBackupEngine.shared` here: building it on the launch path trips the watchdog.
        NativeBackupEngine.registerBackgroundTaskEarly()
        UNUserNotificationCenter.current().delegate = self
        // Here and not with the first window: iOS also starts the app without one, to hand over finished uploads.
        _ = DriveLive.services
        return true
    }

    /// iOS's handler for the upload session, until that session has delivered its events.
    private static var uploadsHandled: (() -> Void)?

    nonisolated static func uploadEventsFinished() {
        DispatchQueue.main.async {
            MainActor.assumeIsolated {
                uploadsHandled?()
                uploadsHandled = nil
            }
        }
    }

    public func application(_ application: UIApplication, handleEventsForBackgroundURLSession identifier: String,
                            completionHandler: @escaping () -> Void) {
        if identifier == UploadTransport.sessionID {
            Self.uploadsHandled = completionHandler
            // Off the main thread: making a background session can stall a launch.
            DispatchQueue.global(qos: .userInitiated).async { UploadTransport.reattach() }
            return
        }
        guard identifier == NativeBackupEngine.bgSessionIdentifier else { return }
        NativeBackupEngine.stashBackgroundSessionCompletionHandler(completionHandler)
        DispatchQueue.global(qos: .userInitiated).async { NativeBackupEngine.reattachBackgroundSessionForPendingEvents() }
    }

    public func application(_ application: UIApplication, configurationForConnecting session: UISceneSession,
                            options: UIScene.ConnectionOptions) -> UISceneConfiguration {
        let configuration = UISceneConfiguration(name: nil, sessionRole: session.role)
        configuration.delegateClass = LiveSceneDelegate.self
        return configuration
    }

    public func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken token: Data) {
        SystemInbox.shared.pushToken = token.map { String(format: "%02x", $0) }.joined()
    }

    public func userNotificationCenter(_ center: UNUserNotificationCenter,
                                       willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        [.banner, .list, .sound, .badge]
    }

    public func userNotificationCenter(_ center: UNUserNotificationCenter,
                                       didReceive response: UNNotificationResponse) async {
        let info = response.notification.request.content.userInfo
        // A server push nests its category under `body`; the backup engine's own reminder has it at the top.
        let category = (info["body"] as? [String: Any])?["category"] ?? info["category"]
        guard let route = Links.route(category: category as? String) else { return }
        SystemInbox.shared.open(route)
    }
}

final class LiveSceneDelegate: NSObject, UIWindowSceneDelegate {
    func scene(_ scene: UIScene, willConnectTo session: UISceneSession, options: UIScene.ConnectionOptions) {
        options.urlContexts.forEach { open($0.url) }
        options.userActivities.forEach { open($0) }
        if let shortcut = options.shortcutItem { _ = open(shortcut) }
    }

    func scene(_ scene: UIScene, openURLContexts contexts: Set<UIOpenURLContext>) { contexts.forEach { open($0.url) } }
    func scene(_ scene: UIScene, continue activity: NSUserActivity) { open(activity) }
    func windowScene(_ windowScene: UIWindowScene, performActionFor item: UIApplicationShortcutItem,
                     completionHandler: @escaping (Bool) -> Void) { completionHandler(open(item)) }

    private func open(_ url: URL) {
        if let route = Links.route(url) { SystemInbox.shared.open(route) }
    }

    private func open(_ item: UIApplicationShortcutItem) -> Bool {
        guard let text = item.userInfo?["url"] as? String, let url = URL(string: text) else { return false }
        open(url)
        return true
    }

    /// An https link (needs the web server file and Apple's right) or a Siri shortcut.
    private func open(_ activity: NSUserActivity) {
        if let url = activity.webpageURL { return open(url) }
        if activity.activityType.hasPrefix("io.beebeeb.app."),
           let url = URL(string: "beebeeb://" + activity.activityType.dropFirst("io.beebeeb.app.".count)) {
            open(url)
        }
    }
}

/// Holds what arrives before anyone listens: a cold start from a link, a tap or a quick action.
@MainActor final class SystemInbox {
    static let shared = SystemInbox()
    private var waiting: [Route] = []
    private var listener: AsyncStream<Route>.Continuation?
    nonisolated init() {}

    var pushToken: String? { didSet { onPushToken?() } }
    var onPushToken: (() -> Void)?

    var routes: AsyncStream<Route> {
        AsyncStream { continuation in
            waiting.forEach { continuation.yield($0) }
            waiting = []
            listener = continuation
        }
    }

    func open(_ route: Route) {
        if let listener, case .enqueued = listener.yield(route) { return }
        waiting.append(route)
    }
}

enum Links {
    static func route(_ url: URL) -> Route? {
        var parts = url.pathComponents.filter { $0 != "/" }
        switch url.scheme {
        case "beebeeb", "io.beebeeb.app": if let host = url.host() { parts.insert(host, at: 0) }
        case "https": guard ["app.beebeeb.io", "beebeeb.io"].contains(url.host()) else { return nil }
        default: return nil
        }
        switch parts.first {
        case "s" where parts.count == 2:
            // The key is in the fragment, which no server ever sees.
            var fragment = URLComponents()
            fragment.percentEncodedQuery = url.fragment(percentEncoded: true)
            return .receivedLink(token: parts[1], secret: fragment.queryItems?.first { $0.name == "key" }?.value)
        case "upload": return .addMenu(nil)
        case "scan": return .scan(nil)
        case "recent", "files", nil: return .folder(nil)
        case "search": return .search
        case "photos": return .photosTab
        case "shared": return .sharedTab
        case "settings":
            // The widgets' and the Lock Screen activity's own targets.
            switch parts.dropFirst().joined(separator: "/") {
            case "storage": return .storage
            case "backups": return .settingsPage(.backups)
            case "backups/failed": return .backupFailures
            case "backup-insights": return .backupInsights
            default: return .settingsTab
            }
        default: return nil
        }
    }

    static func route(category: String?) -> Route? {
        switch category {
        case "file_updated": .folder(nil)
        case "shared_folder_files_added", "shared_folder_items_deleted": .folderActivity(nil)
        case "share_received": .sharedTab
        case "file_request_received": .requests
        case "client.session.stale": .devices
        case "storage_warning", "new_device_login", "backup_action_needed", "backup_complete": .settingsTab
        default: nil
        }
    }
}
