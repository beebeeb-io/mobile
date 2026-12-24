import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Markdown, code, tables, HTML and plain text: read, and edit when the service allows it.
struct TextScreen: View {
    let item: FileItem
    /// True while the editor is open.
    @Binding var editing: Bool
    /// A version written here, or read here on purpose: not "a newer version arrived".
    let showing: (String?) -> Void
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @Environment(\.scenePhase) private var phase
    @State private var document: TextDocument
    /// Set while editing.
    @State private var draft: String?
    /// The version a draft that was kept from before was made from.
    @State private var draftBase: String?
    /// A kept draft was looked for.
    @State private var looked = false
    @State private var showSource = false
    @State private var saving = false
    @State private var conflict: Conflict?
    @State private var discarding = false
    @State private var failure: String?
    @State private var failureTitle = "Save failed"
    /// The save that failed can work as a new file.
    @State private var asNew = false
    /// Remembered per file type.
    @AppStorage private var wrap: Bool

    /// The version that got there first, as far as it could be read.
    private struct Conflict: Identifiable {
        let version: FileVersion?
        var id: String { version?.id ?? "" }
    }

    init(item: FileItem, document: TextDocument, startEditing: Bool, editing: Binding<Bool>, showing: @escaping (String?) -> Void) {
        self.item = item
        self.showing = showing
        _editing = editing
        _document = State(initialValue: document)
        _wrap = AppStorage(wrappedValue: false, "textWrap.\((item.name as NSString).pathExtension.lowercased())")
        _draft = State(initialValue: startEditing && document.editable && !item.readOnly && document.totalLines == nil ? document.text : nil)
    }

    private var ext: String { (item.name as NSString).pathExtension.lowercased() }
    /// The start of a longer file is never written back over the whole of it.
    private var editable: Bool { document.editable && !item.readOnly && document.totalLines == nil }
    private var dirty: Bool { draft.map { $0 != document.text } ?? false }
    private var table: Bool { ext == "csv" || ext == "tsv" }
    private var rendered: Bool { document.kind == .markdown || document.kind == .html }
    /// Code and plain text: numbered lines and the Wrap button.
    private var source: Bool { !rendered && !table }

