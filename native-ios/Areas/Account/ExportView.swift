import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

struct ExportView: View {
    @Environment(\.services) private var services
    @State private var state: ExportState?
    @State private var file: URL?
    @State private var busy = false
    @State private var error: String?
    @State private var attempt = 0

    var body: some View {
        List {
            Section {
                switch state?.phase {
                case nil:
                    if error == nil { ProgressView().frame(maxWidth: .infinity) } else { Button("Try again") { attempt += 1 } }
                case .building:
                    ProgressCard("Download my data", value: nil, state: "Building your export...") {}
                case .ready:
                    Label("Your export is ready", systemImage: "checkmark.circle")
                    if let files = state?.files { LabeledContent("Files listed", value: files.formatted()) }
                    if let expires = state?.expires {
                        LabeledContent("Available until", value: "\(expires.dayText) at \(expires.clockTime)")
                    }
                    if let file {
                        ShareLink(item: file) { Label("Save or share", systemImage: "square.and.arrow.up") }
                    } else {
                        Button("Download", systemImage: "icloud.and.arrow.down") { download() }.disabled(busy)
                    }
                    if busy { ProgressView("Downloading your export...") }
                case .failed:
                    Label("Export failed", systemImage: "exclamationmark.triangle")
                    Button("Try again") { request() }.disabled(busy)
                case .limited:
                    Text("You already requested an export in the last 24 hours. Try again later.")
                case .some(.none):
                    Button("Request export", systemImage: "doc.zipper") { request() }.disabled(busy)
                }
            } footer: {
                VStack(alignment: .leading) {
                    Text("A ZIP with your account data, file details, links you made, your plan, activity and settings. Stored files are not in it. One export per day.")
                    ErrorLine(text: error)
                }
            }
        }
        .navigationTitle("Your data")
        .task(id: attempt) { await watch() }
    }

    /// Reads the state, and keeps reading while the export is being built. Leaving the screen stops it.
    private func watch() async {
        error = nil
        while !Task.isCancelled {
            do {
                state = try await services.account.export.state()
                error = nil
            } catch {
                if !Task.isCancelled { self.error = error.words }
            }
            // Only a running build is asked again; one missed answer does not end the waiting.
            guard state?.phase == .building else { return }
            try? await Task.sleep(for: .seconds(5))
        }
    }

    private func request() {
        busy = true
        error = nil
        file = nil
        Task {
            do {
                try await services.account.export.request()
                attempt += 1
            } catch { self.error = error.words }
            busy = false
        }
    }

    private func download() {
        busy = true
        error = nil
        Task {
            do { file = try await services.account.export.open() } catch { self.error = error.words }
            busy = false
        }
    }
}
