import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Mail Backup as the iPhone sees it (0740, 0740b) and turning it off (0743, 0743b). A Mac runs it.
struct MailBackupView: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    @ScaledMetric(relativeTo: .title) private var side: CGFloat = 72
    /// `value` nil = this account never had Mail Backup.
    @State private var mail: (read: Bool, value: MailBackup?) = (false, nil)
    @State private var failed: String?
    @State private var turningOff = false
    /// The second question, with what it is about.
    @State private var files: MailBackup?
    @State private var busy = false
    @State private var browsing = false
    /// Reads started: an older answer never replaces a newer one.
    @State private var reads = 0

    var body: some View {
        Group {
            if mail.read {
                page(mail.value)
            } else if let failed {
                StatePage(symbol: "exclamationmark.triangle", title: "Could not load", text: failed,
                          action: ("Try again", { self.failed = nil; Task { await read() } }))
            } else {
                SkeletonList()
            }
        }
        .navigationTitle("Mail Backup")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .navigationDestination(isPresented: $browsing) {
            if let folder = mail.value?.folder {
                BackupFolderView(folder: folder, title: "beebeeb Mail Backup", mail: true, toSettings: { browsing = false })
            }
        }
        .task { await read() }
        .alert("Turn off Mail Backup?", isPresented: $turningOff) {
            Button("Turn off", role: .destructive) { turnOff() }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Your mail stops being backed up. Next, you choose whether to move its files to Trash. If you keep them, the folder stays read-only until you turn it on again.")
        }
        .alert("Keep Mail Backup's files?", isPresented: Binding(get: { files != nil }, set: { if !$0 { files = nil } }), presenting: files) { mail in
            Button("Keep them") {}.keyboardShortcut(.defaultAction)
            Button("Move to Trash", role: .destructive) { trashFiles(mail) }
        } message: { mail in
            Text("\(bytes(mail.bytes)) of archived mail. Keep them read-only in Backups, or move them to Trash, where they're deleted for good after 30 days.")
        }
    }

    private func page(_ mail: MailBackup?) -> some View {
        let on = mail?.on == true
        return List {
            Section {
                VStack(spacing: Space.sm) {
                    Image(systemName: "envelope").font(.largeTitle).foregroundStyle(t.textTertiary)
                        .frame(width: side, height: side)
                        .background(Color.solid(light: 0xE3E3E8, dark: 0x1C1C1E),
                                    in: RoundedRectangle(cornerRadius: side / 4, style: .continuous))
                        .accessibilityHidden(true)
                    Text(on ? "Mail Backup is on" : "Mail Backup is off").font(.title2.weight(.bold)).accessibilityAddTraits(.isHeader)
                    Text("It runs on a Mac").font(.subheadline).foregroundStyle(t.textSecondary)
                }
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity)
                .listRowBackground(Color.clear)
            }
            if let mail, mail.folder != nil {
                Section {
                    LabeledContent(on ? "Used" : "Kept folder", value: on ? bytes(mail.bytes) : "\(bytes(mail.bytes)), read-only")
                    if let last = mail.lastBackup {
                        LabeledContent("Last backup", value: Calendar.current.isDateInToday(last) ? "Today, \(last.clockTime)" : last.dayText)
                    }
                }
                Section {
                    SettingsRow("Open its folder") { browsing = true }
                }
            }
            if on {
                Section {
                    Button("Turn off Mail Backup", role: .destructive) { turningOff = true }
                        .foregroundStyle(t.redText).disabled(busy)
                } header: {
                    SectionHead("Turn off")
                } footer: {
                    Text("Turning it off offers to move its files to Trash. If you keep them, the folder stays read-only until you turn it on again.").sectionText()
                }
            } else {
                Section {} footer: {
                    Text("Mail Backup keeps copies of your mail accounts in its own protected folder inside Backups. It is set up and runs on a Mac: on your Mac, open Beebeeb, then Settings, Backups, Mail Backup.").sectionText()
                }
            }
        }
        .bbList(t)
        .refreshable { await read() }
    }

    private func read() async {
        reads += 1
        let mine = reads
        do {
            let value = try await services.backup.mailBackup()
            if mine == reads { mail = (true, value) }
        } catch {
            if mine == reads, !mail.read, !Task.isCancelled { failed = error.words }
        }
    }

    /// Turns it off and keeps the files; only then asks what happens to them, so closing keeps them.
    private func turnOff() {
        guard !busy else { return }
        busy = true
        Task {
            do {
                if try await services.session.stepUp("Confirm it's you to turn off Mail Backup") {
                    let before = mail.value
                    try await services.backup.turnOffMailBackup(moveToTrash: false)
                    // It is off now, also when reading it again fails.
                    mail.value?.on = false
                    await read()
                    if before?.folder != nil { files = before }
                }
            } catch { router.fail(error, "Couldn't turn off Mail Backup.") }
            busy = false
        }
    }

    private func trashFiles(_ before: MailBackup) {
        guard !busy, let folder = before.folder else { return }
        busy = true
        Task {
            do {
                try await services.backup.turnOffMailBackup(moveToTrash: true)
                trashed(folder, services: services, router: router)
                await read()
            } catch { router.fail(error, "Couldn't move its files to Trash.", retry: { trashFiles(before) }) }
            busy = false
        }
    }
}
