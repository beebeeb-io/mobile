import BeebeebUIKit
import DriveCore
import DriveKit
import QuickLook
import SwiftUI

/// One document: text, a table, a PDF, an archive, or an Office file to read.
struct DocumentScreen: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @State private var item: FileItem
    /// A locked file that has not passed Face ID or the password.
    @State private var shut: Bool
    /// Face ID is asked for by itself once; after a cancel the button asks.
    @State private var asked = false
    @State private var unlocking = false
    @State private var content: PreviewContent?
    @State private var failure: DriveError?
    /// Opening takes longer than a second.
    @State private var slow = false
    /// The text opens in the editor, once: for a file that was just made.
    @State private var startEditing: Bool
    @State private var editing = false
    /// Moves on when the person asks for the newer version.
    @State private var generation = 0
    /// The versions shown or saved here; any other one is newer.
    @State private var seen: Set<String>
    @State private var newer: FileVersion?
    @State private var officeSheet = false
    /// "Open in another app" was chosen on that sheet: its question waits until the sheet is gone.
    @State private var leaving = false
    @State private var elsewhere = false

    init(item: FileItem, edit: Bool = false) {
        _startEditing = State(initialValue: edit)
        _item = State(initialValue: item)
        _shut = State(initialValue: item.locked)
        _seen = State(initialValue: Set([item.versionID].compactMap { $0 }))
    }

    private var ext: String { (item.name as NSString).pathExtension.lowercased() }
    private var office: Bool { [.word, .excel, .powerpoint].contains(item.kind) }
    /// Word and PowerPoint 97 to 2003 have no read view here, so they are not even downloaded.
    private var older: Bool { office && (ext == "doc" || ext == "ppt") }
    private var archive: Bool { item.kind == .zip || item.kind == .archive }
    /// Only over a version that is on screen.
    private var changed: Bool { content != nil && !editing && !shut && !seen.isEmpty && item.versionID.map { !seen.contains($0) } == true }
    private var presented: Bool { router.presented.contains { isThis($0.route) } }

    var body: some View {
        // One view that stays, so the task does not start over when the lock page gives way.
        ZStack {
            page
            // The head's buttons hang on a view of their own, so they can leave while the editor is open
            // without the document under them being rebuilt.
            if !editing { head }
        }
        .navigationTitle(item.name)
        .navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden(editing)
        // As the media preview does. It also keeps a tap on the current tab from dropping a draft without a question.
        .toolbarVisibility(.hidden, for: .tabBar)
        .toolbar {
            // A full screen cover has no swipe to close it. While editing, the editor's own button leads.
            if !editing && presented {
                ToolbarItem(placement: .topBarLeading) { Button("Back", systemImage: "chevron.left") { router.dismiss() } }
            }
        }
        .safeAreaInset(edge: .top, spacing: 0) {
            if changed { NewerVersionNote(device: newer?.device, date: newer?.date) { showNewer() } }
        }
        .openElsewhere(item.id, asked: $elsewhere)
        .sheet(isPresented: $officeSheet, onDismiss: {
            if leaving {
                leaving = false
                elsewhere = true
            }
        }) {
            OfficeSheet {
                leaving = true
                officeSheet = false
            }
        }
        .task {
            let changes = services.files.changes
            await refresh()
            for await folder in changes where folder == item.parent { await refresh() }
        }
        .onChange(of: services.session.state) { _, now in
            // A lock of the app ends what was unlocked, as in the media preview.
            if now == .locked && item.locked { shutNow() }
        }
        .onDisappear {
            // A sheet or another tab over it is not leaving; the router has already dropped a screen that left.
            Task { if !onStack { services.preview.close(item.id) } }
        }
    }

    private var head: some View {
        Color.clear
            .frame(width: 0, height: 0)
            .accessibilityHidden(true)
            .toolbar {
                if !shut {
                    if office, !older, !item.sharedWithMe, case .file = content {
                        ToolbarItem(placement: .topBarTrailing) { Button("Edit", systemImage: "pencil") { officeSheet = true } }
                        ToolbarSpacer(.fixed, placement: .topBarTrailing)
                    }
                    if shares && !item.waitingUpload && !item.sharedWithMe {
                        ToolbarItem(placement: .topBarTrailing) {
                            Button("Share", systemImage: "square.and.arrow.up") { router.present(.share(item)) }
                        }
                        ToolbarSpacer(.fixed, placement: .topBarTrailing)
                    }
                }
            }
            .fileActions(item, in: .preview, edit: editOffice)
    }

    /// "Edit" in the menu of an Office file says where to edit it (DI-1510).
    private var editOffice: (@MainActor () -> Void)? {
        guard office else { return nil }
        return { officeSheet = true }
    }

    /// The text and code heads have no Share; a table's does.
    private var shares: Bool {
        if case .text = content { ext == "csv" || ext == "tsv" } else { true }
    }

    @ViewBuilder private var page: some View {
        if shut {
            StatePage(symbol: "lock", title: "Locked",
                      text: "Tap to authenticate and view this file. Files opened through the iOS Files app are not locked.",
                      action: (unlocking ? "Authenticating..." : "Unlock", { unlock() }))
                .task {
                    if !asked {
                        asked = true
                        unlock()
                    }
                }
        } else if older {
            olderCard
        } else if let failure {
            failed(failure)
        } else if let content {
            shown(content).id(generation)
        } else {
            loading
                .task(id: generation) {
                    slow = false
                    await load()
                }
                .task(id: generation) {
                    try? await Task.sleep(for: .seconds(1))
                    if !Task.isCancelled { slow = true }
                }
        }
    }

    @ViewBuilder private func shown(_ content: PreviewContent) -> some View {
        switch content {
        case .text(let document):
            TextScreen(item: item, document: document, startEditing: startEditing, editing: $editing) { version in
                if let version { seen.insert(version) }
                Task {
                    await refresh()
                    // A save that did not say its version: the one there now is it.
                    if version == nil, let now = item.versionID { seen.insert(now) }
                }
            }
            .onAppear { startEditing = false }
        case .archive(let entries):
            ArchiveScreen(item: item, entries: entries) { elsewhere = true }
        case .file(let url) where item.kind == .pdf || url.pathExtension.lowercased() == "pdf":
            PDFScreen(url: url)
        case .file(let url) where QLPreviewController.canPreview(url as NSURL):
            QuickLookView(url: url)
                .ignoresSafeArea(edges: .bottom)
                .safeAreaInset(edge: .bottom, spacing: 0) {
                    if office {
                        Text("View only on iPhone")
                            .font(.footnote)
                            .foregroundStyle(t.textSecondary)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 8)
                            .background(.bar)
                    }
                }
        default:
            StatePage(symbol: "doc", title: office ? "Couldn't show this document" : "No preview",
                      text: office ? "Nothing was changed." : "This kind of file cannot be shown here.", large: true) {
                StateButton("Open in another app", .amber) { elsewhere = true }
            }
        }
    }

    // MARK: states

    /// Nothing for the first second, then what is going on and a way out. The stack stays when that switches, so
    /// the load that hangs on it is not started again.
    private var loading: some View {
        ZStack {
            if slow {
                let done = services.preview.progress[item.id]
                StatePage(symbol: "lock.fill", title: "Decrypting on this iPhone", text: item.name + (done.map(amount) ?? ""), large: true) {
                    Group {
                        if let done { ProgressView(value: min(max(done, 0), 1)) } else { ProgressView() }
                    }
                    .tint(t.text)
                    .frame(maxWidth: 220)
                    StateButton("Cancel") { router.dismiss() }
                }
            } else {
                Color.clear
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    /// " · 46 of 120 MB": the unit once when both have the same.
    private func amount(_ done: Double) -> String {
        let style = ByteCountFormatStyle(style: .file, spellsOutZero: false)
        let total = item.size.formatted(style)
        var part = Int64(min(max(done, 0), 1) * Double(item.size)).formatted(style)
        if let unit = total.split(whereSeparator: \.isWhitespace).last.map(String.init), part.hasSuffix(unit) {
            part = part.dropLast(unit.count).trimmingCharacters(in: .whitespaces)
        }
        return " · \(part) of \(total)"
    }

    private var olderCard: some View {
        let (app, kind) = ext == "doc" ? ("Word", "Word 97–2003 document") : ("PowerPoint", "PowerPoint 97–2003 presentation")
        return StatePage(symbol: "doc.text.fill", title: "No preview for older \(app) files",
                         text: "\(item.name) · \(item.size.formatted(.byteCount(style: .file))), a \(kind). Open it in another app, or open it in Beebeeb Drive on your Mac.",
                         large: true) {
            StateButton("Open in another app", .amber) { elsewhere = true }
            if item.offline == .no {
                StateButton("Make available offline") { keepOffline() }
            }
        }
    }

    @ViewBuilder private func failed(_ error: DriveError) -> some View {
        switch error.kind {
        case .tooLarge:
            tooLarge(error)
        // An archive that cannot be listed says why in its own words: only a failed decryption is called one.
        case .unreadable where !archive || error.code == "crypto":
            UnreadableState(item) { retry() }
        // DI-0121: it opens by itself once there is a connection.
        case .offline:
            StatePage(symbol: "icloud.slash", title: "Needs a connection",
                      text: "\(item.name) isn't on this iPhone yet. Connect to open it.", large: true) {
                StateButton("Try again") { retry() }
            }
            .onChange(of: services.system.online) { _, online in if online { retry() } }
        default:
            StatePage(symbol: error.kind == .locked ? "lock" : "exclamationmark.triangle",
                      title: error.kind == .locked ? "Locked" : "Could not load", text: error.text, large: true) {
                if archive && (error.kind == .unreadable || error.kind == .refused) {
                    StateButton("Open in another app", .amber) { elsewhere = true }
                }
                StateButton("Try again") { retry() }
            }
        }
    }

    @ViewBuilder private func tooLarge(_ error: DriveError) -> some View {
        let size = item.size.formatted(.byteCount(style: .file))
        let free = services.system.freeSpace
        // A copy needs its size plus 1 GB. With more than that free it is another limit, so the card must not
        // say this iPhone is short of room.
        if let free, free >= item.size + 1_000_000_000 {
            StatePage(symbol: "doc.text.fill", title: "Too large to preview here", text: "\(item.name) is \(size). \(error.text)", large: true) {
                StateButton("Open in another app", .amber) { elsewhere = true }
            }
        } else {
            let room = free.map { " (\($0.formatted(.byteCount(style: .file))) free)" } ?? ""
            StatePage(symbol: "doc.text.fill", title: "Too large to preview here",
                      text: "\(item.name) is \(size), more than this iPhone has room to decrypt\(room). Nothing was downloaded. Free up space on this iPhone, or open it on your Mac.",
                      large: true) {
                StateButton("Storage", .amber) {
                    router.presented = []
                    router.tab = .settings
                    router.paths[.settings] = [.storage]
                }
            }
        }
    }

    // MARK: work

    private func load() async {
        do {
            let opened = try await services.preview.open(item.id)
            // The screen left while this loaded: nothing else would let the file go.
            if Task.isCancelled {
                if !onStack { services.preview.close(item.id) }
                return
            }
            // The text is of this version, also when the list this came from was behind.
            if case .text(let document) = opened, let version = document.baseVersion { seen.insert(version) }
            content = opened
        } catch let error as DriveError where error.kind == .locked && appOpen {
            shut = true
        } catch {
            if !Task.isCancelled { failure = error as? DriveError ?? DriveError(kind: .other, text: error.localizedDescription) }
        }
    }

    private func retry() {
        failure = nil
        generation += 1
    }

    private func showNewer() {
        if let version = item.versionID { seen.insert(version) }
        services.preview.close(item.id)
        content = nil
        failure = nil
        generation += 1
    }

    private func keepOffline() {
        Task {
            do {
                try await services.files.setOffline(item.id, true)
                router.toast("Keeping on this iPhone")
                await refresh()
            } catch { router.fail(error, "Couldn't keep it on this iPhone.") }
        }
    }

    /// While the whole app is locked (it lies over this screen), `.locked` says nothing about this file.
    private var appOpen: Bool { if case .open = services.session.state { true } else { false } }

    private func unlock() {
        guard !unlocking else { return }
        unlocking = true
        Task {
            do {
                if try await services.files.unlock(item.id) { shut = false }
            } catch {
                router.fail(error)
            }
            unlocking = false
        }
    }

    /// Renamed, moved, locked or unlocked, or a new or restored version. The content never changes by itself.
    private func refresh() async {
        do {
            let fresh = try await services.files.item(item.id)
            if Task.isCancelled { return }
            if fresh.locked && !item.locked { shutNow() }
            if item.locked && !fresh.locked { shut = false }
            item = fresh
            // The person's own save, sent after it had waited here.
            if let own = services.preview.sentVersion(item.id), own == fresh.versionID { seen.insert(own) }
            if seen.isEmpty, let version = fresh.versionID { seen.insert(version) }
            if changed {
                // Who and when, when the list of versions can be read; the note shows without them.
                newer = try? await services.files.details(item.id).versions.first { $0.current }
            }
        } catch let error as DriveError where error.kind == .locked && appOpen {
            if !item.locked {
                item.locked = true
                shutNow()
            }
        } catch {}
    }

    /// Locked from the menu just now: no Face ID question on top of that, and never at the cost of a draft.
    private func shutNow() {
        guard !editing else { return }
        asked = true
        shut = true
        content = nil
    }

    private func isThis(_ route: Route) -> Bool {
        if case .document(let other, _) = route { other.id == item.id } else { false }
    }

    private var onStack: Bool {
        router.presented.contains { isThis($0.route) || $0.path.contains(where: isThis) }
            || router.paths.values.contains { $0.contains(where: isThis) }
    }
}

extension View {
    /// An empty text is a cancelled Face ID question: nothing to say.
    func errorAlert(_ title: String, _ message: Binding<String?>, newFile: Bool = false,
                    saveAsNew: @escaping @MainActor () -> Void = {}) -> some View {
        alert(title, isPresented: Binding(get: { message.wrappedValue?.isEmpty == false }, set: { if !$0 { message.wrappedValue = nil } })) {
            if newFile { Button("Save as a new file") { saveAsNew() } }
            Button("OK", role: .cancel) {}
        } message: {
            Text(message.wrappedValue ?? "")
        }
    }
}

/// Inline QuickLook; SwiftUI's own modifier only presents it over the screen.
struct QuickLookView: UIViewControllerRepresentable {
    let url: URL

    final class Source: NSObject, QLPreviewControllerDataSource {
        let url: URL
        init(_ url: URL) { self.url = url }
        func numberOfPreviewItems(in controller: QLPreviewController) -> Int { 1 }
        func previewController(_ controller: QLPreviewController, previewItemAt index: Int) -> QLPreviewItem { url as NSURL }
    }

    func makeCoordinator() -> Source { Source(url) }
    func makeUIViewController(context: Context) -> QLPreviewController {
        let controller = QLPreviewController()
        controller.dataSource = context.coordinator
        return controller
    }
    func updateUIViewController(_ controller: QLPreviewController, context: Context) {}
}
