import BeebeebUIKit
import DriveCore
import SwiftUI
import UIKit

public extension View {
    /// The menu and swipes of a file (0402) on a tile or any view; in `.preview` a menu in the navigation bar.
    /// A row of a list is `FileRow(item, in:open:)`, which has this and the more button.
    /// `edit` adds Edit to the preview's menu; `gone` runs when the file left from there (Trash, deleted).
    func fileActions(_ item: FileItem, in context: FileContext, leave: (@MainActor () -> Void)? = nil,
                     open: (@MainActor () -> Void)? = nil, edit: (@MainActor () -> Void)? = nil,
                     gone: (@MainActor () -> Void)? = nil) -> some View {
        modifier(FileActions(item: item, context: context, open: open, leave: leave, more: false, editor: edit, gone: gone))
    }

    /// "Beebeeb manages this folder" (0425), for a rename, move or delete inside a service's folder.
    func protectedFolderMessage(isPresented: Binding<Bool>, service: String? = nil) -> some View {
        modifier(ProtectedFolderMessage(shown: isPresented, service: service))
    }
}

struct FileActions: ViewModifier {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    let item: FileItem
    let context: FileContext
    let open: (@MainActor () -> Void)?
    let leave: (@MainActor () -> Void)?
    let more: Bool
    var editor: (@MainActor () -> Void)? = nil
    var gone: (@MainActor () -> Void)? = nil
    @State private var ask: FileAsk?
    @State private var sheet: FileSheet?
    @State private var protected = false

    private var browsing: Bool { context == .drive || context == .search }
    /// In Shared only what was shared with Can edit is changed, and then only renamed.
    private var mayEdit: Bool { context != .shared || (item.shared && !item.readOnly) }
    /// Stays where it is: the Backups root, another device's backup, what someone else shares. A service's
    /// folder keeps the actions and says why not (0425).
    private var fixed: Bool { item.isBackupsRoot || item.sharedWithMe || (item.readOnly && item.managedBy == nil) }
    private var waiting: Bool { item.waitingUpload && !item.isFolder }

