import BeebeebUIKit
import DriveCore
import DriveKit
import Photos
import SwiftUI
import UIKit

public enum PreviewMediaScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        guard case .preview(let items, let start) = route else { return nil }
        let files = items.filter { !$0.isFolder }
        if files.first(where: { $0.id == start })?.kind == .audio {
            return AnyView(AudioScreen(files.filter { $0.kind == .audio }, start: start))
        }
        // The viewer sets itself dark: the colours are read again inside it, so they follow.
        return AnyView(Themed { PreviewScreen(files, start: start) })
    }
}

extension Router {
    /// Closes the preview that starts at `id` and what lies on it, never another screen: it may already be gone.
    func closePreview(_ id: FileID) {
        if let level = presented.firstIndex(where: { $0.route.isPreview(of: id) }) {
            presented.removeSubrange(level...)
        } else if (presented.last.map { $0.path.last ?? $0.route } ?? paths[tab]?.last)?.isPreview(of: id) == true {
            dismiss()
        }
    }
}

private extension Route {
    func isPreview(of id: FileID) -> Bool { if case .preview(_, let start) = self { start == id } else { false } }
}

/// Pictures and videos open in the black viewer (0605); everything else is one file with Share and its menu (0408).
private func isMedia(_ kind: FileKind) -> Bool { kind == .image || kind == .raw || kind == .video }

private enum ViewerSheet: Identifiable {
    case details(FileItem), rename(FileItem), move(FileItem)
    var id: String {
        switch self {
        case .details: "details"
        case .rename: "rename"
        case .move: "move"
        }
    }
}

