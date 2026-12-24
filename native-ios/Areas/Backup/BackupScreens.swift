import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

public enum BackupScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        switch route {
        // Settings > Backups (0737). This area answers before Settings in the route table.
        case .settingsPage(.backups): AnyView(BackupsPage())
        case .backups: AnyView(InsideBackupsView())
        case .backupDevice(let id): AnyView(DeviceBackupView(id: id).id(id))
        case .mailBackup: AnyView(MailBackupView())
        case .backupFailures: AnyView(BackupFailuresView())
        case .backupInsights: AnyView(BackupInsightsView())
        case .backupGuides: AnyView(BackupGuidesView())
        default: nil
        }
    }
}

func bytes(_ count: Int64) -> String { count.formatted(.byteCount(style: .file)) }

func counted(_ count: Int, _ noun: String) -> String { "\(count.formatted()) \(noun)\(count == 1 ? "" : "s")" }

/// "Today", else "19 Oct".
func backupDay(_ date: Date) -> String { Calendar.current.isDateInToday(date) ? "Today" : date.dayText }

extension BackupDevice {
    var symbol: String {
        switch kind {
        case .phone: "iphone"
        case .tablet: "ipad"
        case .computer: "laptopcomputer"
        case .other: "externaldrive"
        }
    }

    /// The word for it in a sentence: "Photos still on the iPad".
    var noun: String {
        switch kind {
        case .phone: "iPhone"
        case .tablet: "iPad"
        case .computer: "Mac"
        case .other: "device"
        }
    }

    /// What goes and what may come back (0742).
    var doomed: Doomed {
        let what = [photos.map { counted($0, "photo") }, bytes.map { Backup.bytes($0) }].compactMap { $0 }.joined(separator: " and ")
        let items = kind == .computer ? "Files" : "Photos"
        return Doomed(id: id, what: what.isEmpty ? "Everything in this backup" : what, one: what.isEmpty || (self.bytes == nil && photos == 1),
                      again: " \(items) still on \(thisDevice ? "this" : "the") \(noun) may back up again unless backup is off \(thisDevice ? "here" : "there").")
    }
}

/// A backup, or a folder of one, about to move to Trash.
struct Doomed: Identifiable {
    let id: FileID
    let what: String
    /// `what` is one thing, so the sentence after it says "it".
    var one = false
    var again = ""
}

extension View {
    /// Delete this backup (0742): says what goes, asks who is there, moves it to Trash and offers Undo.
    func asksToDelete(_ ask: Binding<Doomed?>, done: @escaping @MainActor () -> Void) -> some View {
        modifier(DeleteBackup(ask: ask, done: done))
    }
}

private struct DeleteBackup: ViewModifier {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Binding var ask: Doomed?
    let done: @MainActor () -> Void
    @State private var busy = false

    func body(content: Content) -> some View {
        content.alert("Delete this backup?", isPresented: Binding(get: { ask != nil }, set: { if !$0 { ask = nil } }), presenting: ask) { ask in
            Button("Delete backup", role: .destructive) { delete(ask) }
            Button("Cancel", role: .cancel) {}
        } message: { ask in
            Text("\(ask.what) will be moved to Trash. \(ask.one ? "It leaves" : "They leave") every device and \(ask.one ? "is" : "are") deleted for good when Trash empties.\(ask.again)")
        }
    }

    private func delete(_ ask: Doomed) {
        guard !busy else { return }
        busy = true
        Task {
            do {
                if try await services.session.stepUp("Confirm it's you to delete this backup") {
                    try await services.files.trash([ask.id])
                    trashed(ask.id, services: services, router: router)
                    done()
                }
            } catch { router.fail(error, "Couldn't delete the backup.") }
            busy = false
        }
    }
}

extension Router {
    /// Mail Backup where it lives, in Settings (0424 "Settings"), from whichever tab.
    func openMailBackup() {
        presented = []
        tab = .settings
        paths[.settings] = [.settingsPage(.backups), .mailBackup]
    }
}

/// Says that something went to Trash, with the way back.
@MainActor func trashed(_ id: FileID, services: Services, router: Router) {
    router.toast("Moved to Trash", undo: {
        Task {
            do { try await services.files.restore([id]) } catch { router.fail(error, "Couldn't restore.") }
        }
    })
}