    func body(content: Content) -> some View {
        Group {
            if context == .preview {
                content.toolbar {
                    ToolbarItem(placement: .topBarTrailing) { Menu("File actions", systemImage: "ellipsis") { menu } }
                }
            } else {
                HStack(spacing: Space.sm) {
                    content
                    if more {
                        Menu { menu } label: {
                            Image(systemName: "ellipsis").foregroundStyle(t.textTertiary)
                                .frame(minWidth: 32, minHeight: 44).contentShape(Rectangle())
                        }
                        .buttonStyle(.borderless)
                        .accessibilityLabel("More, \(item.name)")
                        // The tip is about sharing and moving: not on a row that offers neither.
                        .guideAnchor(.fileMenu, on: context == .drive && !fixed && !item.readOnly)
                    }
                }
                .contextMenu { menu }
                .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                    if context == .trash {
                        Button("Delete", systemImage: "trash") { ask = FileAsk(ids: [item.id], name: item.name) }.tint(t.red)
                        Button("Restore", systemImage: "arrow.uturn.backward") { restore() }.tint(t.green)
                    } else if browsing && waiting {
                        if !fixed { Button("Discard", systemImage: "trash") { edit { discard() } }.tint(t.red) }
                    } else if browsing {
                        if !fixed { Button("Trash", systemImage: "trash") { edit { trash() } }.tint(t.red) }
                        if !waiting && !item.sharedWithMe { Button("Share", systemImage: "square.and.arrow.up") { share() }.tint(t.accentDeep) }
                    }
                }
            }
        }
        .protectedFolderMessage(isPresented: $protected, service: item.managedBy == "mail_backup" ? "Mail Backup" : nil)
        .modifier(FilePrompts(ask: $ask, sheet: $sheet) { moved in if !moved { left() } })
    }

    /// The full name heads the menu (0420b).
    @ViewBuilder private var menu: some View {
        if context == .trash {
            Section(item.name) {
                Button("Restore", systemImage: "arrow.uturn.backward") { restore() }
                Button("Details", systemImage: "info.circle") { details() }
                Button("Delete permanently", systemImage: "trash", role: .destructive) { ask = FileAsk(ids: [item.id], name: item.name) }
            }
        } else if waiting {
            Section(item.name) {
                if let id = item.uploadID, services.transfers.items.contains(where: { $0.id == id && $0.state == .paused }) {
                    Button("Resume upload", systemImage: "play.circle") {
                        Task { do { try await services.transfers.resume(id) } catch { router.fail(error, "Couldn't resume the upload.") } }
                    }
                }
                Button("Show uploads", systemImage: "arrow.up.circle") { router.present(.uploads) }
                if mayEdit && !fixed { Button("Discard upload", systemImage: "trash", role: .destructive) { edit { discard() } } }
            }
        } else {
            let renames = context != .photos
            Section(item.name) {
                if let open { Button("Open", systemImage: item.isFolder ? "folder" : "doc.text.fill") { open() } }
                if context != .shared && !item.sharedWithMe { Button("Share", systemImage: "square.and.arrow.up") { share() } }
                if context != .photos {
                    let offline = item.offline != .no
                    if item.offline == .failed { Button("Try again", systemImage: "arrow.clockwise") { keep(true) } }
                    Button(offline ? "Remove from this iPhone" : "Make available offline",
                           systemImage: offline ? "xmark.circle" : "arrow.down.circle") { keep(!offline) }
                }
                Button("Details", systemImage: "info.circle") { details() }
                if context == .preview {
                    if let editor, !item.sharedWithMe { Button("Edit", systemImage: "pencil", action: editor) }
                    if !item.isFolder && !item.sharedWithMe {
                        Button("Version history", systemImage: "clock.arrow.circlepath") { sheet = .history(item) }
                    }
                }
            }
            if mayEdit && !fixed {
                Section {
                    if renames { Button("Rename", systemImage: "pencil") { edit { sheet = .rename(item) } } }
                    if context != .shared {
                        Button("Move", systemImage: "folder") { edit { sheet = .move([item.id], from: item) } }
                    }
                    if renames && context != .shared && !item.isFolder {
                        Button("Duplicate", systemImage: "square.on.square") { edit { opened { duplicate() } } }
                    }
                }
            }
            // What the old app did and no frame draws.
            Section {
                if !item.isFolder {
                    Button(item.isPicture ? "Save to Files or Photos" : "Save to Files", systemImage: "square.and.arrow.down") {
                        opened { sheet = .export([item.id], zip: false, name: item.name) }
                    }
                }
                if context == .preview {
                    Button("Copy file name", systemImage: "doc.on.doc") {
                        UIPasteboard.general.string = item.name
                        router.toast("File name copied")
                    }
                }
                if browsing && item.isFolder && !item.sharedWithMe {
                    Button(item.pinned ? "Unpin" : "Pin to top", systemImage: item.pinned ? "pin.slash" : "pin") {
                        run("Couldn't pin.") { try await $0.setPinned(item.id, !item.pinned) }
                    }
                }
                if context != .shared && context != .photos && !item.sharedWithMe {
                    Button(item.locked ? "Unlock file" : "Lock file", systemImage: item.locked ? "lock.open" : "lock") {
                        // Taking a lock away asks first: `opened` asks for every locked item.
                        opened {
                            run("Couldn't change the lock.", done: item.locked ? "Unlocked" : "Locked in Beebeeb Drive") {
                                try await $0.setLocked(item.id, !item.locked)
                            }
                        }
                    }
                }
            }
            if context == .shared {
                if let leave { Button("Leave", systemImage: "trash", role: .destructive, action: leave) }
            } else if !fixed {
                Button("Move to Trash", systemImage: "trash", role: .destructive) { edit { trash() } }
            }
        }
    }

    private func details() { opened { router.present(.details(item)) } }

    private func share() { opened { router.present(.share(item)) } }

    /// Rename, move and delete in a service's folder only say why not.
    private func edit(_ change: () -> Void) {
        if item.readOnly { protected = true } else { change() }
    }

    /// A locked item asks Face ID or the password before it is handed out, copied or unlocked.
    private func opened(_ then: @escaping @MainActor () -> Void) {
        guard item.locked else { return then() }
        Task {
            do { if try await services.files.unlock(item.id) { then() } } catch { router.fail(error) }
        }
    }

    private func trash() {
        // A photo is asked about: people fear for the pictures on the iPhone.
        if context == .photos { ask = FileAsk(ids: [item.id], name: item.name, photos: true); return }
        FileMoves(services: services, router: router).trash([item.id]) { left() }
    }

    /// A file that is still uploading has no copy to get back, so it asks first and stops the upload itself.
    private func discard() {
        // Never to Trash from here: an upload that is not found by its own id is looked at in the list.
        if let upload = item.uploadID { ask = FileAsk(ids: [item.id], name: item.name, upload: upload) } else { router.present(.uploads) }
    }
    private func restore() { FileMoves(services: services, router: router).restore([item.id]) { left() } }
    private func keep(_ on: Bool) { FileMoves(services: services, router: router).keep([item.id], on) }
    private func duplicate() {
        let trail = router.trail
        run("Couldn't duplicate.", done: "Making a copy") { try await $0.duplicate(item.id, trail: trail) }
    }

    private func run(_ failed: String, done: String? = nil, _ work: @escaping @MainActor (any FilesService) async throws -> Void) {
        FileMoves(services: services, router: router).run(failed, done: done, work)
    }

    /// The file in the preview is gone from here: close that preview, if it is still on top.
    private func left() {
        guard context == .preview else { return }
        gone?()
        let top = router.presented.last.map { $0.path.last ?? $0.route } ?? router.paths[router.tab]?.last
        switch top {
        case .preview, .document: router.dismiss()
        default: break
        }
    }
}