    var body: some View {
        keeping(ZStack { content })
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .safeAreaInset(edge: .top, spacing: 0) { header }
            .interactiveDismissDisabled(dirty)
            .toolbar {
                if draft != nil {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("Cancel") { if dirty { discarding = true } else { draft = nil } }.disabled(saving)
                    }
                    ToolbarItem(placement: .confirmationAction) {
                        if saving {
                            ProgressView()
                        } else {
                            Button { if dirty { save() } else { draft = nil } } label: {
                                Text("Done").fontWeight(.semibold).foregroundStyle(Color(.systemBackground))
                            }
                            .buttonStyle(.glassProminent).tint(Color(.label))
                        }
                    }
                } else {
                    if editable {
                        ToolbarItem(placement: .topBarTrailing) {
                            Button("Edit", systemImage: "pencil") { draft = document.text }.disabled(saving)
                        }
                        ToolbarSpacer(.fixed, placement: .topBarTrailing)
                    }
                    if source {
                        ToolbarItem(placement: .topBarTrailing) {
                            Button("Wrap lines", systemImage: "list.bullet") { wrap.toggle() }
                                .accessibilityValue(wrap ? "On" : "Off")
                        }
                        ToolbarSpacer(.fixed, placement: .topBarTrailing)
                    }
                }
            }
            .onChange(of: draft != nil, initial: true) { _, now in editing = now }
            .alert("You have unsaved changes", isPresented: $discarding) {
                Button("Save") { save() }.keyboardShortcut(.defaultAction)
                Button("Discard changes", role: .destructive) { draft = nil }
                Button("Keep editing", role: .cancel) {}
            } message: {
                Text("Save them as a new, encrypted version, or discard them.")
            }
            .sheet(item: $conflict) { conflictSheet($0.version) }
            .errorAlert(failureTitle, $failure, newFile: asNew) { keepBoth() }
    }

    /// The draft outlives the screen and the app.
    private func keeping(_ page: some View) -> some View {
        page
            .onAppear(perform: restore)
            .onChange(of: draft == nil) { _, done in
                // Saved or discarded.
                if done {
                    draftBase = nil
                    services.preview.keepDraft(nil, of: item.id)
                }
            }
            .onChange(of: phase) { _, now in if now != .active { keepDraft() } }
            .onDisappear(perform: keepDraft)
    }

    // MARK: head

    @ViewBuilder private var header: some View {
        if draft != nil {
            if dirty {
                line {
                    Circle().fill(t.accent).frame(width: 7, height: 7).accessibilityHidden(true)
                    Text(["Changes not saved yet", document.versionNumber.map { "version \($0)" }].compactMap { $0 }.joined(separator: " · "))
                    Spacer()
                }
            }
        } else if notText {
            readOnlyNote.padding(.horizontal).padding(.vertical, 4).background(.bar)
        } else if rendered {
            VStack(spacing: 4) {
                Picker("View", selection: $showSource) {
                    Text("Rendered").tag(false)
                    Text("Source").tag(true)
                }
                .pickerStyle(.segmented)
                if !editable { readOnlyNote }
            }
            .padding(.horizontal)
            .padding(.vertical, 4)
            .background(.bar)
        } else if !editable {
            readOnlyNote.padding(.horizontal).padding(.vertical, 4).background(.bar)
        } else if !table {
            line {
                Text("\(Syntax.name(ext)) · \(lineCount) lines · UTF-8").monospaced()
                Spacer()
                Text(wrap ? "Wrap on" : "Wrap off")
            }
        }
    }

    private func line(@ViewBuilder _ parts: () -> some View) -> some View {
        HStack(spacing: 6) { parts() }
            .font(.footnote)
            .foregroundStyle(t.textSecondary)
            .padding(.horizontal)
            .padding(.vertical, 6)
            .background(.bar)
    }

    /// DI-1527: what is not plain text shows the reason only, never a page of bytes.
    private var notText: Bool { document.readOnlyReason == .binary || document.readOnlyReason == .notUTF8 }

    private var readOnlyNote: some View {
        let reason = document.readOnlyReason ?? (item.size > 2 * 1024 * 1024 ? .tooLarge : nil)
        let (why, rest) = switch reason {
        case .tooLarge: ("Read-only: this file is larger than 2 MB.", "Large files open read-only. Open it on your Mac or in another app to edit it.")
        case .binary: ("Read-only: this file isn't plain text.", "")
        case .notUTF8: ("Read-only: this file isn't UTF-8 text.", "")
        case nil where item.readOnly && item.managedBy != nil: ("Read-only: a Beebeeb service keeps this file.", "It can be read here, not changed.")
        case nil: ("Read-only: you can read this file, but not edit it here.", "")
        }
        var what = rest
        // Cut text must not pass for the whole file. The numbered lines say it under themselves past 500.
        if let lines = document.totalLines, !(source && lines > 500) {
            what = "\(what) Only the start of it is shown here.".trimmingCharacters(in: .whitespaces)
        }
        return Text("\(Text(why).bold()) \(what)")
            .font(.footnote)
            .foregroundStyle(t.textSecondary)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(12)
            .background(Color(.secondarySystemGroupedBackground), in: .rect(cornerRadius: 14))
    }

    private var lineCount: Int { document.totalLines ?? document.text.utf8.lazy.filter { $0 == 10 }.count + (document.text.hasSuffix("\n") ? 0 : 1) }

    @ViewBuilder private var content: some View {
        if notText {
            Color.clear
        } else if draft != nil {
            PlainTextEditor(text: Binding(get: { draft ?? "" }, set: { if draft != nil { draft = $0 } }),
                            markdown: document.kind == .markdown, caret: t.accentDeep)
        } else if document.kind == .html, !showSource {
            HTMLView(html: document.text)
        } else if document.kind == .markdown, !showSource {
            MarkdownView(text: document.text)
        } else if table {
            TableView(text: document.text, tabs: ext == "tsv", partial: document.totalLines != nil)
        } else {
            SourceView(text: document.text, ext: ext, numbered: source, wrap: wrap || !source, total: document.totalLines)
        }
    }

    // MARK: two versions

    private func conflictSheet(_ version: FileVersion?) -> some View {
        let device = version?.device ?? "the other device"
        let when = version.map { [Calendar.current.isDateInToday($0.date) ? $0.date.clockTime : $0.date.dayText, "version \($0.number)"].joined(separator: " · ") }
        let added = (draft ?? "").split(separator: "\n", omittingEmptySubsequences: false).count
            - document.text.split(separator: "\n", omittingEmptySubsequences: false).count
        let delta = added == 0 ? "" : " · \(added > 0 ? "+" : "−")\(abs(added)) \(abs(added) == 1 ? "line" : "lines")"
        return NavigationStack {
            TwoVersions(name: item.name, note: "Changed on \(device) while you were editing", mine: "not saved\(delta)",
                        theirs: when ?? "newer", device: version?.device ?? "Another device", mineLabel: "Your edit · this iPhone",
                        cancel: { conflict = nil }) { choice in
                conflict = nil
                switch choice {
                case .keepBoth: keepBoth()
                case .overwrite: saveOverNewer()
                case .skip: discardForNewer()
                }
            }
        }
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
    }

    // MARK: saving

    /// The app can be ended in the background, and a session can end under the editor.
    private func keepDraft() {
        guard let draft else { return }
        services.preview.keepDraft(!dirty ? nil : TextDocument(id: item.id, text: draft, baseVersion: draftBase ?? document.baseVersion,
                                                               kind: document.kind, editable: true), of: item.id)
    }

    /// What was typed and not saved the last time is back in the editor.
    private func restore() {
        guard !looked, !notText else { return }
        looked = true
        guard let kept = services.preview.draft(of: item.id) else { return }
        guard kept.text != document.text else { return services.preview.keepDraft(nil, of: item.id) }
        draftBase = kept.baseVersion
        draft = kept.text
    }

    private func save() {
        guard let text = draft, !saving else { return }
        var next = document
        next.text = text
        if let draftBase { next.baseVersion = draftBase }
        run { try await write(next) }
    }

    /// The person chose this: write on top of the newer version, which stays in the history.
    private func saveOverNewer() {
        guard let text = draft else { return }
        run {
            var next = try await current()
            next.text = text
            try await write(next)
        }
    }

    private func keepBoth() {
        guard let text = draft else { return }
        let trail = router.trail
        run {
            // A folder in Trash takes nothing in. Without an answer the upload waits for the folder it was in.
            var folder = item.parent
            do { folder = try await services.transfers.usable(folder) } catch {}
            let name = try await services.transfers.freeName(item.name, in: folder)
            try await services.transfers.add([.data(Data(text.utf8), name: name)], to: folder,
                                             trail: trail.last == folder ? trail : [])
            router.toast("Saving your text as \"\(name)\"" + (folder == item.parent ? "" : " in Files"))
            // An earlier save that still waits is part of this text, so it is in the new file.
            try? await services.files.resolveSync(item.id, .skip)
            // Anything typed since stays in the editor, on the old base, so the next save asks again.
            guard draft == text else { return }
            draft = nil
            if let now = try? await current() {
                document = now
                showing(now.baseVersion)
            }
        }
    }

    private func discardForNewer() {
        run(failing: "Couldn't show the other version") {
            let now = try await current()
            // An earlier save that still waits is part of the text that is given up here.
            try? await services.files.resolveSync(item.id, .skip)
            document = now
            draft = nil
            showing(now.baseVersion)
        }
    }

    private func current() async throws -> TextDocument {
        services.preview.close(item.id)
        guard case .text(let now) = try await services.preview.open(item.id) else {
            throw DriveError(kind: .other, text: "The newer version cannot be read here as text.")
        }
        return now
    }

    private func write(_ next: TextDocument) async throws {
        document = try await services.preview.saveText(next)
        draftBase = nil
        showing(document.baseVersion)
        // Typed while this ran: still there and still unsaved, so the editor stays open.
        if draft == next.text { draft = nil }
        router.toast(document.versionNumber.map { "Saved · encrypted · version \($0)" } ?? "Saved on this iPhone · uploads when you're back")
    }

    private func run(failing title: String? = nil, _ work: @escaping @MainActor () async throws -> Void) {
        // One at a time: a second tap on a sheet that is leaving starts nothing.
        guard !saving else { return }
        saving = true
        failureTitle = title ?? "Save failed"
        Task {
            do { try await work() } catch let error as DriveError where error.kind == .conflict {
                conflict = Conflict(version: (try? await services.files.details(item.id))?.versions.first { $0.current })
            } catch {
                asNew = title == nil && [.refused, .notFound, .unreadable, .other].contains((error as? DriveError)?.kind ?? .other)
                failure = error.words
            }
            saving = false
        }
    }
}
