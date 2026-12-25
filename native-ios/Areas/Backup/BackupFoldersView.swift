import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Inside Backups (0422): a folder per device and per Beebeeb service. No plus: only backups add things here.
struct InsideBackupsView: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @State private var devices: [BackupDevice]?
    @State private var folders: [FileID: String] = [:]
    @State private var mail: MailBackup?
    @State private var failed: String?
    @State private var opened: Place?
    @State private var ask: Doomed?
    @State private var protected = false
    /// Reads started: an older answer never replaces a newer one, so a deleted backup does not come back.
    @State private var reads = 0
    /// A change is about to be read.
    @State private var stale = false

    private enum Place: Hashable { case device(FileID, String, readOnly: Bool), mail(FileID) }

    var body: some View {
        Group {
            if let devices {
                List {
                    ForEach(devices) { device in
                        BackupRow(title: device.name, symbol: device.symbol, subtitle: line(device)) {
                            opened = .device(device.id, device.name, readOnly: !device.thisDevice)
                        } trash: {
                            ask = device.doomed
                        }
                    }
                    if let mail, let folder = mail.folder {
                        BackupRow(title: "beebeeb Mail Backup", symbol: "envelope", subtitle: "Managed by Beebeeb · \(bytes(mail.bytes))") {
                            opened = .mail(folder)
                        } settings: {
                            router.openMailBackup()
                        } trash: {
                            protected = true
                        }
                    }
                }
                .fileList(t)
                .overlay {
                    if devices.isEmpty, mail?.folder == nil {
                        StatePage(symbol: "externaldrive", title: "No backups yet", text: "Turn on backup in Settings, then Backups.")
                    }
                }
                .refreshable { await read() }
            } else if let failed {
                StatePage(symbol: "exclamationmark.triangle", title: "Could not load", text: failed,
                          action: ("Try again", { self.failed = nil; Task { await read() } }))
            } else {
                SkeletonList()
            }
        }
        .navigationTitle("Backups")
        .navigationBarTitleDisplayMode(.large)
        .navigationDestination(item: $opened) { place in
            switch place {
            case .device(let id, let name, let readOnly): BackupFolderView(folder: id, title: name, readOnly: readOnly)
            case .mail(let id): BackupFolderView(folder: id, title: "beebeeb Mail Backup", mail: true)
            }
        }
        .asksToDelete($ask) { Task { await read() } }
        .protectedFolderMessage(isPresented: $protected, service: "Mail Backup")
        .task { await read() }
        .task {
            // Each change names every folder listed so far, and a read walks whole devices: at most one a second.
            for await _ in services.files.changes where !stale {
                stale = true
                Task {
                    try? await Task.sleep(for: .seconds(1))
                    stale = false
                    await read()
                }
            }
        }
    }

    private func read() async {
        reads += 1
        let mine = reads
        do {
            let found = try await services.backup.devices()
            // Mail Backup that cannot be read now keeps what was known; the devices still show.
            var service = mail
            do { service = try await services.backup.mailBackup() } catch {}
            guard mine == reads else { return }
            (devices, mail, failed) = (found, service, nil)
            for device in found where device.kind == .computer {
                folders[device.id] = await backedUpFolders(device.id, services: services)
            }
        } catch {
            if mine == reads, devices == nil, !Task.isCancelled { failed = error.words ?? "" }
        }
    }

    private func line(_ device: BackupDevice) -> String {
        let photos = device.photos.map { counted($0, "photo") }
        let size = device.bytes.map { bytes($0) }
        let parts: [String?]
        if device.thisDevice {
            parts = ["This iPhone", photos ?? size]
        } else if device.kind == .computer {
            parts = [folders[device.id], size]
        } else {
            parts = [photos ?? size, device.signedIn == false ? "Not signed in" : device.lastBackup.map(backupDay)]
        }
        return parts.compactMap { $0 }.joined(separator: " · ")
    }
}