/// The changes that need no question: they say what happened, and a failure offers to try again.
@MainActor private struct FileMoves {
    let services: Services
    let router: Router

    /// `ended` runs when the work is over, done or not.
    func run(_ failed: String, done: String? = nil, undo: (@MainActor () -> Void)? = nil,
             _ work: @escaping @MainActor (any FilesService) async throws -> Void, after: (@MainActor () -> Void)? = nil,
             ended: (@MainActor () -> Void)? = nil) {
        Task {
            do {
                try await work(services.files)
                if let done { router.toast(done, undo: undo) }
                after?()
            } catch { router.fail(error, failed) { run(failed, done: done, undo: undo, work, after: after) } }
            ended?()
        }
    }

    /// No question in front of it (0405): Undo and the Trash both bring it back.
    func trash(_ ids: [FileID], after: (@MainActor () -> Void)? = nil, ended: (@MainActor () -> Void)? = nil) {
        run("Couldn't move to Trash.", done: "Moved to Trash", undo: { restore(ids) }, { try await $0.trash(ids) }, after: after, ended: ended)
    }

    func restore(_ ids: [FileID], after: (@MainActor () -> Void)? = nil, ended: (@MainActor () -> Void)? = nil) {
        run("Couldn't restore.", done: "Restored", { try await $0.restore(ids) }, after: after, ended: ended)
    }

    func keep(_ ids: [FileID], _ on: Bool, after: (@MainActor () -> Void)? = nil, ended: (@MainActor () -> Void)? = nil) {
        run(on ? "Couldn't keep it on this iPhone." : "Couldn't remove it from this iPhone.",
            done: on ? "Keeping on this iPhone" : "Removed from this iPhone",
            { files in for id in ids { try await files.setOffline(id, on) } }, after: after, ended: ended)
    }
}

