import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

struct BackupGuidesView: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @State private var app = ""
    @State private var sending = false
    @State private var sent: String?
    @State private var error: String?

    private var wanted: String { app.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        Form {
            Section {
                ForEach(Guide.all) { guide in
                    DisclosureGroup {
                        NumberedSteps(guide.steps)
                        Text(guide.note).font(.footnote).foregroundStyle(t.textSecondary)
                    } label: {
                        LabeledContent(guide.app, value: "\(guide.difficulty) · \(guide.steps.count) steps")
                    }
                }
            } header: {
                Text("Step-by-step guides to save your data from other apps to Beebeeb Drive.")
                    .textCase(nil)
                    .sectionText()
            }
            Section {
                TextField("App name", text: $app).submitLabel(.send).onSubmit(send)
                Button(sending ? "Sending…" : "Request", action: send).disabled(wanted.isEmpty || sending)
                if let sent { Text("Thanks, we'll look into adding \(sent).") }
                ErrorLine(text: error)
            } header: {
                Text("Don't see your app?").sectionText()
            } footer: {
                Text("Request a guide and we will add it to the backup library.").sectionText()
            }
            Section { Link("View full roadmap", destination: URL(string: "https://beebeeb.io/roadmap")!) }
        }
        .bbList(t)
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle("Back up your apps")
        .toolbar(.hidden, for: .tabBar)
    }

    private func send() {
        let name = wanted
        guard !name.isEmpty, !sending else { return }
        sending = true
        sent = nil
        error = nil
        Task {
            do {
                try await services.backup.requestGuide(name)
                sent = name
                app = ""
            } catch {
                self.error = error.words
            }
            sending = false
        }
    }
}

private struct Guide: Identifiable {
    let app: String
    let difficulty: String
    let steps: [String]
    let note: String
    var id: String { app }

    static let all = [
        Guide(app: "WhatsApp", difficulty: "Easy", steps: [
            "Open WhatsApp and navigate to the chat you want to back up.",
            "Tap the contact or group name at the top.",
            "Scroll down and tap \"Export Chat\".",
            "Choose \"Include Media\" when prompted.",
            "Select \"Beebeeb Drive\" from the share sheet.",
        ], note: "Exports one chat at a time. Repeat per chat for a full backup. Each export is saved in Backups › WhatsApp."),
        Guide(app: "Telegram", difficulty: "Medium", steps: [
            "Open Telegram Desktop on your computer (export is desktop-only).",
            "Go to Settings → Advanced → Export Telegram Data.",
            "Select what to include: messages, photos, videos.",
            "Click Export and wait for the archive to finish.",
            "Transfer the archive to your phone via AirDrop or USB.",
            "Open Beebeeb Drive and upload the archive.",
        ], note: "Export is only available on Telegram Desktop, not the mobile app."),
        Guide(app: "Instagram", difficulty: "Medium", steps: [
            "Open Instagram and go to your profile.",
            "Tap the three-line menu → Your Activity → Download your information.",
            "Select \"Download or transfer information\" → \"Some of your information\".",
            "Choose Photos and videos, then tap Download to device.",
            "Instagram will send a notification when the archive is ready (up to 48 hours).",
            "Open the downloaded ZIP and share photos to Beebeeb Drive.",
        ], note: "Instagram can take up to 48 hours to prepare your archive."),
        Guide(app: "Signal", difficulty: "Manual", steps: [
            "Signal does not support exporting individual conversations.",
            "On iPhone: go to Settings → Chats → Create Linked Device to transfer to a new phone.",
            "For partial backup: take screenshots of important conversations.",
            "For media: save individual photos and videos to your camera roll, then back them up via Beebeeb Drive camera backup.",
        ], note: "Signal prioritises privacy by design, so full export is not available. Your messages live on your device only."),
        Guide(app: "Apple Notes", difficulty: "Easy", steps: [
            "Open the Notes app.",
            "Open any note you want to save.",
            "Tap the Share button (box with an arrow).",
            "Choose \"Send a Copy\" → PDF or Rich Text.",
            "Select \"Beebeeb Drive\" from the share sheet.",
        ], note: "Export one note at a time. For bulk export, use a Mac: File → Export As PDF."),
        Guide(app: "Google Photos", difficulty: "Easy", steps: [
            "Open Google Photos.",
            "Tap your profile picture → Photos settings → Back up.",
            "Alternatively, go to takeout.google.com to download your full library.",
            "Select Google Photos and choose your export format.",
            "Download the archive and share the photos to Beebeeb Drive.",
        ], note: "Google Takeout archives can be several GB. Download via Wi-Fi."),
    ]
}
