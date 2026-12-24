import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Beebeeb inside Apple's Files app (0746).
struct FilesAppSettings: View {
    /// What turning it off would cost. `count` is nil when that could not be read.
    private struct Warning {
        let count: Int?
        let bytes: Int64
    }

    @Environment(\.services) private var services
    @Environment(\.scenePhase) private var phase
    @Environment(\.openURL) private var openURL
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @State private var status: FilesAppStatus?
    @State private var busy = false
    @State private var warning: Warning?

    var body: some View {
        let on = services.system.filesLocation, hidden = on && services.system.filesLocationOff
        List {
            Section {
                Toggle(isOn: Binding(get: { services.system.filesLocation }, set: set)) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Show Beebeeb Drive in Files").font(.body.weight(.semibold))
                        Text("Also in the file pickers of other apps").font(.footnote).foregroundStyle(t.textSecondary)
                    }
                }
                .inkSwitch()
                .disabled(busy)
            } footer: {
                Text("Anyone who can unlock this iPhone can open these files in the Files app. It follows your iPhone's lock, not Beebeeb Drive's app lock.")
                    .sectionText()
            }
            Section {
                LabeledContent("In Files", value: hidden ? "Off in the Files app" : on ? "On" : "Off")
                if on, !hidden, let status {
                    LabeledContent("Sync", value: status.syncing ? "Syncing" : status.problems.isEmpty ? "Up to date" : "Not up to date")
                    LabeledContent("Needs attention", value: status.problems.isEmpty ? "None" : status.problems.count.formatted())
                    ForEach(status.problems) { problem in
                        VStack(alignment: .leading, spacing: 2) {
                            Text(problem.name)
                            Text(problem.reason).font(.footnote).foregroundStyle(t.textSecondary)
                        }
                        .accessibilityElement(children: .combine)
                    }
                }
            } header: {
                SectionHead("Status")
            }
            Section {
                // The Files app's own link.
                Button { openURL(URL(string: "shareddocuments://")!) } label: {
                    Text("Open Files app").fontWeight(.semibold).frame(maxWidth: .infinity)
                }
                .tint(.primary)
            }
            Section {
                NumberedSteps(["Open the Files app", "Tap Browse, then \u{22EF} and Edit", "Turn on Beebeeb Drive, then tap Done"])
                    .listRowBackground(Color.clear)
            } header: {
                SectionHead("If you can't see it")
            }
        }
        .task(id: phase) { if phase == .active { await read() } }
        .alert("Turn off Beebeeb Drive in Files?", isPresented: Binding(get: { warning != nil }, set: { if !$0 { warning = nil } }),
               presenting: warning) { warning in
            Button("Turn off", role: warning.count == 0 ? nil : .destructive) { turn(false) }
            Button("Cancel", role: .cancel) {}
        } message: { warning in
            Text(message(warning))
        }
    }

    private func message(_ warning: Warning) -> String {
        if warning.count == 0 { return "Beebeeb Drive leaves the Files app and other apps' file pickers. Your files stay in Beebeeb Drive." }
        let what = warning.count.map { ": \($0 == 1 ? "1 file" : "\($0.formatted()) files"), \(warning.bytes.formatted(.byteCount(style: .file)))" } ?? ""
        return "Files made in the Files app that haven't uploaded yet are removed from this iPhone\(what). Everything already in Beebeeb Drive stays."
    }

    private func set(_ on: Bool) {
        guard !on else { return turn(true) }
        // What is waiting is read at the moment of asking, not from what the page showed earlier.
        router.attempt($busy) {
            let now = try? await services.system.filesStatus()
            warning = Warning(count: now?.waitingCount, bytes: now?.waitingBytes ?? 0)
        }
    }

    private func turn(_ on: Bool) {
        router.attempt($busy) {
            try await services.system.setFilesLocation(on)
            if on, !services.system.filesLocation { router.failed("Files integration is unavailable on this device") }
            await read()
        }
    }

    private func read() async {
        let now = try? await services.system.filesStatus()
        if !Task.isCancelled { status = now }
    }
}
