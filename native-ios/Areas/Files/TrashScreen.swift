import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Trash (0747 to 0749b). Restore and delete permanently of one item are the Kit's, on the row.
struct TrashScreen: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t

    /// Trash is one question: the key only says that it was answered.
    @State private var list = Listing<Bool>()
    @State private var version = 0
    @State private var summary: TrashSummary?
    /// Names of the folders the items came from.
    @State private var origins: [FileID: String] = [:]
    @State private var askEmpty = false
    @State private var working = false
    @State private var opener = Opener()

    private var emptying: Bool { working || services.files.emptying != nil }
    private var isEmpty: Bool { list.items.isEmpty && list.next == nil }

    /// What the service says, else what is read: only once that is everything and no folder hides the size of what is in it.
    private var total: TrashSummary? {
        summary ?? (list.next == nil && !list.items.contains(where: \.isFolder)
            ? TrashSummary(count: list.items.count, bytes: list.items.reduce(0) { $0 + $1.size }) : nil)
    }

    var body: some View {
        Group {
            if let failed = list.failed {
                failurePage(failed) { list.reset(); version += 1 }
            } else if list.shown == nil {
                SkeletonList()
            } else if isEmpty, services.files.syncState == .reading {
                ProgressView("Reading your files…")
            } else if isEmpty, !emptying {
                StatePage(symbol: "trash", title: "Trash is empty", text: "Files you delete stay here for 30 days. Then they are deleted for good.")
            } else {
                rows
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(t.surface)
        .navigationTitle("Trash")
        .toolbarTitleDisplayMode(.inline)
        .toolbarVisibility(.hidden, for: .tabBar)
        .toolbar {
            if !isEmpty {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Empty", role: .destructive) { askEmpty = true }
                        .tint(t.red).disabled(emptying)
                        .accessibilityLabel("Empty Trash")
                }
            }
        }
        .alert("Empty Trash?", isPresented: $askEmpty) {
            Button("Cancel", role: .cancel) {}
            Button("Empty Trash", role: .destructive) { empty() }
        } message: {
            // The number is only said when it is known.
            Text("\(total.map { "\(counted($0.count)) and \($0.bytes.formatted(.byteCount(style: .file)))" } ?? "Everything in Trash") will be permanently deleted. They can't be restored by you or by Beebeeb, on any device.\(total.map { $0.count <= TrashProgress.part } == true ? "" : " \(TrashProgress.partsNote)")")
        }
        .refreshable { await load(pulled: true) }
        .task(id: version) { await load() }
        .task {
            for await _ in services.files.changes { version += 1 }
        }
    }

    private var rows: some View {
        List {
            if let progress = services.files.emptying {
                note("\(progress.done.formatted()) of \(progress.total.formatted()) items deleted for good. ",
                     value: Double(progress.done) / Double(max(progress.total, 1)), parts: progress.total > TrashProgress.part)
            } else if working {
                note("", value: nil, parts: (total?.count ?? 0) > TrashProgress.part)
            } else if let total {
                VStack(alignment: .leading, spacing: Space.xs) {
                    ViewThatFits(in: .horizontal) {
                        HStack { Text(counted(total.count)).fontWeight(.semibold); Spacer(); size(total) }
                        VStack(alignment: .leading) { Text(counted(total.count)).fontWeight(.semibold); size(total) }
                    }
                    Text("Deleted for good after 30 days.").font(.footnote).foregroundStyle(t.textSecondary)
                }
                .accessibilityElement(children: .combine)
                .noteCard()
                .noteRow()
            }
            ForEach(list.items) { item in
                // A tap gives the details. Nothing is restored from under an emptying Trash.
                FileRow(item, in: .trash, subtitle: subtitle(item)) { details(item) }
                    .disabled(emptying)
            }
            if let next = list.next { MoreRow(cursor: next, failed: list.moreFailed, more: more) }
        }
        .fileList(t)
    }

    private func details(_ item: FileItem) {
        let show: @MainActor () -> Void = { router.present(.details(item)) }
        if item.locked { opener.unlock(item.id, services: services, router: router, then: show) } else { show() }
    }

    private func size(_ total: TrashSummary) -> some View {
        Text("\(total.bytes.formatted(.byteCount(style: .file))), counts toward your storage")
            .font(.subheadline).foregroundStyle(t.textSecondary)
    }

    /// 0749b. There is no cancel: deleting for good is not undone halfway.
    private func note(_ done: String, value: Double?, parts: Bool) -> some View {
        VStack(alignment: .leading, spacing: Space.sm) {
            Text("\(Text("Emptying Trash.").fontWeight(.semibold)) \(done)\(parts ? "You can leave this screen. It asks for your password every \(TrashProgress.part) items." : "You can leave this screen; it carries on.")")
                .font(.footnote).foregroundStyle(t.textSecondary)
            if let value { ProgressView(value: min(value, 1)).tint(t.text) } else { ProgressView() }
        }
        .accessibilityElement(children: .combine)
        .noteCard()
        .noteRow()
    }

    /// "1.1 MB · From Documents · 30 Oct".
    private func subtitle(_ item: FileItem) -> String {
        let size = item.isFolder ? item.itemCount.map(counted) : item.size.formatted(.byteCount(style: .file))
        let from = item.parent.map { origins[$0] } ?? "Files"
        return [size, from.map { "From \($0)" }, item.trashed?.dayText].compactMap { $0 }.joined(separator: " · ")
    }

    /// `pulled`: the person asked for this read, so a failure is told even with a list on screen.
    private func load(pulled: Bool = false) async {
        let error = await list.load(true, isCurrent: { true }) { try await services.files.trashed(after: $0) }
        if pulled, let error, list.failed == nil { router.fail(error) }
        let found = try? await services.files.trashSummary()
        // A read that a newer one has taken over says nothing.
        if !Task.isCancelled { summary = found }
        await name(list.items)
    }

    private func more() async {
        await list.more { try await services.files.trashed(after: $1) }
        await name(list.items)
    }

    private func name(_ items: [FileItem]) async {
        for parent in Set(items.compactMap(\.parent)) where origins[parent] == nil {
            if Task.isCancelled { return }
            if let folder = try? await services.files.item(parent) { origins[parent] = folder.name }
        }
    }

    /// The task is not the view's: it carries on when the screen is left.
    private func empty() {
        Task {
            do {
                guard try await services.session.stepUp("Authenticate to empty Trash") else { return }
                working = true
                try await services.files.emptyTrash()
                router.toast("Trash emptied")
            } catch {
                router.fail(error, "Couldn't empty Trash.")
            }
            working = false
            version += 1
        }
    }
}
