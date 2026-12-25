import BeebeebUIKit
import DriveCore
import DriveKit
import QuickLook
import SwiftUI
import UniformTypeIdentifiers

/// What is inside an archive: open one entry, save one, or take out all files.
struct ArchiveScreen: View {
    let item: FileItem
    let entries: [ArchiveEntry]
    let openElsewhere: () -> Void
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    /// nil until the entries are sorted into folders, once: an archive can hold thousands.
    @State private var tree: Tree?
    /// Path of the folder shown, "" for the top.
    @State private var folder = ""
    @State private var opened: URL?
    @State private var busy: String?
    /// The folder picker is on its way up: a second tap must not put another one over it.
    @State private var picking = false
    @State private var failureTitle = ""
    @State private var failure: String?

    var body: some View {
        List {
            if let tree, !tree.children.isEmpty {
                Text("\(Text(tree.unpacked).bold()) \(tree.encrypted ? "This archive is password-protected. Open it in another app to unpack it." : "Tap a file to preview it, or open the archive in another app to unpack it.")")
                    .font(.footnote)
                    .foregroundStyle(t.textSecondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(12)
                    .background(Color(.secondarySystemGroupedBackground), in: .rect(cornerRadius: 14))
                    .listRowSeparator(.hidden)
                if !folder.isEmpty {
                    Button(folder, systemImage: "chevron.left") {
                        folder = folder.lastIndex(of: "/").map { String(folder[..<$0]) } ?? ""
                    }
                    .tint(.primary)
                    .accessibilityLabel("Back from \(folder)")
                }
                // By position: an archive may hold the same path twice.
                ForEach(Array((tree.children[folder] ?? []).enumerated()), id: \.offset) { row($0.element) }
            }
        }
        .id(folder)
        .listStyle(.plain)
        .overlay {
            if tree?.children.isEmpty == true { StatePage(symbol: "archivebox", title: "Empty archive", text: "This archive contains no files.") }
        }
        .safeAreaInset(edge: .bottom) {
            VStack(spacing: 10) {
                if let busy {
                    HStack(spacing: 10) {
                        ProgressView()
                        Text(busy).font(.footnote)
                    }
                    .padding()
                    .glassEffect()
                    .accessibilityElement(children: .combine)
                }
                PrimaryButton(title: "Open in another app", action: openElsewhere)
                // What the old app did and no frame draws.
                Button("Take out all to Beebeeb Drive") { takeOutAll() }
                    .font(.subheadline.weight(.semibold))
                    .disabled(!entries.contains { !$0.isFolder && readable($0) } || busy != nil)
            }
            .padding(.horizontal)
            .padding(.vertical, 8)
        }
        .task(id: entries) { tree = Tree(entries) }
        .quickLookPreview($opened)
        .errorAlert(failureTitle, $failure)
    }

    @ViewBuilder private func row(_ entry: ArchiveEntry) -> some View {
        if entry.isFolder {
            let count = tree?.children[entry.path]?.count ?? 0
            Button { folder = entry.path } label: {
                PlaceRow(entry.name, symbol: "folder.fill", subtitle: "\(count) \(count == 1 ? "item" : "items")")
            }
            .tint(.primary)
            .accessibilityLabel("\(entry.name), folder, \(count) \(count == 1 ? "item" : "items")")
        } else {
            let type = UTType(filenameExtension: (entry.name as NSString).pathExtension)
            Button { open(entry) } label: {
                PlaceRow(entry.name, symbol: type?.conforms(to: .image) == true ? "photo" : "doc.text.fill",
                         subtitle: entry.refused ?? [entry.size.formatted(.byteCount(style: .file)), entry.modified?.dayText].compactMap { $0 }.joined(separator: " · "))
            }
            .tint(.primary)
            .disabled(busy != nil || !readable(entry))
            .swipeActions { if readable(entry) { saveButton(entry) } }
            .contextMenu { if readable(entry) { saveButton(entry) } }
        }
    }

    private func readable(_ entry: ArchiveEntry) -> Bool { !entry.encrypted && entry.refused == nil }

    private func saveButton(_ entry: ArchiveEntry) -> some View {
        Button("Save to Beebeeb Drive", systemImage: "square.and.arrow.down") { save(entry) }
    }

    private func open(_ entry: ArchiveEntry) {
        work("Opening \(entry.name)", failing: "Could not open") { opened = try await services.preview.openEntry(entry, from: item.id) }
    }

    private func save(_ entry: ArchiveEntry) {
        pick("Save to") { place in
            work("Saving \(entry.name)", failing: "Could not save", anywhere: true) {
                try await services.preview.extract(entry, from: item.id, to: place.id, trail: place.trail)
                router.toast("Saved \(entry.name)")
            }
        }
    }

    private func takeOutAll() {
        pick("Take out all to") { place in
            work("Taking out files", failing: "Could not take out all files", anywhere: true) {
                try await services.preview.extractAll(from: item.id, to: place.id, trail: place.trail)
                let left = entries.filter { !$0.isFolder && !readable($0) }.count
                router.toast(left == 0 ? "Took out the files" : "Took out the files. \(left) left out.")
            }
        }
    }

    private func pick(_ title: String, then: @escaping @MainActor (FolderPick) -> Void) {
        guard busy == nil, !picking else { return }
        picking = true
        Task {
            let chosen = await router.pickFolder(title)
            picking = false
            if let chosen { then(chosen) }
        }
    }

    /// `anywhere`: it goes on when the person leaves, so a failure shows on whatever screen is there then.
    private func work(_ label: String, failing title: String, anywhere: Bool = false, _ run: @escaping @MainActor () async throws -> Void) {
        guard busy == nil else { return }
        busy = label
        Task {
            do { try await run() } catch where anywhere {
                // A lock stops it too: said after the unlock, not under the lock screen.
                while services.session.state == .locked { try? await Task.sleep(for: .milliseconds(500)) }
                if services.session.state != .signedOut { router.fail(error, "\(title).") }
            } catch {
                failureTitle = title
                failure = error.words
            }
            busy = nil
        }
    }
}

private struct Tree {
    /// What each folder holds, "" for the top: folders first, then files, by name.
    var children: [String: [ArchiveEntry]] = [:]
    var files = 0
    var bytes: Int64 = 0
    let encrypted: Bool

    /// An archive need not list its folders, so they come from the paths too.
    init(_ entries: [ArchiveEntry]) {
        encrypted = entries.contains(where: \.encrypted)
        var seen: Set<String> = []
        for entry in entries {
            let parts = entry.path.split(separator: "/").map(String.init)
            var parent = ""
            for (index, name) in parts.enumerated() {
                let path = parent.isEmpty ? name : "\(parent)/\(name)"
                if index < parts.count - 1 || entry.isFolder {
                    if seen.insert(path).inserted {
                        children[parent, default: []].append(ArchiveEntry(path: path, name: name, isFolder: true, size: 0))
                    }
                } else {
                    children[parent, default: []].append(entry)
                    files += 1
                    // The archive says these sizes itself: a damaged one can claim more than fits in the sum.
                    bytes += min(entry.size, .max - bytes)
                }
                parent = path
            }
        }
        children = children.mapValues { list in
            list.sorted { $0.isFolder != $1.isFolder ? $0.isFolder : $0.name.localizedStandardCompare($1.name) == .orderedAscending }
        }
    }

    var unpacked: String {
        "\(files) \(files == 1 ? "file" : "files"), \(bytes.formatted(.byteCount(style: .file))) unpacked."
    }
}
