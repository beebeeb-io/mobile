import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

struct FolderActivityScreen: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    let folder: FileID?

    var body: some View {
        PagedList { after in
            let page = try await services.sharing.activity(folder, after: after)
            return (page.items, page.next)
        } row: { event in
            VStack(alignment: .leading, spacing: Space.xs) {
                Text(text(event))
                // Set when the events are of all shared folders.
                if let name = event.folder { Label(name, systemImage: "folder").font(.footnote).foregroundStyle(t.textSecondary) }
                Text(event.last.formatted(date: .abbreviated, time: .shortened)).font(.footnote).foregroundStyle(t.textSecondary)
            }
            .accessibilityElement(children: .combine)
        } empty: {
            StatePage(symbol: "clock", title: "No activity yet.", text: "")
        }
        .navigationTitle("Activity").navigationBarTitleDisplayMode(.inline)
    }

    private func text(_ event: FolderEvent) -> String {
        let n = event.count
        let who = event.who.isEmpty ? "Someone" : event.who
        return switch event.kind {
        case .added: "\(n) \(n == 1 ? "file" : "files") added\(event.who.isEmpty ? "" : " via \(event.who)")"
        case .renamed: "\(n) \(n == 1 ? "item" : "items") renamed by \(who)"
        case .deleted: "\(n) \(n == 1 ? "item" : "items") deleted by \(who), restorable from Trash for 30 days"
        case .moved: "Items moved by \(who)"
        }
    }
}
