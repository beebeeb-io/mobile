import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Can't sync (0428): each item with its reason.
struct SyncProblemsScreen: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize

    @State private var problems: [SyncProblem]?
    @State private var failed: DriveError?
    @State private var version = 0
    @State private var busy = false

    var body: some View {
        Group {
            if let problems {
                if problems.isEmpty {
                    StatePage(symbol: "checkmark.circle", title: "Everything is up to date", text: "")
                } else {
                    content(problems)
                }
            } else if let failed {
                failurePage(failed) { self.failed = nil; version += 1 }
            } else {
                SkeletonList()
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(t.bg)
        .navigationTitle("Can't sync")
        .toolbarTitleDisplayMode(.inline)
        .toolbarVisibility(.hidden, for: .tabBar)
        .task(id: version) { await load() }
        .task {
            for await _ in services.files.changes { version += 1 }
        }
        // The Two versions card has closed: what was chosen there is gone from the list.
        .onChange(of: router.presented.count) { old, new in
            if new < old { version += 1 }
        }
        .refreshable { await load(pulled: true) }
    }

    private func content(_ problems: [SyncProblem]) -> some View {
        List {
            Section {
                ForEach(problems) { row($0) }
            } header: {
                Text("These didn't sync. Everything else is up to date.")
                    .font(.subheadline).foregroundStyle(t.textSecondary).textCase(nil)
            }
            Section {
                PrimaryButton(title: "Try all again", busy: busy) { retry(nil) }
                    .disabled(busy)
                    .listRowInsets(EdgeInsets())
                    .listRowBackground(Color.clear)
            }
        }
        .bbList(t)
    }

    private func row(_ problem: SyncProblem) -> some View {
        let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: Space.sm))
            : AnyLayout(HStackLayout(spacing: Space.md))
        let what = HStack(spacing: Space.md) {
            FileIcon(problem.kind)
            VStack(alignment: .leading, spacing: 2) {
                Text(problem.name).lineLimit(typeSize.isAccessibilitySize ? nil : 1).truncationMode(.middle)
                Text(problem.reason).font(.footnote).foregroundStyle(t.textSecondary)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
        return layout {
            if problem.conflict != nil {
                // Not while a retry runs: a choice made then would be dropped.
                Button { router.present(.conflict(problem.id)) } label: { what }.buttonStyle(.plain).disabled(busy)
                    .accessibilityHint("Shows the two versions")
            } else {
                what
            }
            Button { retry(problem.id) } label: { Text("Try again").font(.subheadline.weight(.medium)) }
                .buttonStyle(.glass).disabled(busy)
                .accessibilityLabel("Try \(problem.name) again")
        }
    }

    /// `pulled`: the person asked for this read, so a failure is told even with a list on screen.
    private func load(pulled: Bool = false) async {
        do {
            let found = try await services.files.syncProblems()
            // A read that a newer one has taken over says nothing.
            if !Task.isCancelled { (problems, failed) = (found, nil) }
        } catch {
            if Task.isCancelled { return }
            if problems == nil { failed = driveError(error) } else if pulled { router.fail(error) }
        }
    }

    private func retry(_ id: String?) {
        guard !busy else { return }
        busy = true
        Task {
            do { try await services.files.retrySync(id) } catch { router.fail(error, "Couldn't sync.") }
            busy = false
            version += 1
        }
    }
}