private struct PreviewScreen: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    private let start: FileID
    private let media: Bool
    @State private var items: [FileItem]
    @State private var current: FileID?
    @State private var bars = true
    /// Locked files that passed Face ID or the password on this screen.
    @State private var unlocked: Set<FileID> = []
    /// Originals that arrived, and those on their way. The screen holds a download, so a swipe does not stop it.
    @State private var originals: Set<FileID> = []
    @State private var downloads: [FileID: Task<Void, Never>] = [:]
    @State private var infos: [FileID: MediaInfo] = [:]
    /// Versions that arrived while the file was on screen; shown only when asked.
    @State private var newer: [FileID: (item: FileItem, version: FileVersion?)] = [:]
    @State private var sheet: ViewerSheet?
    @State private var protected = false
    /// On their way to Trash: a change seen meanwhile must not close the viewer.
    @State private var trashing: Set<FileID> = []
    /// Something was pushed over the viewer, so changes made there were not seen.
    @State private var covered = false

    init(_ files: [FileItem], start: FileID) {
        let first = files.first { $0.id == start } ?? files.first
        let media = first.map { isMedia($0.kind) } ?? false
        self.start = start
        self.media = media
        _items = State(initialValue: media ? files.filter { isMedia($0.kind) } : first.map { [$0] } ?? [])
        _current = State(initialValue: first?.id)
    }

    var body: some View {
        if items.isEmpty {
            StatePage(symbol: "doc", title: "Nothing to show", text: "This file is not here any more.",
                      action: ("Close", { router.dismiss() }))
        } else {
            screen(at: items.firstIndex { $0.id == current } ?? 0)
        }
    }

    private func shut(_ item: FileItem) -> Bool { item.locked && !unlocked.contains(item.id) }

    private func screen(at index: Int) -> some View {
        let item = items[index]
        let shown = bars || !media
        // The safe area is read here: the pager itself fills the screen.
        return GeometryReader { space in pager(at: index, insets: space.safeAreaInsets) }
            .ignoresSafeArea(.keyboard)
            .safeAreaInset(edge: .top, spacing: 0) {
                if let arrived = newer[item.id] {
                    NewerVersionNote(device: arrived.version?.device, date: arrived.version?.date) { showNewer(item.id) }
                }
            }
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if media {
                    chrome(item).opacity(shown ? 1 : 0).allowsHitTesting(shown).accessibilityHidden(!shown)
                }
            }
            .background(media ? Color.black : Color(.systemBackground), ignoresSafeAreaEdges: .all)
            .navigationTitle(title(item))
            .navigationSubtitle(subtitle(item))
            .navigationBarTitleDisplayMode(.inline)
            .toolbarVisibility(.hidden, for: .tabBar)
            .toolbarVisibility(shown ? .visible : .hidden, for: .navigationBar)
            .statusBarHidden(!shown)
            .preferredColorScheme(media ? .dark : nil)
            .toolbar {
                if router.presented.contains(where: { isThis($0.route) }) {
                    ToolbarItem(placement: .topBarLeading) { Button("Back", systemImage: "chevron.backward") { router.dismiss() } }
                }
                if media {
                    ToolbarItem(placement: .topBarTrailing) { Menu("File actions", systemImage: "ellipsis") { menu(item) } }
                } else if !item.sharedWithMe {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button("Share", systemImage: "square.and.arrow.up") { gated(item) { router.present(.share(item)) } }
                            .disabled(item.waitingUpload)
                    }
                    ToolbarSpacer(.fixed, placement: .topBarTrailing)
                }
            }
            .modifier(FileMenu(item: item, on: !media))
            .protectedFolderMessage(isPresented: $protected, service: item.managedBy == "mail_backup" ? "Mail Backup" : nil)
            .sheet(item: $sheet) { shown in
                // A sheet is a presentation of its own: it is told to be dark, and reads its colours there.
                Themed { sheetContent(shown) }.preferredColorScheme(media ? .dark : nil)
            }
            .onDisappear {
                covered = true
                // Closed, not merely covered: nothing keeps downloading for a viewer that is gone.
                if !router.presented.contains(where: { isThis($0.route) }) {
                    for id in Array(downloads.keys) {
                        stopDownload(id)
                        services.preview.close(id)
                    }
                }
            }
            .onChange(of: services.session.state) { _, now in
                // A lock of the app ends what was unlocked and what was on its way.
                if now == .locked {
                    unlocked = []
                    for id in Array(downloads.keys) { stopDownload(id) }
                }
            }
            .onChange(of: item.id) { old, _ in showNewer(old) }
            .onChange(of: quarter(item)) { _, now in
                if let now, now > 0 { AccessibilityNotification.Announcement("\(now * 25) percent").post() }
            }
            .task(id: item.id) {
                if covered {
                    covered = false
                    await reload(item.id)
                }
                let neighbours = [index - 1, index + 1].filter(items.indices.contains).map { items[$0] }
                services.preview.prefetch(neighbours.filter { !$0.locked }.map(\.id))
                for await folder in services.files.changes where folder == item.parent { await reload(item.id) }
            }
            .task(id: "\(item.id) \(item.versionID ?? "") \(shut(item))") {
                if media && !shut(item) && infos[item.id] == nil { infos[item.id] = try? await services.preview.mediaInfo(item.id) }
            }
    }

    private func pager(at index: Int, insets: EdgeInsets) -> some View {
        let shownID = items[index].id
        let near = Set(items[max(0, index - 1)...min(items.count - 1, index + 1)].map(\.id))
        return ScrollView(.horizontal) {
            LazyHStack(spacing: 0) {
                ForEach(items) { item in
                    PreviewPage(item: item, camera: camera(item.id), isCurrent: item.id == shownID, isNear: near.contains(item.id), insets: insets,
                                unlocked: $unlocked, original: originals.contains(item.id),
                                fetching: downloads[item.id] != nil, noOriginal: { originals.remove(item.id) },
                                tap: { if media { withAnimation { bars.toggle() } } },
                                keep: { keep(item, $0) },
                                close: { router.dismiss() })
                        .containerRelativeFrame([.horizontal, .vertical])
                }
            }
            .scrollTargetLayout()
        }
        .scrollTargetBehavior(.paging)
        .scrollPosition(id: $current)
        .scrollIndicators(.hidden)
        .ignoresSafeArea()
    }

    private func camera(_ id: FileID) -> String {
        [infos[id]?.camera, infos[id]?.lens, infos[id]?.exposure].compactMap { $0 }.joined(separator: " · ")
    }

    // MARK: titles

    private func taken(_ item: FileItem) -> Date? { infos[item.id]?.taken ?? item.created ?? item.modified }

    /// A photo is headed by its day, a file by its name.
    private func title(_ item: FileItem) -> String {
        guard media, let date = taken(item) else { return item.name }
        return Calendar.current.isDateInToday(date) ? "Today" : date.listText
    }

    private func subtitle(_ item: FileItem) -> String {
        guard media else { return "" }
        // A RAW file is told apart from its JPEG by the name.
        let what = item.kind == .raw ? item.name : infos[item.id]?.from
        let length = item.duration.map { Duration.seconds($0).formatted(.time(pattern: .minuteSecond)) }
        return [taken(item)?.clockTime, what, length].compactMap { $0 }.joined(separator: " · ")
    }

    // MARK: under the picture (0605)

    private func chrome(_ item: FileItem) -> some View {
        VStack(spacing: Space.md) {
            if downloads[item.id] != nil, let done = services.preview.progress[item.id] {
                ProgressView(value: min(max(done, 0), 1)).tint(.white).padding(.horizontal, Space.lg).accessibilityLabel("Original")
            }
            if !shut(item) { pills(item) }
            if items.count > 1 { Filmstrip(items: items, current: $current) }
            actions(item)
        }
        .padding(.bottom, Space.xs)
    }

    @ViewBuilder private func pills(_ item: FileItem) -> some View {
        let reduced = services.preview.reduced.contains(item.id) && !originals.contains(item.id)
        HStack {
            if item.kind == .raw {
                previewPill(["Camera preview", rawFormat(item)].joined(separator: " · "))
                Spacer()
                originalPill("RAW · \(item.size.formatted(.byteCount(style: .file)))")
            } else if item.kind == .image && (reduced || originals.contains(item.id)) {
                if reduced { previewPill(["Preview", infos[item.id]?.preview].compactMap { $0 }.joined(separator: " · ")) }
                Spacer()
                originalControl(item, reduced: reduced)
            }
        }
        .padding(.horizontal, Space.lg)
    }

    /// "Sony ARW": the make from the camera's name, the format from the file's.
    private func rawFormat(_ item: FileItem) -> String {
        let make = infos[item.id]?.camera?.split(separator: " ").first.map(String.init)
        return [make, (item.name as NSString).pathExtension.uppercased()].compactMap { $0 }.joined(separator: " ")
    }

    private func previewPill(_ text: String) -> some View {
        HStack(spacing: 6) {
            Circle().fill(t.accent).frame(width: 6, height: 6).accessibilityHidden(true)
            Text(text)
        }
        .font(.footnote).foregroundStyle(.white)
        .padding(.horizontal, Space.md).padding(.vertical, 6)
        .background(.white.opacity(0.14), in: Capsule())
    }

    private func originalPill(_ text: String) -> some View {
        Text(text).font(.footnote.weight(.medium)).foregroundStyle(.black).monospacedDigit()
            .padding(.horizontal, Space.md).padding(.vertical, 6)
            .background(.white.opacity(0.92), in: Capsule())
    }

    @ViewBuilder private func originalControl(_ item: FileItem, reduced: Bool) -> some View {
        let size = item.size.formatted(.byteCount(style: .file))
        if !reduced {
            originalPill("Original · \(size)")
        } else if downloads[item.id] != nil {
            Button { stopDownload(item.id) } label: {
                originalPill("Original · \(part(services.preview.progress[item.id] ?? 0, of: item.size))")
            }
            .accessibilityHint("Cancels the download")
        } else if !services.system.online && item.offline != .ready {
            originalPill("Original needs a connection")
        } else {
            Button { download(item) } label: { originalPill("Original · \(size)") }
                .accessibilityHint("Downloads the full file")
        }
    }

    private func quarter(_ item: FileItem) -> Int? {
        downloads[item.id] != nil ? services.preview.progress[item.id].map { Int($0 * 4) } : nil
    }

    private func download(_ item: FileItem) {
        AccessibilityNotification.Announcement("Loading original").post()
        downloads[item.id] = Task {
            do {
                _ = try await services.preview.openOriginal(item.id)
                if Task.isCancelled { return }
                originals.insert(item.id)
                AccessibilityNotification.Announcement("Original ready").post()
                // Swiped away meanwhile: the page opens it again when it is shown.
                if current != item.id { services.preview.close(item.id) }
            } catch {
                if Task.isCancelled { return }
                if !(error is CancellationError) { router.fail(error, "Couldn't get the original.") }
            }
            downloads[item.id] = nil
        }
    }

    private func stopDownload(_ id: FileID) { downloads.removeValue(forKey: id)?.cancel() }

    private func actions(_ item: FileItem) -> some View {
        HStack(spacing: 0) {
            if !item.sharedWithMe {
                Button { gated(item) { router.present(.share(item)) } } label: { actionLabel("Share", "square.and.arrow.up") }
                    .disabled(item.waitingUpload)
            }
            // A download that failed is not on this iPhone: the same button tries again.
            if item.offline == .no || item.offline == .failed {
                Button { gated(item) { keep(item, true) } } label: { actionLabel("Offline", "arrow.down.circle") }
                    .disabled(item.waitingUpload)
            } else {
                Menu {
                    Button("Remove from this iPhone", systemImage: "xmark.circle") { keep(item, false) }
                } label: { actionLabel("On iPhone", "arrow.down.circle.fill") }
            }
            Button { gated(item) { sheet = .details(item) } } label: { actionLabel("Details", "info.circle") }
                .disabled(item.waitingUpload)
            if !item.sharedWithMe {
                Button { edit(item) { trash(item) } } label: { actionLabel("Trash", "trash") }
            }
        }
        .buttonStyle(.plain)
        .foregroundStyle(.white)
    }

    private func actionLabel(_ title: String, _ symbol: String) -> some View {
        VStack(spacing: 2) {
            Image(systemName: symbol).font(.title3).frame(height: 26)
            Text(title).font(.caption2.weight(.medium)).lineLimit(1)
        }
        .frame(maxWidth: .infinity, minHeight: 44)
        .contentShape(Rectangle())
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .accessibilityShowsLargeContentViewer { Label(title, systemImage: symbol) }
    }

    // MARK: the photo's menu (0606)

    @ViewBuilder private func menu(_ item: FileItem) -> some View {
        if item.waitingUpload {
            Button("Show uploads", systemImage: "arrow.up.circle") { router.present(.uploads) }
        } else {
            Section {
                Button("Save to iPhone", systemImage: "arrow.down.circle") { gated(item) { saveToPhotos(item) } }
                if !item.sharedWithMe {
                    Button("Move", systemImage: "folder") { edit(item) { sheet = .move(item) } }
                    Button("Rename", systemImage: "pencil") { edit(item) { sheet = .rename(item) } }
                    Button("Duplicate", systemImage: "square.on.square") {
                        let trail = router.trail
                        edit(item) { gated(item) { run("Couldn't duplicate.", done: "Making a copy") { try await $0.duplicate(item.id, trail: trail) } } }
                    }
                }
            }
            // What the old app did and no frame draws.
            Section {
                Button("Copy file name", systemImage: "doc.on.doc") {
                    UIPasteboard.general.string = item.name
                    router.toast("File name copied")
                }
                if !item.sharedWithMe {
                    Button(item.locked ? "Unlock file" : "Lock file", systemImage: item.locked ? "lock.open" : "lock") {
                        // Taking a lock away asks first, also when the file was already opened here.
                        Task {
                            do {
                                if item.locked { guard try await services.files.unlock(item.id) else { return } }
                                try await services.files.setLocked(item.id, !item.locked)
                                router.toast(item.locked ? "Unlocked" : "Locked in Beebeeb Drive")
                                await reload(item.id)
                            } catch { router.fail(error, "Couldn't change the lock.") }
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder private func sheetContent(_ sheet: ViewerSheet) -> some View {
        switch sheet {
        case .details(let item):
            MediaDetails(item: item)
        case .move(let file):
            FolderPicker(title: "Move to", verb: "Move to", moving: [file.id], from: file) { pick, name in
                guard self.sheet != nil else { return }
                self.sheet = nil
                if let pick { move(file, to: pick, named: name) }
            }
        case .rename(let item):
            NameCard("Rename", action: "Save", name: item.name, in: item.parent, isFolder: false, renaming: true) {
                try await services.files.rename(item.id, to: $0)
                await reload(item.id)
            }
        }
    }

    // MARK: actions

    /// A locked file asks Face ID or the password before it is handed out.
    private func gated(_ item: FileItem, _ then: @escaping @MainActor () -> Void) {
        guard shut(item) else { return then() }
        Task {
            do {
                if try await services.files.unlock(item.id) {
                    unlocked.insert(item.id)
                    then()
                }
            } catch { router.fail(error) }
        }
    }

    /// Rename, move and delete in a service's folder only say why not.
    private func edit(_ item: FileItem, _ change: () -> Void) {
        if item.readOnly { protected = true } else { change() }
    }

    private func run(_ failed: String, done: String, _ work: @escaping @MainActor (any FilesService) async throws -> Void) {
        Task {
            do {
                try await work(services.files)
                router.toast(done)
            } catch { router.fail(error, failed) }
        }
    }

    private func move(_ item: FileItem, to pick: FolderPick, named name: String) {
        run("Couldn't move.", done: "Moved to \(name)") {
            try await $0.move([item.id], to: pick.id, trail: pick.trail)
            await reload(item.id)
        }
    }

    private func keep(_ item: FileItem, _ on: Bool) {
        run(on ? "Couldn't keep it on this iPhone." : "Couldn't remove it from this iPhone.",
            done: !on ? "Removed from this iPhone" : media ? "Keeping the original on this iPhone" : "Keeping on this iPhone") {
            try await $0.setOffline(item.id, on)
            if let i = items.firstIndex(where: { $0.id == item.id }) { items[i].offline = on ? .queued : .no }
        }
    }

    /// No question in front of it (0610): Undo and the Trash both bring it back. The next one slides in.
    private func trash(_ item: FileItem) {
        // A second tap while the first is on its way must not end in an error over the Undo.
        guard trashing.insert(item.id).inserted else { return }
        stopDownload(item.id)
        Task {
            defer { trashing.remove(item.id) }
            do {
                try await services.files.trash([item.id])
            } catch {
                router.fail(error, "Couldn't move to Trash.") { trash(item) }
                return
            }
            guard let i = items.firstIndex(where: { $0.id == item.id }) else { return }
            router.toast("Moved to Trash") {
                Task {
                    do {
                        try await services.files.restore([item.id])
                        guard !items.contains(where: { $0.id == item.id }), !items.isEmpty else { return }
                        items.insert(item, at: min(i, items.count))
                        current = item.id
                    } catch { router.fail(error, "Couldn't restore.") }
                }
            }
            if items.count == 1 { return close() }
            withAnimation {
                // Only if it is still the one on screen: the person may have swiped on.
                if current == item.id { current = items[i + 1 < items.count ? i + 1 : i - 1].id }
                items.remove(at: i)
            }
        }
    }

    private func saveToPhotos(_ item: FileItem) {
        Task {
            let allowed = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
            guard allowed == .authorized || allowed == .limited else {
                router.failed("Allow Beebeeb Drive to add to Photos in the iPhone's Settings.")
                return
            }
            do {
                guard let url = try await services.files.exportCopy([item.id], zip: false).first else {
                    throw DriveError(kind: .notFound, text: "This file is not here any more.")
                }
                defer { services.files.discardCopies([url]) }
                try await addToPhotos(url, video: item.kind == .video)
                router.toast("Saved to Photos")
            } catch { router.fail(error, "Couldn't save to Photos.") }
        }
    }

    // MARK: a newer version (1519)

    /// The version that arrived takes the place of the one read so far, with what was known about that one.
    private func showNewer(_ id: FileID) {
        guard let arrived = newer.removeValue(forKey: id) else { return }
        stopDownload(id)
        originals.remove(id)
        infos[id] = nil
        replace(id, with: arrived.item)
    }

    private func replace(_ id: FileID, with fresh: FileItem) {
        if let i = items.firstIndex(where: { $0.id == id }) { items[i] = fresh }
    }

    /// Renamed, locked, a new or restored version, or gone.
    private func reload(_ id: FileID) async {
        do {
            let fresh = try await services.files.item(id)
            guard let i = items.firstIndex(where: { $0.id == id }) else { return }
            if fresh.locked && !items[i].locked { unlocked.remove(id) }
            var kept = fresh
            if let shown = items[i].versionID, fresh.versionID != shown, id == current, !shut(fresh) {
                // What is being read is not swapped by itself.
                kept.versionID = shown
                let version = try? await services.files.details(id).versions.first { $0.current }
                newer[id] = (fresh, version)
            }
            replace(id, with: kept)
        } catch let error as DriveError where error.kind == .locked && services.session.state != .locked {
            // While the whole app is locked, `.locked` says nothing about this file.
            unlocked.remove(id)
            if let i = items.firstIndex(where: { $0.id == id }) { items[i].locked = true }
        } catch let error as DriveError where error.kind == .notFound {
            if !Task.isCancelled && !trashing.contains(id) && items.contains(where: { $0.id == id }) { close() }
        } catch {}
    }

    private func isThis(_ route: Route) -> Bool { route.isPreview(of: start) }

    private func close() { router.closePreview(start) }
}

/// The Kit's menu (0402), for a file that is not in the black viewer.
private struct FileMenu: ViewModifier {
    let item: FileItem
    let on: Bool
    func body(content: Content) -> some View {
        if on { content.fileActions(item, in: .preview) } else { content }
    }
}

/// Outside the main actor: Photos runs the change block on its own queue.
private func addToPhotos(_ url: URL, video: Bool) async throws {
    try await PHPhotoLibrary.shared().performChanges {
        PHAssetCreationRequest.forAsset().addResource(with: video ? .video : .photo, fileURL: url, options: nil)
    }
}

/// "12.4 of 30.9 MB", the unit said once when both have the same one.
func part(_ done: Double, of total: Int64) -> String {
    let all = total.formatted(.byteCount(style: .file))
    let some = Int64(Double(total) * min(max(done, 0), 1)).formatted(.byteCount(style: .file))
    let unit = all.drop { $0 != " " && $0 != "\u{a0}" }
    return "\(!unit.isEmpty && some.hasSuffix(unit) ? String(some.dropLast(unit.count)) : some) of \(all)"
}

/// The thumbnails under the photo: the open one larger; dragging them scrubs.
private struct Filmstrip: View {
    let items: [FileItem]
    @Binding var current: FileID?
    @State private var width: CGFloat = 0

    var body: some View {
        // Built once the width is known, so the open photo starts in the middle.
        Color.clear
            .frame(height: 56)
            .overlay { if width > 0 { strip } }
            .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { width = $0 }
    }

    private var strip: some View {
        ScrollView(.horizontal) {
            LazyHStack(spacing: 3) {
                ForEach(items) { item in
                    let open = item.id == current
                    FileThumbnail(item, size: .tile)
                        .frame(width: 56, height: 56)
                        .frame(width: open ? 54 : 34, height: open ? 56 : 46)
                        .clipShape(RoundedRectangle(cornerRadius: open ? 8 : 4))
                        .overlay { if open { RoundedRectangle(cornerRadius: 8).strokeBorder(.white, lineWidth: 2) } }
                        .padding(.horizontal, open ? 3 : 0)
                        .contentShape(Rectangle())
                        .onTapGesture { current = item.id }
                        .accessibilityElement()
                        .accessibilityLabel(item.name)
                        .accessibilityAddTraits(open ? [.isButton, .isSelected] : .isButton)
                        .accessibilityAction { current = item.id }
                }
            }
            .scrollTargetLayout()
        }
        .contentMargins(.horizontal, max(0, width / 2 - 30), for: .scrollContent)
        .scrollTargetBehavior(.viewAligned)
        .scrollPosition(id: $current, anchor: .center)
        .scrollIndicators(.hidden)
    }
}
