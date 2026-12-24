import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

extension FolderRole {
    var title: String {
        switch self {
        case .view: "Can view"
        case .add: "Can add"
        case .edit: "Can edit"
        }
    }
}

/// What is shared with people: a folder, or a file.
struct SharedThing: Hashable {
    var id: FileID
    var name: String
    var isFolder: Bool
    var item: FileItem?

    init(_ item: FileItem) {
        (id, name, isFolder, self.item) = (item.id, item.name, item.isFolder, item)
    }
    init(id: FileID, name: String, isFolder: Bool) {
        (self.id, self.name, self.isFolder) = (id, name, isFolder)
    }
}

extension ShareMember {
    var shownName: String { name.flatMap { $0.isEmpty ? nil : $0 } ?? email }
    var firstName: String { name?.split(separator: " ").first.map(String.init) ?? email }
}

/// Tile, name and one line under it, in the shape of the Kit's file row, for what is not a `FileItem` of this account.
struct ShareRow: View {
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    let kind: FileKind
    let name: String
    let line: String

    var body: some View {
        HStack(spacing: Space.md) {
            FileIcon(kind)
            VStack(alignment: .leading, spacing: 2) {
                Text(name).foregroundStyle(t.text).lineLimit(typeSize.isAccessibilitySize ? nil : 1).truncationMode(.middle)
                Text(line).font(.footnote).foregroundStyle(t.textSecondary)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.vertical, 2)
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }
}

extension View {
    /// "Jonas's key has changed" (0515). Nothing is shared until one of the first two is chosen.
    func keyWarningAlert(_ warning: Binding<KeyWarning?>, name: String, go: String = "Share anyway",
                         compare: @escaping @MainActor (KeyWarning) -> Void,
                         anyway: @escaping @MainActor (KeyWarning) -> Void) -> some View {
        alert("\(name)'s key has changed", isPresented: Binding(get: { warning.wrappedValue != nil }, set: { if !$0 { warning.wrappedValue = nil } }),
              presenting: warning.wrappedValue) { found in
            Button("Compare safety numbers") { compare(found) }.keyboardShortcut(.defaultAction)
            Button(go) { anyway(found) }
            Button("Cancel", role: .cancel) {}
        } message: { _ in
            Text("\(name) may have set up a new account, or someone may be trying to read what you share. Nothing new goes to \(name) until you choose.")
        }
    }

    /// A folder was shared without some of what is in it. `done` runs once that is read.
    func leftOutAlert(_ count: Binding<Int?>, done: @escaping @MainActor () -> Void) -> some View {
        alert("Not everything was shared", isPresented: Binding(get: { count.wrappedValue != nil }, set: { if !$0 { count.wrappedValue = nil } }),
              presenting: count.wrappedValue) { _ in
            Button("OK", role: .cancel, action: done)
        } message: { left in
            Text(left == 1 ? "1 item was left out: it isn't shown on this iPhone yet, or someone else sent it in."
                : "\(left) items were left out: they aren't shown on this iPhone yet, or someone else sent them in.")
        }
    }

    /// The question before a person is removed (0512b).
    func removeAccessAlert(_ shown: Binding<Bool>, name: String, thing: SharedThing, remove: @escaping @MainActor () -> Void) -> some View {
        alert("Remove \(name)'s access?", isPresented: shown) {
            Button("Remove access", role: .destructive, action: remove)
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("\(name) can't open anything new in \(thing.name), and the shared \(thing.isFolder ? "folder" : "file") leaves their list. Copies they already saved stay with them.")
        }
    }
}
