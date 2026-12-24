import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// The Requests segment of the Shared tab (0503, 0510). The title and the segments are that screen's.
struct RequestsScreen: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @State private var version = 0
    @State private var closing: FileRequest?
    /// Requests with a call running.
    @State private var busy: Set<String> = []

    var body: some View {
        PagedList(version: version) { after in
            let page = try await services.requests.list(after: after)
            return (page.items, page.next)
        } row: { request in
            RequestRow(request: request, busy: busy.contains(request.id)) { menu(request) }
        } empty: {
            StatePage(symbol: "tray", title: "No file requests", text: "Ask anyone to send you files, even without a Beebeeb account.",
                      amber: true, action: ("New request", { router.present(.newRequest) }))
        }
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                AddButton("New request") { router.present(.newRequest) }
            }
        }
        .onChange(of: router.presented.contains { $0.route == .newRequest }) { _, open in
            if !open { version += 1 }
        }
        .alert("Close this request?", isPresented: Binding(get: { closing != nil }, set: { if !$0 { closing = nil } }), presenting: closing) { request in
            Button("Close request", role: .destructive) { close(request) }
            Button("Cancel", role: .cancel) {}
        } message: { _ in
            Text("No new uploads will be accepted. Files already received are kept.")
        }
    }

    /// 0507. A closed or expired request only offers View files and Remove.
    @ViewBuilder private func menu(_ request: FileRequest) -> some View {
        if request.isOpen {
            Section {
                Button("Copy link", systemImage: "square.and.arrow.up") { copy(request) }
                viewFiles(request)
            }
            Section {
                Button("Close request", systemImage: "trash", role: .destructive) { closing = request }
            }
        } else {
            viewFiles(request)
            Button("Remove", systemImage: "trash", role: .destructive) { remove(request) }
        }
    }

    private func viewFiles(_ request: FileRequest) -> some View {
        Button("View files", systemImage: "folder.fill") { router.push(.folder(request.folder)) }
    }

    private func copy(_ request: FileRequest) {
        act(request, "Couldn't copy the link.") {
            guard let url = try await services.requests.link(request) else {
                router.failed("Couldn't copy the link. This request is missing the key needed to rebuild it.")
                return
            }
            services.system.copySecret(url.absoluteString)
            router.toast("Link copied")
        }
    }

    private func close(_ request: FileRequest) {
        act(request, "Couldn't close the request.") {
            try await services.requests.close(request)
            version += 1
        }
    }

    private func remove(_ request: FileRequest) {
        act(request, "Couldn't remove the request.") {
            try await services.requests.remove(request)
            version += 1
        }
    }

    /// One call for one request at a time.
    private func act(_ request: FileRequest, _ failed: String, _ work: @escaping @MainActor () async throws -> Void) {
        guard busy.insert(request.id).inserted else { return }
        Task {
            do { try await work() } catch { router.fail(error, failed) }
            busy.remove(request.id)
        }
    }
}

private extension FileRequest {
    var expired: Bool { expires.map { $0 < .now } ?? false }
    var isOpen: Bool { !closed && !expired }
    /// It takes nothing more, though it was not closed.
    var full: Bool { maxFiles > 0 && files >= maxFiles || maxBytes.map { bytes >= $0 } ?? false }
}

private struct RequestRow<Actions: View>: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    @ScaledMetric(relativeTo: .body) private var side: CGFloat = 38
    let request: FileRequest
    let busy: Bool
    @ViewBuilder let menu: () -> Actions
    @State private var folderName: String?

    var body: some View {
        HStack(spacing: Space.sm) {
            let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: Space.xs))
                                                      : AnyLayout(HStackLayout(spacing: Space.sm))
            layout {
                PlaceRow(request.title, symbol: "tray", subtitle: subtitle)
                    .lineLimit(typeSize.isAccessibilitySize ? nil : 3)
                Text(request.closed ? "Closed" : request.expired ? "Expired" : request.full ? "Full" : "Open")
                    .font(.caption.weight(.semibold)).foregroundStyle(t.textSecondary)
                    .padding(.horizontal, 10).padding(.vertical, 4).background(t.card, in: Capsule())
            }
            .accessibilityElement(children: .combine)
            if busy {
                ProgressView()
            } else {
                Menu { menu() } label: {
                    Image(systemName: "ellipsis").foregroundStyle(t.textTertiary)
                        .frame(minWidth: 32, minHeight: 44).contentShape(Rectangle())
                }
                .buttonStyle(.borderless)
                .accessibilityLabel("More, \(request.title)")
            }
        }
        .contextMenu { if !busy { menu() } }
        .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] + side + Space.md }
        // `PlaceRow` ends its line before the state and the more button; here it runs under both.
        .alignmentGuide(.listRowSeparatorTrailing) { $0[.trailing] }
        .task(id: request.folder) {
            // A name that can't be read (locked, gone) is left out of the line.
            if let id = request.folder { folderName = try? await services.files.item(id).name } else { folderName = "Files" }
        }
    }

    /// The frame's line, then the note when there is one (the old app showed it; no frame draws it).
    private var subtitle: String {
        let note = request.note?.split(whereSeparator: \.isNewline).joined(separator: " ") ?? ""
        return note.isEmpty ? line : "\(line)\n\(note)"
    }

    /// "12 of 50 files · Expires 14 Nov", "3 files · Into Documents".
    private var line: String {
        let n = request.files
        let max = request.maxFiles
        // 1,000 is the most a request can take: said as a plain count.
        let count = n == 0 ? "No files"
            : max > 0 && max < 1000 ? "\(n) of \(max) \(max == 1 ? "file" : "files")"
            : "\(n) \(n == 1 ? "file" : "files")"
        var parts = [count]
        if let expires = request.expires, !request.closed {
            parts.append("\(request.expired ? "Expired" : "Expires") \(expires.dayText)")
        } else if let folderName {
            parts.append("Into \(folderName)")
        }
        // From the old app; no frame draws a size limit.
        if let limit = request.maxBytes {
            parts.append("\(request.bytes.formatted(.byteCount(style: .file))) of \(limit.formatted(.byteCount(style: .file)))")
        }
        return parts.joined(separator: " · ")
    }
}
