import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Speed test (0790 to 0790h).
struct SpeedTestView: View {
    private static let steps: [(phase: SpeedResult.Phase, name: String)] = [
        (.connecting, "Connecting to Beebeeb"), (.latency, "Latency"), (.download, "Download"),
        (.upload, "Upload"), (.encryption, "On-device encryption")]

    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @State private var now: SpeedResult?
    @State private var values: [SpeedResult.Phase: Double] = [:]
    @State private var pings = 0
    @State private var failed: String?
    @State private var run: Task<Void, Never>?
    @State private var running = false
    /// The last finished test on this iPhone.
    @State private var last: SpeedSummary?

    private var done: Bool { now?.phase == .done }
    private var phase: SpeedResult.Phase { now?.phase ?? .connecting }

    var body: some View {
        List {
            top
            if running, phase == .latency { pingSection }
            if running, phase == .encryption { encryptionSection }
            results
            if running || done { stepSection }
            if done { connectionSection }
            buttons
            if !running, !done {
                if let last { lastSection(last) }
                Section {
                    scope("API route", "Round trip to the active Beebeeb region")
                    scope("Transfer", "Download and upload sample payloads")
                    scope("Local crypto", "Encrypt and decrypt on this device")
                } header: {
                    SectionHead("What it tests")
                }
            }
        }
        .bbList(t)
        .listSectionSpacing(.compact)
        .navigationTitle("Speed test")
        .navigationBarTitleDisplayMode(.inline)
        .task { last = try? await services.settings.lastSpeedTest() }
        .onDisappear { run?.cancel() }
    }

    // MARK: Cards

    @ViewBuilder private var top: some View {
        Section {
            VStack(alignment: .leading, spacing: Space.sm) {
                Text(title).font(.footnote).foregroundStyle(t.textSecondary)
                Text(headline).font(.largeTitle.bold()).monospacedDigit()
                Text(caption).font(.subheadline).foregroundStyle(t.textSecondary)
                HStack(spacing: Space.md) {
                    ProgressView(value: done ? 1 : running ? min(max(now?.progress ?? 0, 0), 1) : 0).tint(t.text)
                        .accessibilityLabel(barWord)
                    Text(barWord).font(.footnote).foregroundStyle(t.textSecondary).accessibilityHidden(true)
                }
            }
            .padding(.vertical, Space.xs)
            .accessibilityElement(children: .combine)
        }
        if let failed, !running {
            Section {
                Text("\(Text(failed).bold()) Nothing was saved. Check the connection and run it again.")
                    .font(.footnote).foregroundStyle(t.textSecondary)
            }
        }
    }

    private var pingSection: some View {
        Section {
            HStack {
                ForEach(0..<5, id: \.self) { i in
                    Circle().fill(i < pings ? t.text : t.badge).frame(width: 10, height: 10).frame(maxWidth: .infinity)
                }
            }
            .accessibilityElement()
            .accessibilityLabel("\(min(pings, 5)) of 5 pings done")
        } header: {
            SectionHead("Pings")
        }
    }

    /// Amber: it is the encryption.
    private var encryptionSection: some View {
        Section {
            VStack(alignment: .leading, spacing: Space.sm) {
                Text(now?.detail ?? "Benchmarking encryption...")
                ProgressView(value: min(max(now?.progress ?? 0, 0), 1)).tint(t.accent)
            }
            .accessibilityElement(children: .combine)
        } header: {
            SectionHead("On-device encryption")
        }
    }

    private var results: some View {
        Section {
            metric("Latency", .latency)
            metric("Download", .download)
            metric("Upload", .upload)
            metric("Encryption on this iPhone", .encryption)
        } header: {
            SectionHead("Results")
        } footer: {
            VStack(alignment: .leading, spacing: Space.xs) {
                if done, values[.upload] == nil, services.system.onMobileData {
                    Text("Upload skipped on cellular. Run full test to include it.")
                }
                Text("Network speed is shown in Mbps, like most speed tests. Crypto is shown in MB/s because it measures local file throughput. 1 MB/s is about 8 Mbps.")
            }
            .sectionText()
        }
    }

    private var stepSection: some View {
        let current = done ? Self.steps.count : Self.steps.firstIndex { $0.phase == phase } ?? 0
        return Section {
            ForEach(Self.steps.indices, id: \.self) { i in
                HStack(spacing: Space.md) {
                    Group {
                        if i < current { Image(systemName: "checkmark") } else { Text("\(i + 1)") }
                    }
                    .font(.footnote.weight(.semibold))
                    .frame(minWidth: 24, minHeight: 24)
                    .background(t.badge, in: Circle())
                    Text(Self.steps[i].name).fontWeight(i == current ? .semibold : .regular)
                }
                .listRowSeparator(.hidden)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("Step \(i + 1), \(Self.steps[i].name), \(i < current ? "done" : i == current ? "running" : "waiting")")
            }
        } header: {
            SectionHead("Steps")
        }
    }

