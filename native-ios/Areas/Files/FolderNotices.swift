import DriveCore
import SwiftUI

/// What the old app told above the files and no banner of the Shell does. A view of its own: backup and sync state
/// change often and must not redraw the whole list.
struct FolderNotices: View {
    /// Files itself, not a folder in it.
    let root: Bool
    /// The empty page says by itself that the files are being read.
    let empty: Bool
    @Environment(\.services) private var services
    @Environment(Router.self) private var router

    var body: some View {
        // Being offline is told by the Shell's banner; a first sign-in by its own strip.
        if services.system.online, services.files.firstLoad == nil {
            switch services.files.syncState {
            case .reading: if !empty { state("Reading your files…") }
            case .reconnecting: state("Reconnecting…")
            case .idle: EmptyView()
            }
        }
        if root { backupWaiting }
        if !services.transfers.conflicts.isEmpty {
            Button("Choose what to do with files that already exist", systemImage: "doc.on.doc") { router.present(.conflicts) }
                .buttonStyle(.borderless)
        }
    }

    private func state(_ text: String) -> some View {
        Text(text).font(.footnote).foregroundStyle(.secondary)
    }

    @ViewBuilder private var backupWaiting: some View {
        let status = services.backup.status
        let count = status.total - status.done
        if status.waitingForApp, count > 0 {
            let what = services.backup.settings.videos ? (count == 1 ? "item is" : "items are")
                : (count == 1 ? "photo is" : "photos are")
            LabeledContent {
                Button("Review") {
                    router.paths[.settings] = [.settingsPage(.backups)]
                    router.tab = .settings
                }
                .buttonStyle(.bordered)
                .accessibilityLabel("Review backup settings")
            } label: {
                Text("Backup waiting")
                Text("\(count.formatted()) \(what) waiting")
            }
        }
    }
}
