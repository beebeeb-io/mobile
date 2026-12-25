import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Couldn't back up (0741): what failed, why, and trying again.
struct BackupFailuresView: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(Router.self) private var router
    @ScaledMetric(relativeTo: .body) private var side: CGFloat = 40
    @State private var failures: [BackupInsights.Failure]?
    @State private var failed: String?
    /// The item being tried again, "" for all of them.
    @State private var trying: String?
    @State private var reads = 0

    var body: some View {
        Group {
            if let failures {
                if failures.isEmpty {
                    // Not "backed up": an item that is being tried again has only left this list.
                    StatePage(symbol: "checkmark.circle", title: "Nothing to try again", text: "")
                } else {
                    list(failures)
                }
            } else if let failed {
                StatePage(symbol: "exclamationmark.triangle", title: "Could not load", text: failed,
                          action: ("Try again", { self.failed = nil; Task { await read() } }))
            } else {
                SkeletonList()
            }
        }
        .navigationTitle("Couldn't back up")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .task { await read() }
        .onChange(of: services.backup.status.phase) { Task { await read() } }
        .onChange(of: services.backup.status.failed) { Task { await read() } }
    }

    private func list(_ failures: [BackupInsights.Failure]) -> some View {
        List {
            Section {
                ForEach(failures) { row($0) }
            } header: {
                Text("Beebeeb Drive stopped trying these after several tries." + (services.backup.restIsBackedUp ? " Everything else is backed up." : ""))
                    .font(.subheadline).textCase(nil).sectionText()
            }
            Section {
                PrimaryButton(title: "Try all again", busy: trying == "") {
                    retry("") { try await services.backup.retryFailed() }
                }
                .disabled(trying != nil)
                .listRowInsets(EdgeInsets())
                .listRowBackground(Color.clear)
            }
        }
        .bbList(t)
        .refreshable { await read() }
    }

    private func row(_ failure: BackupInsights.Failure) -> some View {
        let large = typeSize.isAccessibilitySize
        let layout = large ? AnyLayout(VStackLayout(alignment: .leading, spacing: Space.sm)) : AnyLayout(HStackLayout(spacing: Space.md))
        let video = ["mov", "mp4", "m4v"].contains((failure.name as NSString).pathExtension.lowercased())
        return layout {
            HStack(spacing: Space.md) {
                Image(systemName: video ? "film" : "photo").foregroundStyle(t.textSecondary)
                    .frame(width: side, height: side)
                    .background(t.tile, in: RoundedRectangle(cornerRadius: side / 4, style: .continuous))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text(failure.name).lineLimit(large ? nil : 1).truncationMode(.middle)
                    Text(failure.reason).font(.footnote).foregroundStyle(t.textSecondary)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .accessibilityElement(children: .combine)
            Button("Try again") { retry(failure.id) { try await services.backup.retry(failure.id) } }
                .buttonStyle(.glass)
                .disabled(trying != nil)
                .accessibilityLabel("Try \(failure.name) again")
        }
    }

    /// Only the newest read is shown.
    private func read() async {
        reads += 1
        let mine = reads
        do {
            let new = try await services.backup.insights().failures
            if mine == reads { failures = new }
        } catch {
            if mine == reads, failures == nil, !Task.isCancelled { failed = error.words ?? "" }
        }
    }

    private func retry(_ what: String, _ work: @escaping @MainActor () async throws -> Void) {
        guard trying == nil else { return }
        trying = what
        Task {
            do { try await work() } catch { router.fail(error, "Couldn't try again.") }
            // Also after an error: the item may be queued already and only wait for Wi-Fi.
            await read()
            trying = nil
        }
    }
}
