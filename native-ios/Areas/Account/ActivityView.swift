import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Sign-in activity (A77 to A79): the account's one security-logging switch and what it recorded.
struct ActivityView: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    /// nil while loading, or when it could not be loaded.
    @State private var tracking: Bool?
    @State private var events: [AccountEvent] = []
    @State private var next: String?
    @State private var loaded = false
    @State private var confirmOff = false
    @State private var changingPassword = false
    @State private var busy = false
    @State private var error: String?

    var body: some View {
        List {
            Section {
                if let tracking {
                    Toggle(isOn: Binding(get: { tracking }, set: { on in
                        if on { set(true) } else { confirmOff = true }
                    })) { SettingsRow("Record sign-in activity", symbol: "waveform.path.ecg", leads: nil) }
                    .inkSwitch()
                    // What the text below promises about turning it off is not true yet on the server of the first build.
                    .disabled(busy || FirstBuild.on && tracking)
                    .confirmationDialog("Turn off security logging?", isPresented: $confirmOff, titleVisibility: .visible) {
                        Button("Turn off", role: .destructive) { set(false) }
                        Button("Cancel", role: .cancel) {}
                    } message: {
                        Text("You may not notice if someone else gets into your account. Nothing new is recorded, and what was recorded is deleted within 30 days. This can't be undone.")
                    }
                } else if error == nil {
                    ProgressView().frame(maxWidth: .infinity)
                } else {
                    Button("Try again") { Task { await load() } }
                }
            } header: {
                Text("Sign-ins, security changes and what was done with your files. File names stay encrypted. This page shows the sign-ins and security changes.").textCase(nil)
            } footer: {
                VStack(alignment: .leading) {
                    if tracking == true {
                        Text("Keeps the country of each sign-in and security change, so you can see if someone else got in.")
                        if FirstBuild.on { Text("You can't turn this off in this test version. In the web app you can.") }
                    } else if tracking == false {
                        Text(FirstBuild.on ? "Off, so we can't notice unusual downloads." : "Off: nothing new is recorded, so we can't notice unusual downloads.")
                    }
                    ErrorLine(text: error)
                }
            }
            if tracking == false {
                StatePage(symbol: "waveform.path.ecg", title: "Security logging is off",
                          text: FirstBuild.on ? "" : "Nothing new is recorded. What was recorded is deleted within 30 days.")
                    .listRowBackground(Color.clear)
            } else if tracking == true {
                ForEach(periods, id: \.name) { period in
                    Section {
                        ForEach(period.events) { row($0) }
                    } header: {
                        SectionHead(period.name)
                    }
                }
                if next != nil {
                    ProgressView().frame(maxWidth: .infinity).listRowBackground(Color.clear)
                        .task(id: next) { await more() }
                }
                if loaded && events.isEmpty {
                    Text("Nothing recorded yet").foregroundStyle(.secondary)
                }
                Section {
                } footer: {
                    Text("Device names are what each device reports. Something you don't recognise? [Change your password](account:password) and check [Devices and sessions](account:devices).")
                        .environment(\.openURL, OpenURLAction { url in
                            if url.absoluteString == "account:password" { changingPassword = true } else { router.push(.devices) }
                            return .handled
                        })
                }
            }
        }
        .navigationTitle("Sign-in activity")
        .navigationBarTitleDisplayMode(.large)
        .navigationDestination(isPresented: $changingPassword) { PasswordView() }
        .refreshable { await load() }
        .task { if !loaded { await load() } }
    }

    private func row(_ event: AccountEvent) -> some View {
        let today = Calendar.current.isDateInToday(event.at)
        let country = event.country.map { Locale(identifier: "en_GB").localizedString(forRegionCode: $0) ?? $0 }
        let detail = [today ? event.at.clockTime : event.at.dayText, country, event.device].compactMap { $0 }.joined(separator: " · ")
        return HStack(spacing: Space.md) {
            Image(systemName: symbol(event.type)).font(.footnote.weight(.semibold)).foregroundStyle(t.textTertiary)
                .frame(minWidth: 28)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(event.what)
                Text(detail).font(.footnote.monospaced()).foregroundStyle(t.textSecondary)
            }
        }
        .accessibilityElement(children: .combine)
    }

    /// By the server's name for the event.
    private func symbol(_ type: String) -> String {
        if type.contains("passkey") { "person.badge.key" }
        else if type.contains("password") || type.contains("2fa") { "lock" }
        else if type.contains("device") || type.contains("session") || type.contains("login") { "laptopcomputer" }
        else if type.hasPrefix("account.") { "person" }
        else { "waveform.path.ecg" }
    }

    /// Today, then this month and last month by name, then everything older.
    private var periods: [(name: String, events: [AccountEvent])] {
        let calendar = Calendar.current
        let lastMonth = calendar.date(byAdding: .month, value: -1, to: .now)
            .flatMap { calendar.dateInterval(of: .month, for: $0)?.start } ?? .now
        var all: [(name: String, events: [AccountEvent])] = []
        for event in events {
            let name = calendar.isDateInToday(event.at) ? "Today"
                : event.at >= lastMonth ? event.at.formatted(Date.FormatStyle(locale: Locale(identifier: "en_GB")).month(.wide))
                : "Earlier"
            if all.last?.name == name { all[all.count - 1].events.append(event) } else { all.append((name, [event])) }
        }
        return all
    }

    private func load() async {
        error = nil
        do {
            let on = try await services.account.tracking()
            tracking = on
            if on {
                let page = try await services.account.activity(after: nil)
                events = page.items
                next = page.next
            }
            loaded = true
        } catch {
            if !Task.isCancelled { self.error = error.words }
        }
    }

    private func more() async {
        guard let after = next else { return }
        do {
            let page = try await services.account.activity(after: after)
            // The list may have been read again meanwhile.
            guard next == after else { return }
            events += page.items
            next = page.next
        } catch {
            if !Task.isCancelled {
                self.error = error.words
                next = nil
            }
        }
    }

    /// Turning the log off erases it, so that asks who you are first.
    private func set(_ on: Bool) {
        busy = true
        error = nil
        Task {
            do {
                var proven = on
                if !on { proven = try await services.session.stepUp("Turn off security logging") }
                if proven {
                    try await services.account.setTracking(on)
                    // A new log starts empty; what was recorded before is gone.
                    events = []
                    next = nil
                    await load()
                }
            } catch { self.error = error.words }
            busy = false
        }
    }
}