    private var connectionSection: some View {
        Section {
            LabeledContent("Server", value: "Europe")
            if let last {
                LabeledContent("Latency", value: "\(whole(last.latency)) ms (\(whole(last.latencyMin))-\(whole(last.latencyMax)))")
                LabeledContent("Jitter", value: "\(whole(last.jitter)) ms")
            }
        } header: {
            SectionHead("Connection")
        } footer: {
            if let last { Text("Tested \(when(last)).").sectionText() }
        }
    }

    private func lastSection(_ last: SpeedSummary) -> some View {
        Section {
            LabeledContent("Download", value: mbps(last.download))
            LabeledContent("Upload", value: last.upload.map(mbps) ?? "Skipped")
        } header: {
            SectionHead("Last speed test")
        } footer: {
            Text("Tested \(when(last)).").sectionText()
        }
    }

    private var buttons: some View {
        Section {
            VStack(spacing: Space.md) {
                PrimaryButton(title: running ? "Testing..." : done ? "Test again" : "Run test") { start(includeUpload: false) }
                    .disabled(running)
                    .accessibilityLabel(running ? "Testing" : done ? "Test again" : "Run speed test")
                if !running, services.system.onMobileData {
                    Button("Run full test including upload") { start(includeUpload: true) }.buttonStyle(.borderless)
                }
            }
            .listRowInsets(EdgeInsets())
            .listRowBackground(Color.clear)
        }
    }

    private func scope(_ title: String, _ detail: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title)
            Text(detail).font(.footnote).foregroundStyle(t.textSecondary)
        }
        .accessibilityElement(children: .combine)
    }

    private func metric(_ title: String, _ phase: SpeedResult.Phase) -> some View {
        // The encryption step comes after the upload: none by then means it was left out.
        let skipped = phase == .upload && (done || running && self.phase == .encryption)
        return LabeledContent(title, value: values[phase].map { text($0, phase) } ?? (skipped ? "Skipped" : "--"))
            .monospacedDigit()
            .accessibilityElement(children: .combine)
    }

    // MARK: Words

    private var title: String {
        guard running || done else { return "Ready to test" }
        return done ? "Result" : Self.steps.first { $0.phase == phase }?.name ?? ""
    }

    private var headline: String {
        guard running || done else { return "Ready" }
        // The result shows what the last step measured.
        if done { return values[.encryption].map { text($0, .encryption) } ?? "Done" }
        return values[phase].map { text($0, phase) } ?? "..."
    }

    private var caption: String {
        if done { return "Test complete" }
        if running { return now?.detail ?? "Benchmark running" }
        return failed == nil ? "Measures API latency, transfer speed, and local crypto throughput." : "Speed test failed"
    }

    private var barWord: String { done ? "Complete" : running ? "Running" : "Start" }

    private func whole(_ x: Double) -> String { x.formatted(.number.precision(.fractionLength(0))) }
    private func number(_ x: Double) -> String {
        x.formatted(.number.precision(.fractionLength(x >= 100 ? 0 : 1)))
    }
    /// From bytes per second.
    private func mbps(_ x: Double) -> String { "\(number(x * 8 / 1_000_000)) Mbps" }

    private func text(_ value: Double, _ phase: SpeedResult.Phase) -> String {
        switch phase {
        case .latency: "\(whole(value)) ms"
        case .encryption: "\(number(value / 1_000_000)) MB/s"
        default: mbps(value)
        }
    }

    private func when(_ last: SpeedSummary) -> String {
        let time = last.date.formatted(date: .omitted, time: .shortened)
        let day = Calendar.current.isDateInToday(last.date) ? "today" : "on \(last.date.formatted(.dateTime.day().month(.abbreviated)))"
        return "\(day) at \(time) on \(last.onWifi ? "Wi-Fi" : "mobile data")"
    }

    // MARK: Running

    private func start(includeUpload: Bool) {
        now = nil
        values = [:]
        pings = 0
        failed = nil
        running = true
        run = Task {
            defer { running = false }
            do {
                let results = includeUpload ? try await services.settings.speedTest(includeUpload: true)
                    : try await services.settings.speedTest()
                for await result in results {
                    if let why = result.error {
                        failed = why
                        break
                    }
                    now = result
                    if let value = result.value {
                        values[result.phase] = value
                        if result.phase == .latency { pings += 1 }
                    }
                }
                if !done && failed == nil && !Task.isCancelled { failed = "The test stopped before it finished." }
            } catch {
                if !Task.isCancelled { failed = error.words }
            }
            if done {
                last = (try? await services.settings.lastSpeedTest()) ?? nil
            } else {
                // Failed or left half way: ready again, with no half result.
                now = nil
                values = [:]
            }
        }
    }
}