/// The bar under a selection (0403), in place of the tabs: hide the tab bar while it shows.
/// In `.drive` and `.search` the selection stays: the list drops what has left it.
public struct BatchBar: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    @Binding var selection: Set<FileID>
    let context: FileContext
    @State private var ask: FileAsk?
    @State private var sheet: FileSheet?
    @State private var busy = false
    let readOnly: Bool
    /// `readOnly`: something selected is managed or read-only, so there is no Move and no Trash.
    public init(_ selection: Binding<Set<FileID>>, context: FileContext, readOnly: Bool = false) {
        _selection = selection; self.context = context; self.readOnly = readOnly
    }

    private var ids: [FileID] { Array(selection) }
    private var moves: FileMoves { FileMoves(services: services, router: router) }

    public var body: some View {
        HStack(spacing: 0) {
            switch context {
            case .trash:
                button("Restore", "arrow.uturn.backward") { whileBusy { moves.restore(ids, after: { left() }, ended: $0) } }
                button("Delete", "trash", red: true) { ask = FileAsk(ids: ids) }
            case .shared:
                button("Save", "square.and.arrow.down") { once { if try await unlocked(ids) { sheet = .export(ids, zip: false, name: nil) } } }
            case .drive, .search, .preview, .photos:
                button("Share", "square.and.arrow.up") { share() }
                button("Offline", "arrow.down.circle") { whileBusy { moves.keep(ids, true, after: { left() }, ended: $0) } }
                if !readOnly {
                    button("Move", "folder") { move() }
                    button("Trash", "trash", red: true) { trash() }
                }
            }
        }
        .padding(.horizontal, Space.sm).padding(.vertical, Space.sm)
        .glassEffect(.regular.interactive(), in: Capsule())
        // The tab bar's own inset, and low enough that a message stays clear of it.
        .padding(.horizontal, 21).padding(.bottom, Space.xs)
        .disabled(selection.isEmpty || busy)
        .modifier(FilePrompts(ask: $ask, sheet: $sheet, busy: $busy) { _ in left() })
    }

    private func button(_ title: String, _ symbol: String, red: Bool = false, action: @escaping @MainActor () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 2) {
                Image(systemName: symbol).font(.title3).frame(height: 26)
                Text(title).font(.caption2.weight(.medium)).lineLimit(1)
            }
            .frame(maxWidth: .infinity, minHeight: 44)
            .contentShape(Rectangle())
            .foregroundStyle(red ? t.redText : t.text)
        }
        .buttonStyle(.plain)
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .accessibilityShowsLargeContentViewer { Label(title, systemImage: symbol) }
    }

    private func left() {
        if context != .drive && context != .search { selection = [] }
    }

    private func trash() {
        if context == .photos { ask = FileAsk(ids: ids, photos: true); return }
        whileBusy { moves.trash(ids, after: { left() }, ended: $0) }
    }

    /// The bar is off until `work` says it is done.
    private func whileBusy(_ work: (@escaping @MainActor () -> Void) -> Void) {
        guard !busy else { return }
        busy = true
        work { busy = false }
    }

    /// Asks for each locked item before a readable copy or a link is made; false = cancelled.
    private func unlocked(_ ids: [FileID]) async throws -> Bool {
        for id in ids where try await services.files.item(id).locked {
            guard try await services.files.unlock(id) else { return false }
        }
        return true
    }

    /// One item gets the Share card; several go out as one ZIP.
    // TODO(missing): no link for several items at once.
    private func share() {
        let ids = ids
        once {
            guard try await unlocked(ids) else { return }
            guard ids.count == 1 else { sheet = .export(ids, zip: true, name: nil); return }
            router.present(.share(try await services.files.item(ids[0])))
        }
    }

    private func move() {
        let ids = ids
        once {
            // In a folder all of them have one parent: where they are now cannot be chosen.
            let from = context == .drive && !ids.isEmpty ? try? await services.files.item(ids[0]) : nil
            sheet = .move(ids, from: from)
        }
    }

    /// A second tap while the first is still reading does nothing.
    private func once(_ work: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        Task {
            do { try await work() } catch { router.fail(error) }
            busy = false
        }
    }
}

/// The questions left: deleting for good, and discarding what has not uploaded yet.
private struct FileAsk {
    let ids: [FileID]
    var name: String?
    /// The upload to drop; nil deletes `ids` for good.
    var upload: String?
    /// Asked from Photos: these go to Trash, not for good.
    var photos = false
    private var what: String { name.map { "\"\($0)\"" } ?? (ids.count == 1 ? "1 item" : "\(ids.count) items") }
    var title: String { photos ? "Delete from Beebeeb Drive?" : upload == nil ? "Delete permanently" : "Discard upload" }
    var button: String { photos ? "Delete" : title }
    var message: String {
        if photos { return "\(what) will be moved to Trash in Beebeeb Drive. This will not delete anything from Photos." }
        return upload == nil ? "\(what) will be deleted forever. This cannot be undone.\(ids.count > TrashProgress.part ? " \(TrashProgress.partsNote)" : "")" : "\(what) will not be uploaded."
    }
}