/// A backup's folder: its tile, name and line, and the menu behind the three dots.
private struct BackupRow: View {
    @Environment(\.theme) private var t
    @ScaledMetric(relativeTo: .body) private var side: CGFloat = 38
    let title: String
    let symbol: String
    let subtitle: String
    let open: @MainActor () -> Void
    var settings: (@MainActor () -> Void)?
    let trash: @MainActor () -> Void

    init(title: String, symbol: String, subtitle: String, open: @escaping @MainActor () -> Void,
         settings: (@MainActor () -> Void)? = nil, trash: @escaping @MainActor () -> Void) {
        self.title = title; self.symbol = symbol; self.subtitle = subtitle
        self.open = open; self.settings = settings; self.trash = trash
    }

    var body: some View {
        HStack(spacing: Space.sm) {
            Button(action: open) { PlaceRow(title, symbol: symbol, subtitle: subtitle.isEmpty ? nil : subtitle) }
                .buttonStyle(.plain)
            Menu { menu } label: {
                Image(systemName: "ellipsis").foregroundStyle(t.textTertiary)
                    .frame(minWidth: 32, minHeight: 44).contentShape(Rectangle())
            }
            .buttonStyle(.borderless)
            .accessibilityLabel("More, \(title)")
        }
        .contextMenu { menu }
        // As a `FileRow`: PlaceRow cannot set these for the row from inside the stack.
        .listRowInsets(EdgeInsets(top: 10, leading: 16, bottom: 10, trailing: 16))
        .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] + side + Space.md }
        .alignmentGuide(.listRowSeparatorTrailing) { $0[.trailing] }
    }

    @ViewBuilder private var menu: some View {
        Button("Open", systemImage: "folder", action: open)
        if let settings { Button("Mail Backup settings", systemImage: "gearshape", action: settings) }
        Button("Move to Trash", systemImage: "trash", role: .destructive, action: trash)
    }
}

/// A folder inside Backups, read only (0423, 0423b) or a service's (0424). Its subfolders open here too.
struct BackupFolderView: View {
    let folder: FileID
    let title: String
    var mail = false
    /// Another device's backup: only that device changes it (0423, 0423b).
    var readOnly = false
    var deeper = false
    /// Back to the Mail Backup page this folder was opened from; nil opens that page in Settings.
    var toSettings: (@MainActor () -> Void)?
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @State private var items: [FileItem]?
    @State private var next: String?
    @State private var failed: String?
    @State private var moreFailed: String?
    @State private var opened: FileItem?
    /// The folder is locked and was not unlocked.
    @State private var shut = false
    /// One Face ID question at a time, also after two quick taps.
    @State private var unlocking = false
    @State private var ask: Doomed?
    /// Reads started: an older answer never replaces a newer one.
    @State private var reads = 0

    var body: some View {
        Group {
            if let items {
                List {
                    if mail { ServiceFolderNotice("mail_backup", settings: toSettings) }
                    ForEach(items) { row($0) }
                    if let next { MoreRow(cursor: next, failed: moreFailed) { await readMore() } }
                }
                .fileList(t)
                .overlay {
                    if items.isEmpty, next == nil { StatePage(symbol: "folder", title: "No files yet", text: "This folder is empty.") }
                }
                .refreshable { await read() }
            } else if let failed {
                StatePage(symbol: shut ? "lock" : "exclamationmark.triangle", title: shut ? "Locked" : "Could not load", text: failed,
                          action: ("Try again", { self.failed = nil; Task { await read() } }))
            } else {
                SkeletonList()
            }
        }
        .navigationTitle(title)
        .navigationBarTitleDisplayMode(.large)
        .navigationDestination(item: $opened) { item in
            BackupFolderView(folder: item.id, title: item.name, mail: mail, readOnly: readOnly, deeper: true, toSettings: toSettings)
        }
        .asksToDelete($ask) { Task { await read() } }
        .task { await read() }
        .task { for await changed in services.files.changes where changed == folder { await read() } }
    }

