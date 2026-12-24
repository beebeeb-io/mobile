import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// The type picker (1521), then the name (1522).
struct NewFile: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    let folder: FileID?
    @State private var step: Step?
    @State private var office = false

    private struct Step: Hashable {
        let markdown: Bool
        /// The default name, free in the folder, without the extension.
        let base: String
        let place: String
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                Label("Encrypted on this iPhone before it leaves", systemImage: "lock.fill")
                    .font(.footnote).foregroundStyle(t.textSecondary)
                SectionHead("Pick a type").padding(.top, Space.md)
                // Four across, as the frame draws them; two when the names need the room.
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 4, alignment: .top),
                                         count: typeSize.isAccessibilitySize ? 2 : 4), spacing: 16) {
                    tile("Markdown", ".md", accent: true) { open(markdown: true) }
                    tile("Text", ".txt") { open(markdown: false) }
                }
                .padding(.top, 10)
                Button { office = true } label: {
                    Text("Word, Excel and PowerPoint: create them on your Mac or on the web.")
                        .font(.footnote).foregroundStyle(t.textSecondary).multilineTextAlignment(.leading)
                }
                .buttonStyle(.plain)
                .padding(.top, 14)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(16)
        }
        .navigationTitle("New file")
        .navigationDestination(item: $step) { NewFileName(folder: folder, markdown: $0.markdown, base: $0.base, place: $0.place) }
        .alert("Edit on your Mac or on the web", isPresented: $office) {
            Button("OK", role: .cancel) {}
        } message: {
            Text("On the iPhone, Word, Excel and PowerPoint files open to read. Create and edit them in Beebeeb Drive on your Mac or on the web; they show up here, encrypted.")
        }
    }

    /// The name is looked up first, so the field does not change under the person's fingers.
    private func open(markdown: Bool) {
        Task {
            let wanted = markdown ? "Untitled note.md" : "Untitled.txt"
            let free = (try? await services.transfers.freeName(wanted, in: folder)) ?? wanted
            step = Step(markdown: markdown, base: (free as NSString).deletingPathExtension,
                        place: await services.placeName(folder))
        }
    }

    private func tile(_ name: String, _ ext: String, accent: Bool = false, action: @escaping @MainActor () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 7) {
                // A drawing: its size does not follow the text size, and the label below says the same.
                Image(systemName: "doc").font(.system(size: 34, weight: .light))
                    .overlay(alignment: .bottom) {
                        Text(ext).font(.system(size: 9, weight: accent ? .semibold : .medium, design: .monospaced)).padding(.bottom, 8)
                    }
                    .foregroundStyle(accent ? t.accentDeep : t.text)
                    .frame(width: 60, height: 60)
                    .background(accent ? t.accentTint : .clear, in: RoundedRectangle(cornerRadius: 16))
                    .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(accent ? t.accent : t.cardBorder, lineWidth: accent ? 1.5 : 0.5))
                Text(name).font(.footnote.weight(accent ? .semibold : .regular)).foregroundStyle(t.text)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .ignore)
        .accessibilityAddTraits(.isButton)
        .accessibilityLabel("\(name), \(ext)")
    }
}

