import BeebeebUIKit
import DriveKit
import SwiftUI

/// A list that loads page by page. A failed reload keeps what is already shown.
struct PagedList<Item: Identifiable, Row: View, Empty: View>: View {
    @Environment(\.theme) private var t
    /// Change it to load again from the start.
    var version = 0
    let fetch: @MainActor (String?) async throws -> (items: [Item], next: String?)
    @ViewBuilder let row: (Item) -> Row
    @ViewBuilder let empty: () -> Empty
    @State private var items: [Item]?
    @State private var next: String?
    @State private var error: String?
    @State private var moreError: String?
    /// Reads from the start, so an older answer never replaces a newer one.
    @State private var reads = 0
    /// The read from the start that ended last: the spinner row gets a new task after each.
    @State private var settled = 0

    var body: some View {
        // Not a Group: a task on one starts again each time the branch changes, so a failed load would repeat itself.
        ZStack {
            if let items {
                List {
                    if let error { ErrorLine(text: error).listRowSeparator(.hidden) }
                    ForEach(items) { row($0) }
                    if let next {
                        // After a failure the button only clears it: the spinner that comes back reads again.
                        MoreRow(cursor: next, failed: moreError) {
                            if moreError != nil { moreError = nil } else { await load(after: next) }
                        }
                        .id("\(settled) \(next)")
                    }
                }
                .fileList(t)
                .overlay { if items.isEmpty && next == nil && error == nil { empty() } }
                .refreshable { await load(after: nil) }
            } else if let error {
                StatePage(symbol: "exclamationmark.triangle", title: "Could not load", text: error,
                          action: ("Try again", { Task { await load(after: nil) } }))
            } else {
                SkeletonList(rows: 6)
            }
        }
        .task(id: version) { await load(after: nil) }
    }

    private func load(after: String?) async {
        if after == nil {
            reads += 1
            error = nil
            moreError = nil
        }
        let read = reads
        do {
            let page = try await fetch(after)
            // Not after a newer read, and no page twice.
            guard read == reads, after == nil || after == next else { return }
            items = after == nil ? page.items : (items ?? []) + page.items
            next = page.next
        } catch is CancellationError {
            return
        } catch {
            guard read == reads, !Task.isCancelled else { return }
            if after == nil { self.error = error.words } else { moreError = error.words }
        }
        if after == nil { settled = read }
    }
}
