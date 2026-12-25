import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Two versions, choose one (0429): a new upload whose name is taken, or a file that changed in two places.
struct Conflicts: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    /// The one `SyncProblem` that was chosen; nil = whatever waits for an answer, new uploads first.
    var problem: String? = nil
    /// Changed in two places; nil until read.
    @State private var changed: [SyncProblem]?
    @State private var all = false
    /// The choice that is being carried out.
    @State private var running: ConflictChoice?
    @State private var error: String?

    private struct Card {
        let id: String
        let name: String
        let upload: Bool
        let mine: String?
        let theirs: String?
        /// The other device; nil when nothing says which.
        let device: String?
    }

    private var card: Card? {
        if problem == nil, let clash = services.transfers.conflicts.first {
            return Card(id: clash.id, name: clash.name, upload: true, mine: line(clash.newDate, clash.newSize),
                        theirs: line(clash.existingDate, clash.existingSize), device: clash.existingDevice)
        }
        guard let problem = changed?.first(where: { self.problem == nil || $0.id == self.problem }), let conflict = problem.conflict else { return nil }
        return Card(id: problem.id, name: problem.name, upload: false, mine: line(conflict.mine.date, conflict.mine.size),
                    theirs: line(conflict.theirs.date, conflict.theirs.size), device: conflict.theirs.device)
    }

    var body: some View {
        let card = card
        let clashes = services.transfers.conflicts.count
        Group {
            if let card {
                TwoVersions(name: card.name,
                            note: card.upload ? "A file with this name is already in this folder" : "Changed in two places at once",
                            mine: card.mine, theirs: card.theirs, device: card.device, busy: running, error: error,
                            all: card.upload && clashes > 1 ? (clashes, $all) : nil) { resolve(card, $0) }
            } else {
                ProgressView()
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .navigationTitle("Two versions")
            }
        }
        .task {
            // Nothing to read where it cannot be asked yet; the name clashes do not need it.
            await read()
        }
        .onChange(of: card == nil && changed != nil) { _, none in
            let top = router.presented.last?.route
            if none, top == .conflicts || problem.map({ top == .conflict($0) }) == true { router.dismiss() }
        }
    }

    private func read() async {
        changed = ((try? await services.files.syncProblems()) ?? []).filter { $0.conflict != nil }
    }

    private func line(_ date: Date?, _ size: Int64?) -> String? {
        let parts = [date?.listText, size?.formatted(.byteCount(style: .file))].compactMap { $0 }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }

    private func resolve(_ card: Card, _ choice: ConflictChoice) {
        let forAll = all && card.upload
        let count = forAll ? services.transfers.conflicts.count : 1
        running = choice
        error = nil
        Task {
            defer { running = nil }
            do {
                if card.upload {
                    try await services.transfers.resolve(card.id, choice, all: forAll)
                    if choice == .skip {
                        router.toast(count == 1 ? "Skipped 1 file that was already in this folder"
                                     : "Skipped \(count) files that were already in this folder")
                    }
                } else {
                    try await services.files.resolveSync(card.id, choice)
                    changed?.removeAll { $0.id == card.id }
                }
            } catch {
                self.error = error.words
                // The other version may be a newer one by now.
                if !card.upload { await read() }
            }
        }
    }
}