private enum FileSheet: Identifiable {
    case rename(FileItem), history(FileItem), move([FileID], from: FileItem?), export([FileID], zip: Bool, name: String?)
    var id: String {
        switch self {
        case .rename: "rename"
        case .history: "history"
        case .move: "move"
        case .export: "export"
        }
    }
}

/// The question and the sheets behind the menu, the swipes and the batch bar. `done` runs after files have left the
/// place they were in; `moved` says they only went to another folder.
private struct FilePrompts: ViewModifier {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Binding var ask: FileAsk?
    @Binding var sheet: FileSheet?
    /// Set while a delete runs, so the batch bar is off.
    var busy: Binding<Bool> = .constant(false)
    let done: @MainActor (_ moved: Bool) -> Void

    func body(content: Content) -> some View {
        content
            .alert(ask?.title ?? "", isPresented: Binding(get: { ask != nil }, set: { if !$0 { ask = nil } }), presenting: ask) { ask in
                Button("Cancel", role: .cancel) {}
                Button(ask.button, role: .destructive) {
                    if let upload = ask.upload { drop(upload) } else if ask.photos { trash(ask.ids) } else { delete(ask) }
                }
            } message: { ask in
                Text(ask.message)
            }
            .sheet(item: $sheet) { sheet in
                switch sheet {
                case .rename(let item):
                    NameCard("Rename", action: "Save", name: item.name, in: item.parent, isFolder: item.isFolder, renaming: true) {
                        try await services.files.rename(item.id, to: $0)
                    }
                case .history(let item):
                    VersionHistorySheet(item)
                case .move(let ids, let item):
                    FolderPicker(title: "Move to", verb: "Move to", moving: ids, from: item) { pick, name in
                        guard self.sheet != nil else { return }
                        self.sheet = nil
                        if let pick { move(ids, to: pick, named: name) }
                    }
                case .export(let ids, let zip, let name):
                    ExportSheet(ids, zip: zip, name: name)
                }
            }
    }

    private func drop(_ upload: String) {
        Task {
            do {
                try await services.transfers.cancel(upload)
                done(false)
            } catch { router.fail(error, "Couldn't discard the upload.") }
        }
    }

    private func trash(_ ids: [FileID]) {
        busy.wrappedValue = true
        FileMoves(services: services, router: router).trash(ids, after: { done(false) }, ended: { busy.wrappedValue = false })
    }

    private func delete(_ ask: FileAsk) {
        busy.wrappedValue = true
        Task {
            defer { busy.wrappedValue = false }
            do {
                guard try await services.session.stepUp("Authenticate to permanently delete \(ask.ids.count == 1 ? "this item" : "these items")") else { return }
                try await services.files.deleteForever(ask.ids)
                router.toast("Deleted for good")
                done(false)
            } catch { router.fail(error, ask.ids.count > TrashProgress.part ? "Couldn't delete everything." : "Couldn't delete.") }
        }
    }

    private func move(_ ids: [FileID], to pick: FolderPick, named name: String) {
        FileMoves(services: services, router: router)
            .run("Couldn't move.", done: "Moved to \(name)", { try await $0.move(ids, to: pick.id, trail: pick.trail) }, after: { done(true) })
    }
}

private struct ProtectedFolderMessage: ViewModifier {
    @Environment(Router.self) private var router
    @Binding var shown: Bool
    let service: String?

    func body(content: Content) -> some View {
        content.alert("Beebeeb manages this folder", isPresented: $shown) {
            Button("Open Settings") {
                router.presented = []
                router.tab = .settings
                router.paths[.settings] = service == "Mail Backup" ? [.settingsPage(.backups), .mailBackup] : [.settingsPage(.backups)]
            }
            .keyboardShortcut(.defaultAction)
            Button("OK", role: .cancel) {}
        } message: {
            Text("\(service ?? "A Beebeeb service") keeps its files here, so they can't be moved, renamed or deleted. Turn it on or off in Settings.")
        }
    }
}
