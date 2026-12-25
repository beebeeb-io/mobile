import BeebeebUIKit
import DriveCore
import SwiftUI

/// Walks the folders and picks one (0409). Present it as a sheet; it calls `onPick` and does not close itself.
public struct FolderPicker: View {
    let title: String
    private let verb: String
    private let moving: Set<FileID>
    private let from: FileItem?
    private let onPick: @MainActor (FolderPick?, String) -> Void
    @State private var path: [FileItem] = []

    /// nil = cancelled.
    public init(_ title: String, onPick: @escaping @MainActor (FolderPick?) -> Void) {
        self.init(title: title, verb: "Choose", moving: [], from: nil) { pick, _ in onPick(pick) }
    }

    /// For a move: the moved folders are not listed, and where `from` already is cannot be chosen. `verb` leads the
    /// button ("Move to"); `onPick` also gets the chosen folder's name, and nil when cancelled.
    public init(title: String, verb: String, moving: [FileID], from: FileItem?, onPick: @escaping @MainActor (FolderPick?, String) -> Void) {
        self.title = title; self.verb = verb; self.moving = Set(moving); self.from = from; self.onPick = onPick
    }

    public var body: some View {
        NavigationStack(path: $path) {
            level(nil, "Files")
                .navigationDestination(for: FileItem.self) { level($0.id, $0.name) }
        }
        .presentationDragIndicator(.visible)
    }

    private func level(_ folder: FileID?, _ name: String) -> some View {
        let here = from != nil && from?.parent == folder
        return FolderLevel(folder: folder, name: name, trail: path.map(\.id), hidden: moving) { path.append($0) }
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { onPick(nil, "") } } }
            .safeAreaInset(edge: .bottom) {
                VStack(spacing: Space.sm) {
                    if here { Text("Already in \(name).").font(.footnote).foregroundStyle(.secondary) }
                    PrimaryButton(title: "\(verb) \(name)") { onPick(FolderPick(id: folder, trail: path.map(\.id)), name) }.disabled(here)
                }
                .padding(16)
            }
    }
}

private struct FolderLevel: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    let folder: FileID?
    let name: String
    /// The folders tapped on the way here, this one last.
    let trail: [FileID]
    let hidden: Set<FileID>
    let into: @MainActor (FileItem) -> Void
    @State private var folders: [FileItem] = []
    @State private var next: String?
    @State private var ended = false
    @State private var failed: String?
    @State private var naming = false

    var body: some View {
        List {
            Section {
                ForEach(folders) { item in
                    // No chevron: the frame's rows are the folder alone.
                    Button { into(item) } label: {
                        FileRow(item, subtitle: item.itemCount.map { $0 == 1 ? "1 item" : "\($0.formatted()) items" })
                    }
                    .buttonStyle(.plain)
                    .listRowInsets(.fileRow)
                }
                if let failed {
                    ErrorLine(text: failed)
                    Button("Try again") { self.failed = nil }
                } else if !ended {
                    // Pages until the folders are read; files add no rows.
                    ProgressView().frame(maxWidth: .infinity).id(next).task { await load() }
                } else {
                    Button("New folder") { naming = true }.frame(maxWidth: .infinity).foregroundStyle(t.textSecondary)
                        .listRowSeparator(.hidden)
                }
            } header: {
                Text(name).font(.footnote).foregroundStyle(t.textSecondary).textCase(nil)
            }
        }
        .fileList(t)
        .sheet(isPresented: $naming) {
            NameCard("New folder", action: "Create", name: "Untitled folder", in: folder,
                     note: "Goes into \(name). The name is encrypted too.") { new in
                let made = try await services.files.newFolder(new, in: folder, trail: trail)
                folders.append(made)
                into(made)
            }
        }
    }

    private func load() async {
        do {
            let page = try await services.files.unlocking(folder) {
                try await services.files.children(of: folder, sort: .name, after: next)
            }
            guard !Task.isCancelled else { return }
            // A service's folder takes nothing.
            folders += page.items.filter { $0.isFolder && !$0.readOnly && !hidden.contains($0.id) }
            next = page.next
            // Folders come first, so the first file ends the reading, however many files follow.
            ended = page.next == nil || page.items.contains { !$0.isFolder }
        } catch {
            if !Task.isCancelled { failed = error.words ?? "Could not load" }
        }
    }
}
