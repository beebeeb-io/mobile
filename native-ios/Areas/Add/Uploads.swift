import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI
import UniformTypeIdentifiers

/// What needs attention, what is uploading, what waits (0427).
struct Uploads: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var asking: Ask?
    /// Uploads with an action under way, so a second tap does nothing.
    @State private var running: Set<String> = []
    @State private var places: [FileID: String] = [:]

    /// What throws work away is asked first: `cancel` for a running upload, else discard.
    private struct Ask {
        let item: UploadItem
        let cancel: Bool
    }

    var body: some View {
        let items = services.transfers.items
        let failed = items.filter(\.hasFailed)
        let sending = items.filter { $0.state == .sending || $0.state == .preparing }
        let waiting = items.filter { $0.state == .waiting || $0.state == .waitingForWifi || $0.state == .paused }
        let done = items.filter { $0.state == .done }
        let pausable = items.filter { $0.state == .preparing || $0.state == .sending || $0.state == .waiting || $0.state == .waitingForWifi }
        let paused = items.filter { $0.state == .paused }
        List {
            if !items.isEmpty {
                Text(summary(items))
                    .font(.footnote).foregroundStyle(t.textSecondary).multilineTextAlignment(.center)
                    .frame(maxWidth: .infinity)
                    .listRowBackground(Color.clear).listRowSeparator(.hidden)
            }
            if !services.transfers.conflicts.isEmpty {
                Button("Some files already exist. Choose what to do", systemImage: "doc.on.doc") {
                    router.dismiss()
                    router.present(.conflicts)
                }
            }
            group("Needs attention", failed)
            group("Uploading", sending)
            group("Waiting", waiting)
            group("Done", done)
        }
        .listStyle(.plain)
        .overlay {
            if items.isEmpty && services.transfers.conflicts.isEmpty {
                StatePage(symbol: "arrow.up.circle", title: "No uploads", text: "Files you add show here while they upload.")
            }
        }
        .safeAreaInset(edge: .bottom) {
            if !pausable.isEmpty || !paused.isEmpty {
                GlassButton(title: pausable.isEmpty ? "Resume all" : "Pause all") {
                    if pausable.isEmpty {
                        for item in paused { run(item.id) { try await services.transfers.resume(item.id) } }
                    } else {
                        for item in pausable { run(item.id) { try await services.transfers.pause(item.id) } }
                    }
                }
                .padding(16)
            }
        }
        .navigationTitle("Uploads")
        .task(id: Set(items.compactMap(\.folder))) {
            for folder in Set(items.compactMap(\.folder)) where places[folder] == nil {
                places[folder] = await services.placeName(folder)
            }
        }
        .alert(asking?.cancel == true ? "Cancel upload" : "Discard upload",
               isPresented: Binding(get: { asking != nil }, set: { if !$0 { asking = nil } }), presenting: asking) { ask in
            Button(ask.cancel ? "Cancel upload" : "Discard upload", role: .destructive) {
                run(ask.item.id) {
                    if ask.cancel { try await services.transfers.cancel(ask.item.id) } else { try await services.transfers.drop(ask.item.id) }
                }
            }
            Button(ask.cancel ? "Keep uploading" : "Keep", role: .cancel) {}
        } message: { ask in
            Text(ask.cancel ? "\"\(ask.item.name)\" will not be uploaded. To upload the file, add it again."
                 : "Discarding \"\(ask.item.name)\" removes the unfinished upload and what was already stored of it. To upload the file, add it again.")
        }
    }

    @ViewBuilder private func group(_ title: String, _ items: [UploadItem]) -> some View {
        if !items.isEmpty {
            Section {
                ForEach(items) { row($0) }
            } header: {
                SectionHead(title)
            }
        }
    }

    private func row(_ item: UploadItem) -> some View {
        // At large text sizes the button goes under the name.
        let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: Space.sm))
            : AnyLayout(HStackLayout(spacing: Space.md))
        let what = HStack(spacing: Space.md) {
            FileIcon(kind(item.name))
            VStack(alignment: .leading, spacing: 2) {
                Text(item.name).lineLimit(2).truncationMode(.middle)
                Text(state(item)).font(.footnote).foregroundStyle(t.textSecondary)
                if item.state == .sending {
                    ProgressView(value: min(max(item.progress, 0), 1)).tint(t.text).accessibilityHidden(true)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .accessibilityElement(children: .combine)
        return layout {
            what
            if item.hasFailed {
                Button("Try again") { run(item.id) { try await services.transfers.retry(item.id) } }
                    .buttonStyle(.glass)
                    .disabled(running.contains(item.id))
                    .accessibilityLabel("Try \(item.name) again")
            }
        }
        .listRowBackground(Color.clear)
        // Not a destructive role: the row stays until the question is answered.
        .swipeActions(edge: .trailing, allowsFullSwipe: false) {
            if item.state != .done {
                Button("Cancel") { ask(item) }.tint(t.red)
            }
        }
        .contextMenu {
            switch item.state {
            case .sending, .waiting, .waitingForWifi:
                Button("Pause", systemImage: "pause") { run(item.id) { try await services.transfers.pause(item.id) } }
            case .paused:
                Button("Resume upload", systemImage: "play") { run(item.id) { try await services.transfers.resume(item.id) } }
            default: EmptyView()
            }
            if item.state != .done {
                Button("Cancel upload", systemImage: "xmark", role: .destructive) { ask(item) }
            }
        }
    }

    /// Only the name is known of an upload: enough for its icon.
    private func kind(_ name: String) -> FileKind {
        guard let type = UTType(filenameExtension: (name as NSString).pathExtension) else { return .other }
        if type.conforms(to: .image) { return .image }
        if type.conforms(to: .movie) { return .video }
        if type.conforms(to: .audio) { return .audio }
        return type.conforms(to: .pdf) ? .pdf : .other
    }

    private func ask(_ item: UploadItem) {
        asking = Ask(item: item, cancel: !(item.state == .paused || item.hasFailed))
    }

    /// "3 of 5 · 42 MB left · Continues in the background", counted as the bar above the tabs does.
    private func summary(_ items: [UploadItem]) -> String {
        let moving = items.filter { $0.state == .waiting || $0.state == .preparing || $0.state == .sending }
        let done = items.filter { $0.state == .done }.count
        guard !moving.isEmpty else { return done == items.count ? "All uploaded" : "Nothing is uploading" }
        let total = done + moving.count
        var parts = ["\(min(done + 1, total)) of \(total)"]
        let left = moving.reduce(0.0) { $0 + Double($1.size ?? 0) * (1 - min(max($1.progress, 0), 1)) }
        if left > 0 { parts.append("\(bytes(Int64(left))) left") }
        parts.append("Continues in the background")
        return parts.joined(separator: " · ")
    }

    private func state(_ item: UploadItem) -> String {
        let to = "To \(item.folder.map { places[$0] ?? "this folder" } ?? "Files")"
        return switch item.state {
        case .waiting: [item.reason ?? item.size.map(bytes), to].compactMap { $0 }.joined(separator: " · ")
        case .waitingForWifi: "Waiting for Wi-Fi · \(to)"
        case .paused: "Paused · \(to)"
        case .preparing: "Preparing…"
        case .sending:
            if let size = item.size { sent(Int64(Double(size) * min(max(item.progress, 0), 1)), of: size) }
            else { item.progress.formatted(.percent.precision(.fractionLength(0))) }
        case .failed(let failure): failure.text
        case .done: "Stored in Europe · key stayed here"
        }
    }

    private func bytes(_ count: Int64) -> String { count.formatted(.byteCount(style: .file, spellsOutZero: false)) }

    /// "2.1 of 3.6 MB": the unit once when both have the same.
    private func sent(_ part: Int64, of whole: Int64) -> String {
        let total = bytes(whole)
        var done = bytes(part)
        let words = done.split(whereSeparator: \.isWhitespace)
        if words.count == 2, total.hasSuffix(words[1]) { done = String(words[0]) }
        return "\(done) of \(total)"
    }

    private func run(_ id: String, _ work: @escaping @MainActor () async throws -> Void) {
        guard running.insert(id).inserted else { return }
        Task {
            do { try await work() } catch { router.fail(error) }
            running.remove(id)
        }
    }
}

private extension UploadItem {
    var hasFailed: Bool { if case .failed = state { true } else { false } }
}