private struct NewFileName: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    @FocusState private var focused: Bool
    let folder: FileID?
    let markdown: Bool
    let place: String
    @State private var base: String
    @State private var selection: TextSelection?
    /// As typed, with its dot.
    @State private var ext = ".txt"
    /// The name that is known to be taken.
    @State private var taken: String?
    /// Why the last Create did not work.
    @State private var failed: String?
    @State private var busy = false

    init(folder: FileID?, markdown: Bool, base: String, place: String) {
        self.folder = folder
        self.markdown = markdown
        self.place = place
        _base = State(initialValue: base)
    }

    private var suffix: String { markdown ? "md" : ext.trimmingCharacters(in: CharacterSet(charactersIn: ". ")) }
    /// The name without an extension typed a second time ("notes.md" stays "notes.md").
    private var stem: String {
        var stem = base.trimmingCharacters(in: .whitespaces)
        if stem.lowercased().hasSuffix("." + suffix.lowercased()) { stem.removeLast(suffix.count + 1) }
        return stem
    }
    private var name: String { stem + "." + suffix }
    private var ready: Bool { !busy && !stem.isEmpty && !suffix.isEmpty && taken != name }
    private var problem: String? {
        taken == name ? "There's already a file called \(name) here. Choose another name." : failed
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 10) {
                let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(spacing: Space.sm)) : AnyLayout(HStackLayout(spacing: Space.sm))
                layout {
                    box(TextField("Name", text: $base, selection: $selection).focused($focused))
                        .accessibilityLabel("Name")
                    if !markdown {
                        box(TextField(".txt", text: $ext)
                            .font(.body.monospaced()).multilineTextAlignment(.center))
                            .frame(maxWidth: typeSize.isAccessibilitySize ? .infinity : 82)
                            .accessibilityLabel("Extension")
                            .accessibilityHint("Any plain-text extension, like py or json.")
                    }
                }
                if !markdown {
                    Wrap {
                        ForEach(["txt", "py", "js", "json", "sh", "log", "csv"], id: \.self) { chip($0) }
                    }
                }
                ErrorLine(text: problem)
                Text("Goes into \(place). The name is encrypted too."
                     + (markdown ? "" : " Word, Excel, PowerPoint and other non-text extensions aren't offered here."))
                    .font(.footnote).foregroundStyle(t.textSecondary)
            }
            .padding(16)
        }
        .navigationTitle(markdown ? "New Markdown note" : "New text file")
        .navigationBarBackButtonHidden(busy)
        .interactiveDismissDisabled(busy)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                if busy {
                    ProgressView().accessibilityLabel("Creating")
                } else {
                    Button(markdown ? "Create note" : "Create file") { Task { await create() } }.disabled(!ready)
                }
            }
        }
        .onSubmit { Task { await create() } }
        .onAppear {
            focused = true
            selection = TextSelection(range: base.startIndex..<base.endIndex)
        }
        .task(id: name) {
            failed = nil
            let asked = name
            guard !stem.isEmpty, !suffix.isEmpty else { return }
            try? await Task.sleep(for: .milliseconds(250))
            guard !Task.isCancelled, let free = try? await services.transfers.freeName(asked, in: folder),
                  !Task.isCancelled, free != asked else { return }
            taken = asked
        }
    }

    private func box(_ field: some View) -> some View {
        field
            .textInputAutocapitalization(.never).autocorrectionDisabled().submitLabel(.done)
            .tint(t.accentDeep)
            .padding(Space.md)
            .background(t.card, in: RoundedRectangle(cornerRadius: Radius.xl))
            .overlay(RoundedRectangle(cornerRadius: Radius.xl).strokeBorder(t.separatorStrong))
    }

    private func chip(_ suggestion: String) -> some View {
        let chosen = suffix == suggestion
        return Button { ext = ".\(suggestion)" } label: {
            Text(".\(suggestion)").font(.footnote.monospaced()).lineLimit(1)
                .foregroundStyle(chosen ? Color(.systemBackground) : t.textSecondary)
                .padding(.horizontal, 10).padding(.vertical, 6)
                .background(chosen ? Color(.label) : t.card, in: Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Use .\(suggestion)")
        .accessibilityAddTraits(chosen ? .isSelected : [])
    }

    private func create() async {
        guard ready else { return }
        let sheet = router.presented.last?.id, trail = router.trail
        let wanted = name
        busy = true
        defer { busy = false }
        do {
            let item = try await services.transfers.newText(wanted, markdown ? .markdown : .text, in: folder, trail: trail)
            guard router.close(sheet) else { return }
            router.toast("\(item.name) created · encrypted")
            // A document is pushed, so it has a way back; a picture opens in the media preview.
            if case .document = Route.opening(item) {
                router.push(.document(item, edit: true))
            } else {
                router.cover(.opening(item), trail: trail)
            }
        } catch { failed = error.words }
    }
}

/// The chips one after the other, on a new line when they do not fit: iOS has no layout for that.
private struct Wrap: Layout {
    private let gap: CGFloat = 6

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let all = frames(proposal.width ?? .infinity, subviews)
        return CGSize(width: all.map(\.maxX).max() ?? 0, height: all.map(\.maxY).max() ?? 0)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        for (subview, frame) in zip(subviews, frames(bounds.width, subviews)) {
            subview.place(at: CGPoint(x: bounds.minX + frame.minX, y: bounds.minY + frame.minY), proposal: ProposedViewSize(frame.size))
        }
    }

    private func frames(_ width: CGFloat, _ subviews: Subviews) -> [CGRect] {
        var x: CGFloat = 0, y: CGFloat = 0, line: CGFloat = 0
        return subviews.map { subview in
            let size = subview.sizeThatFits(.unspecified)
            // Half a point spare: the width given back is the widest line's own.
            if x > 0, x + size.width > width + 0.5 { x = 0; y += line + gap; line = 0 }
            defer { x += size.width + gap; line = max(line, size.height) }
            return CGRect(origin: CGPoint(x: x, y: y), size: size)
        }
    }
}
