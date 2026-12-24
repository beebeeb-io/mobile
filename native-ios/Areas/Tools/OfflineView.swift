import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Available offline (0715, empty 0120): everything kept on this iPhone, to check what takes space or remove it.
struct OfflineView: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    @State private var items: [FileItem]?
    @State private var failed: String?
    /// What these copies take, as measured; no figure = the files' own sizes are added up. `of` = the copies that were
    /// ready then: measuring walks every file, so it is not repeated for each step of a download.
    @State private var measured: (of: Set<FileID>, bytes: Int64?)?
    @State private var selecting = false
    @State private var selection: Set<FileID> = []
    @State private var askAll = false
    @State private var busy = false
    @State private var newest = 0
    @State private var opening = false

    var body: some View {
        Group {
            if let items, !items.isEmpty {
                list(items)
            } else if items != nil {
                StatePage(symbol: "arrow.down.circle", title: "Nothing available offline",
                          text: "Use the ⋯ menu on a file or folder to keep it on this iPhone.")
            } else if let failed {
                StatePage(symbol: "exclamationmark.circle", title: "Could not load", text: failed,
                          action: ("Try again", { Task { await load() } }))
            } else {
                SkeletonList()
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(t.surface)
        .navigationTitle(selecting ? "\(selection.count) selected" : "Available offline")
        .navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden(selecting)
        .toolbarVisibility(selecting ? .hidden : .automatic, for: .tabBar)
        .toolbar {
            if let items, !items.isEmpty {
                if selecting {
                    SelectionToolbar(allSelected: selection.count == items.count,
                                     selectAll: { selection = selection.count == items.count ? [] : Set(items.map(\.id)) },
                                     done: { stopSelecting() })
                } else {
                    ToolbarItem(placement: .topBarTrailing) { Button("Select") { selecting = true } }
                }
            }
        }
        .task { await load() }
        .task {
            for await _ in services.files.anyChange { await load() }
        }
        .alert("Remove all from this iPhone?", isPresented: $askAll) {
            Button("Remove all", role: .destructive) { remove((items ?? []).map(\.id)) }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("The copies on this iPhone are removed. Your files stay in Beebeeb.")
        }
    }

    private func list(_ items: [FileItem]) -> some View {
        List(selection: $selection) {
            Section {
                Text("These stay on this iPhone and open without a connection. They don't count toward your downloaded files limit.")
                    .font(.subheadline).foregroundStyle(t.textSecondary)
                ViewThatFits(in: .horizontal) {
                    HStack { total(items); Spacer(); status(items) }
                    VStack(alignment: .leading) { total(items); status(items) }.frame(maxWidth: .infinity, alignment: .leading)
                }
                .padding(Space.md)
                .background(t.card, in: RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
                .accessibilityElement(children: .combine)
            }
            .listRowSeparator(.hidden)
            .selectionDisabled()
            ForEach(items) { row($0) }
        }
        .fileList(t)
        .environment(\.editMode, .constant(selecting ? .active : .inactive))
        .refreshable { await load() }
        .safeAreaInset(edge: .bottom) {
            Button {
                if selecting { remove(Array(selection)) } else { askAll = true }
            } label: {
                Text(selecting ? "Remove from this iPhone" : "Remove all from this iPhone")
                    .fontWeight(.semibold).frame(maxWidth: .infinity, minHeight: 50)
                    .background(t.card, in: Capsule())
            }
            .tint(t.text)
            .disabled(busy || (selecting && selection.isEmpty))
            .padding(.horizontal, Space.lg)
            .background(t.surface)
        }
    }

    private func total(_ items: [FileItem]) -> some View {
        // A measure of nothing while items are listed says less than their sizes.
        Text(size(measured?.bytes.flatMap { $0 > 0 ? $0 : nil } ?? items.reduce(0) { $0 + $1.size })).font(.headline)
    }

    private func status(_ items: [FileItem]) -> some View {
        var ready = 0, loading = 0, stuck = 0
        for item in items {
            switch item.offline {
            case .queued, .loading: loading += 1
            case .failed: stuck += 1
            case .ready, .no: ready += 1
            }
        }
        var parts = ["\(ready) \(ready == 1 ? "item" : "items") up to date"]
        if loading > 0 { parts.append("\(loading) downloading") }
        if stuck > 0 { parts.append("\(stuck) couldn't download") }
        return Text(parts.joined(separator: ", ")).font(.subheadline).foregroundStyle(t.textSecondary)
    }

    @ViewBuilder private func row(_ item: FileItem) -> some View {
        if selecting {
            FileRow(item, subtitle: subtitle(item))
        } else {
            HStack(spacing: Space.sm) {
                Button { open(item) } label: { FileRow(item, subtitle: subtitle(item)) }.buttonStyle(.plain)
                Menu {
                    if item.offline == .failed { Button("Try again", systemImage: "arrow.clockwise") { again(item.id) } }
                    Button("Remove from this iPhone", systemImage: "xmark.circle") { remove([item.id]) }
                } label: {
                    Image(systemName: "ellipsis").foregroundStyle(t.textTertiary)
                        .frame(minWidth: 32, minHeight: 44).contentShape(Rectangle())
                }
                .buttonStyle(.borderless)
                .accessibilityLabel("More, \(item.name)")
            }
            .swipeActions(edge: .trailing) {
                Button("Remove from this iPhone", systemImage: "xmark.circle") { remove([item.id]) }.tint(t.red)
            }
        }
    }

    /// nil leaves the row's own line, which says how a download is doing.
    private func subtitle(_ item: FileItem) -> String? {
        guard item.offline == .ready else { return nil }
        if item.isFolder {
            let count = item.itemCount.map { $0 == 1 ? "1 item" : "\($0.formatted()) items" }
            let parts = [count, item.size > 0 ? size(item.size) : nil].compactMap { $0 }
            return parts.isEmpty ? nil : parts.joined(separator: " · ")
        }
        return item.kind == .image || item.kind == .raw ? "Original · \(size(item.size))" : size(item.size)
    }

    /// A locked folder asks first; the screen that shows a locked file asks by itself.
    private func open(_ item: FileItem) {
        if item.isFolder {
            guard item.locked else { return router.push(.folder(item.id)) }
            guard !opening else { return }
            opening = true
            Task {
                do { if try await services.files.unlock(item.id) { router.push(.folder(item.id)) } } catch { router.fail(error) }
                opening = false
            }
            return
        }
        router.cover(.opening(item, among: items ?? []))
    }

    private func stopSelecting() {
        selecting = false
        selection = []
    }

    private func load() async {
        newest += 1
        let mine = newest
        do {
            let read = try await services.files.offlineItems()
            guard mine == newest else { return }
            items = read
            failed = nil
            selection.formIntersection(read.map(\.id))
            if read.isEmpty { selecting = false }
            let ready = Set(read.filter { $0.offline == .ready }.map(\.id))
            guard measured?.of != ready else { return }
            let uses = try? await services.settings.cacheUse()
            if mine == newest { measured = (ready, uses?.first { $0.kind == .offline }?.bytes) }
        } catch {
            guard mine == newest, !Task.isCancelled else { return }
            if items == nil { failed = error.words ?? "" } else { router.fail(error) }
        }
    }

    private func again(_ id: FileID) {
        Task { do { try await services.files.setOffline(id, true) } catch { router.fail(error, "Couldn't keep it on this iPhone.") } }
    }

    private func remove(_ ids: [FileID]) {
        guard !busy, !ids.isEmpty else { return }
        busy = true
        Task {
            // One that cannot be removed does not keep the others on the iPhone.
            var failure: Error?
            for id in ids {
                do { try await services.files.setOffline(id, false) } catch { failure = error }
            }
            if let failure {
                router.fail(failure, ids.count == 1 ? "Couldn't remove it from this iPhone." : "Couldn't remove all of them from this iPhone.")
            } else {
                router.toast("Removed from this iPhone")
                stopSelecting()
            }
            busy = false
            await load()
        }
    }
}