    @ViewBuilder private func row(_ item: FileItem) -> some View {
        if mail {
            // Read only in the menu: rename, move and delete say why not (0425).
            FileRow(shown(item), in: .drive, subtitle: line(item)) { open(item) }
        } else if item.isFolder, !deeper {
            BackupRow(title: item.name, symbol: symbol(item.name), subtitle: line(item) ?? "") {
                open(item)
            } trash: {
                ask = Doomed(id: item.id, what: item.itemCount.map { counted($0, "item") } ?? "Everything in \(item.name)",
                             one: item.itemCount == nil || item.itemCount == 1)
            }
        } else {
            // Only that device changes these: the menu of something shared has no rename, move or delete.
            FileRow(shown(item), in: .shared, subtitle: line(item)) { open(item) }
        }
    }

    /// What only a device or a service changes is handed on as read-only, so a preview or an editor changes nothing.
    private func shown(_ item: FileItem) -> FileItem {
        guard mail || readOnly else { return item }
        var item = item
        item.readOnly = true
        if mail { item.managedBy = "mail_backup" }
        return item
    }

    private func symbol(_ name: String) -> String {
        switch name {
        // The iPhone's photo folder is "Camera Roll".
        case "Photos", "Camera Roll": "photo.fill"
        case "Contacts": "person.2.fill"
        case "Calendar": "calendar"
        default: "folder.fill"
        }
    }

    /// "214 items · Today" for a folder; a file keeps the row's own line.
    private func line(_ item: FileItem) -> String? {
        guard item.isFolder else { return nil }
        return [item.itemCount.map { counted($0, "item") }, item.modified.map(backupDay)].compactMap { $0 }.joined(separator: " · ")
    }

    private func open(_ item: FileItem) {
        if item.isFolder {
            guard item.locked else { opened = item; return }
            guard !unlocking else { return }
            unlocking = true
            Task {
                do { if try await services.files.unlock(item.id) { opened = item } } catch { router.fail(error) }
                unlocking = false
            }
        } else {
            // A locked file is asked for by the screen that shows it.
            router.cover(.opening(shown(item), among: (items ?? []).map { shown($0) }))
        }
    }

    /// Years newest first; a device's folders by name, Contacts and Calendar last.
    private func page(after cursor: String?) async throws -> Page<FileItem> {
        try await services.files.children(of: folder, sort: .name, reversed: mail, after: cursor)
    }

    private func ordered(_ items: [FileItem]) -> [FileItem] {
        guard !mail, !deeper else { return items }
        let rank = ["Contacts": 1, "Calendar": 2]
        return items.enumerated().sorted {
            (rank[$0.element.name] ?? 0, $0.offset) < (rank[$1.element.name] ?? 0, $1.offset)
        }.map(\.element)
    }

    /// Reads as far as the list had come, so a change keeps the place.
    private func read() async {
        reads += 1
        let mine = reads
        do {
            var found = try await services.files.unlocking(folder) { try await page(after: nil) }
            var all = found.items
            while all.count < (items?.count ?? 0), let cursor = found.next {
                found = try await page(after: cursor)
                all += found.items
            }
            guard mine == reads else { return }
            (items, next, failed, moreFailed, shut) = (ordered(all), found.next, nil, nil, false)
        } catch {
            guard mine == reads, !Task.isCancelled else { return }
            // Nothing of a locked folder stays on screen.
            shut = (error as? DriveError)?.kind == .locked
            if shut { items = nil }
            if items == nil { failed = error.words ?? "Locked" }
        }
    }

    private func readMore() async {
        guard let cursor = next else { return }
        moreFailed = nil
        do {
            let found = try await page(after: cursor)
            guard cursor == next, let items else { return }
            let known = Set(items.map(\.id))
            self.items = ordered(items + found.items.filter { !known.contains($0.id) })
            next = found.next
        } catch {
            if !Task.isCancelled { moreFailed = error.words }
        }
    }
}
