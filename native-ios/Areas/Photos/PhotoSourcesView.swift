import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Which devices and folders feed the timeline (0604). Nothing is saved before Done.
struct PhotoSourcesView: View {
    private struct Folder: Identifiable {
        let id: FileID
        /// nil: the folder is gone.
        var name: String?
        var count: Int?
        var on = true
    }

    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    /// nil until both lists are read.
    @State private var roll: CameraRoll?
    @State private var folders: [Folder] = []
    /// What is stored, to write only what changed.
    @State private var storedRoll: CameraRoll?
    @State private var storedFolders: [FileID] = []
    @State private var failed: String?
    @State private var saving = false

    var body: some View {
        List {
            if let roll {
                devices(roll)
                driveFolders
            }
        }
        .disabled(saving)
        .overlay {
            if roll == nil {
                if let failed {
                    StatePage(symbol: "exclamationmark.triangle", title: "Could not load", text: failed,
                              action: ("Try again", { Task { await load() } }))
                } else {
                    ProgressView()
                }
            }
        }
        .navigationTitle("Photo sources")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("Cancel") { router.dismiss() }.disabled(saving) }
            ToolbarItem(placement: .confirmationAction) {
                if saving { ProgressView() } else { Button("Done", action: save).disabled(roll == nil) }
            }
        }
        .presentationDragIndicator(.visible)
        .interactiveDismissDisabled(saving)
        .task { await load() }
    }

    private func devices(_ roll: CameraRoll) -> some View {
        Section {
            ForEach(roll.devices) { device in
                let detail = [device.count.map { "\($0.formatted()) \($0 == 1 ? "photo" : "photos")" },
                              device.thisDevice ? "This iPhone" : nil].compactMap(\.self).joined(separator: " · ")
                row(device.name, detail, on: Binding(get: { shows(device.id, in: roll) }, set: { show(device.id, $0) }))
            }
            if roll.devices.isEmpty {
                Text("No device has backed up its camera roll yet.").foregroundStyle(t.textSecondary)
            }
        } header: {
            SectionHead("Backups from your devices")
        }
    }

    private var driveFolders: some View {
        Section {
            ForEach($folders) { $folder in
                let inside = folder.count.map { "\($0.formatted()) \($0 == 1 ? "item" : "items"), with its subfolders" }
                row(folder.name ?? "Folder not found",
                    folder.name == nil ? "It was deleted or moved to the trash." : inside ?? "With its subfolders",
                    on: $folder.on)
            }
            Button { Task { await add() } } label: {
                HStack {
                    Text("Add a folder").foregroundStyle(t.text)
                    Spacer()
                    Image(systemName: "chevron.forward").font(.footnote.weight(.semibold)).foregroundStyle(t.textTertiary)
                        .accessibilityHidden(true)
                }
            }
        } header: {
            SectionHead("Folders from Files")
        } footer: {
            Text("This only changes what Photos shows. Nothing is moved or deleted, and backups keep running.")
        }
    }

    private func row(_ title: String, _ detail: String, on: Binding<Bool>) -> some View {
        Toggle(isOn: on) {
            Text(title).fontWeight(.semibold)
            if !detail.isEmpty { Text(detail) }
        }
        .inkSwitch()
    }

    private func shows(_ id: FileID, in roll: CameraRoll) -> Bool {
        roll.enabled && roll.selected?.contains(id) != false
    }

    /// Every device on is "all devices" again, so a new one joins by itself.
    private func show(_ id: FileID, _ on: Bool) {
        guard var next = roll else { return }
        let all = next.devices.map(\.id)
        var picked = next.enabled ? next.selected ?? all : []
        picked.removeAll { $0 == id }
        if on { picked.append(id) }
        next.enabled = !picked.isEmpty
        next.selected = all.allSatisfy(picked.contains) ? nil : picked
        roll = next
    }

    private func load() async {
        failed = nil
        do {
            let readRoll = try await services.photos.cameraRoll()
            let ids = try await services.photos.sources()
            var found: [Folder] = []
            for id in ids { found.append(try await folder(id)) }
            (folders, storedFolders, storedRoll, roll) = (found, ids, readRoll, readRoll)
        } catch {
            if !Task.isCancelled { failed = error.words ?? "" }
            return
        }
        await count()
    }

    /// The item counts come after the rows, so neither the sheet nor a folder just added waits for them.
    private func count() async {
        for id in folders.filter({ $0.name != nil && $0.count == nil }).map(\.id) {
            guard let totals = try? await services.photos.totals(.folder(id)),
                  let at = folders.firstIndex(where: { $0.id == id }) else { continue }
            folders[at].count = totals.photos + totals.videos
        }
    }

    /// A folder that cannot be shown still gets a row, so it can be turned off.
    private func folder(_ id: FileID) async throws -> Folder {
        do {
            return Folder(id: id, name: try await services.files.item(id).name)
        } catch let error as DriveError where error.kind == .notFound {
            return Folder(id: id)
        } catch let error as DriveError where error.kind == .locked {
            return Folder(id: id, name: "Locked folder")
        } catch let error as DriveError where error.kind == .unreadable {
            return Folder(id: id, name: "Folder")
        }
    }

    private func add() async {
        guard let pick = await router.pickFolder("Add a folder") else { return }
        guard let id = pick.id else { return router.toast("Open a folder to add it.") }
        if let at = folders.firstIndex(where: { $0.id == id }) { return folders[at].on = true }
        do {
            let added = try await folder(id)
            if !folders.contains(where: { $0.id == id }) { folders.append(added) }
        } catch {
            return router.fail(error)
        }
        await count()
    }

    private func save() {
        guard let roll, !saving else { return }
        let ids = folders.filter(\.on).map(\.id)
        saving = true
        Task {
            defer { saving = false }
            do {
                if roll != storedRoll {
                    try await services.photos.setCameraRoll(roll)
                    storedRoll = roll
                }
                if ids != storedFolders {
                    try await services.photos.setSources(ids)
                    storedFolders = ids
                }
                router.dismiss()
            } catch {
                router.fail(error, "Couldn't save.")
            }
        }
    }
}
