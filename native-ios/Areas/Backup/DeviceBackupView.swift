import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// One device's backup, from Settings (0739, 0742).
struct DeviceBackupView: View {
    let id: FileID
    @Environment(\.services) private var services

    var body: some View {
        LoadView({
            guard let device = try await services.backup.devices().first(where: { $0.id == id }) else {
                throw DriveError(kind: .other, text: "This backup is no longer there.")
            }
            return device
        }) { DevicePage(device: $0) }
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
    }
}

private struct DevicePage: View {
    let device: BackupDevice
    @Environment(\.theme) private var t
    @Environment(\.dismiss) private var dismiss
    @Environment(Router.self) private var router
    @State private var ask: Doomed?

    var body: some View {
        let holds = [device.photos.map { counted($0, "photo") }, device.bytes.map { bytes($0) }].compactMap { $0 }.joined(separator: " · ")
        List {
            Section {
                if !holds.isEmpty { LabeledContent("Backed up", value: holds) }
                if let last = device.lastBackup { LabeledContent("Last backup", value: backupDay(last)) }
                if let signedIn = device.signedIn { LabeledContent("Status", value: signedIn ? "Signed in" : "Not signed in") }
            }
            Section {
                if device.kind == .phone || device.kind == .tablet || (device.photos ?? 0) > 0 {
                    SettingsRow("Open in Photos") { router.openPhotos(.folder(device.id)) }
                }
                NavigationLink("Open in Files") {
                    BackupFolderView(folder: device.id, title: device.name, readOnly: !device.thisDevice)
                }
            } header: { SectionHead("See it") }
            Section {
                Button("Delete this backup", role: .destructive) { ask = device.doomed }.foregroundStyle(t.redText)
            } header: {
                SectionHead("Remove")
            } footer: {
                Text("Moves these copies to Trash for all your devices.\(device.doomed.again)").sectionText()
            }
        }
        .bbList(t)
        .navigationTitle(device.name)
        // This page only: by the time it is deleted something else may be on top.
        .asksToDelete($ask) { dismiss() }
    }
}
