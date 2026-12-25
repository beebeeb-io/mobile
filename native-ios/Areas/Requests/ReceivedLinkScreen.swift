import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

struct ReceivedLinkScreen: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.openURL) private var openURL
    @Environment(\.theme) private var t
    let token: String
    let secret: String?
    @State private var link: ReceivedLink?
    @State private var locked = false
    @State private var passphrase = ""
    @State private var saved: FileItem?
    @State private var busy = false
    @State private var error: String?
    /// The link did not open for want of a connection, so trying again can help.
    @State private var retryable = false

    /// A sheet of its own, not a push: it needs its own way out.
    private var isSheet: Bool { router.presented.contains { $0.route == .receivedLink(token: token, secret: secret) } }
    private var web: URL { services.sharing.webURL(token, secret) }

    var body: some View {
        // The ZStack stays while the content changes, so the task below runs once.
        ZStack { content }
            .navigationTitle("Shared file").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if isSheet {
                    ToolbarItem(placement: .cancellationAction) { Button("Close", systemImage: "xmark") { router.dismiss() } }
                }
            }
            .task { if link == nil && !locked && error == nil { await open(nil) } }
    }

    @ViewBuilder private var content: some View {
        if let link {
            file(link)
        } else if locked {
            Form {
                Section {
                    SecureField("Passphrase", text: $passphrase)
                        .submitLabel(.go).onSubmit(unlock)
                        .onChange(of: passphrase) { if !passphrase.isEmpty { error = nil } }
                } header: {
                    Text("Password protected").sectionText()
                } footer: {
                    VStack(alignment: .leading, spacing: Space.sm) {
                        ErrorLine(text: error)
                        Text("This file is protected with a passphrase. Enter it to access the file.").sectionText()
                    }
                }
                Section {
                    PrimaryButton(title: "Unlock file", busy: busy, action: unlock)
                        .disabled(passphrase.isEmpty)
                        .listRowInsets(EdgeInsets()).listRowBackground(Color.clear)
                } footer: {
                    Text("End-to-end encrypted · AES-256-GCM").sectionText()
                }
            }
            .bbList(t)
        } else if let error {
            StatePage(symbol: "exclamationmark.circle", title: "Link unavailable", text: error,
                      action: (retryable ? "Try again" : "Try in browser", {
                          if retryable { Task { await open(nil) } } else { openURL(web) }
                      }))
        } else {
            ProgressView("Loading share info...")
        }
    }

    private func file(_ link: ReceivedLink) -> some View {
        Form {
            Section {
                VStack(spacing: Space.md) {
                    FileIcon(link.kind)
                    Text(link.name).font(.headline).multilineTextAlignment(.center)
                }
                .frame(maxWidth: .infinity)
                .accessibilityElement(children: .combine)
            }
            Section {
                if let from = link.from { LabeledContent("Shared by", value: from) }
                if link.size > 0 { LabeledContent("Size", value: link.size.formatted(.byteCount(style: .file))) }
                if let expires = link.expires {
                    LabeledContent("Expiry", value: expires < .now ? "Expired" : expires.formatted(date: .abbreviated, time: .shortened))
                }
            } footer: {
                Text("End-to-end encrypted · AES-256-GCM").sectionText()
            }
            Section {
                VStack(spacing: Space.md) {
                    // A folder is only for the browser; without the key in the link nothing can be saved here.
                    if link.browserURL == nil {
                        if let saved {
                            PrimaryButton(title: "Open") { router.cover(.opening(saved)) }
                        } else if secret != nil {
                            PrimaryButton(title: "Save to Drive", busy: busy) { save(link) }
                        }
                    }
                    GlassButton(title: "Open in browser", icon: "safari") { openURL(link.browserURL ?? web) }
                }
                .listRowInsets(EdgeInsets()).listRowBackground(Color.clear)
            } footer: {
                VStack(alignment: .leading, spacing: Space.sm) {
                    ErrorLine(text: error)
                    if let note = note(link) { Text(note).sectionText() }
                }
            }
        }
        .bbList(t)
    }

    private func note(_ link: ReceivedLink) -> String? {
        if link.browserURL != nil { "Folder shares open in your browser." }
        else if saved != nil { "Saved. Decrypted on this device." }
        else if secret == nil { "Open the original full link (with #key=…) to decrypt this share on this device." }
        else { nil }
    }

    private func open(_ typed: String?) async {
        error = nil
        do {
            link = try await services.sharing.openReceived(token, secret, typed)
            passphrase = ""
        } catch is CancellationError {
        } catch let failure as DriveError where failure.kind == .needsPassword {
            // The first time only asks; later it says why the passphrase did not work.
            if locked { error = failure.text }
            locked = true
        } catch {
            guard !Task.isCancelled else { return }
            retryable = switch (error as? DriveError)?.kind {
            case .offline, .unreachable, .waitSeconds: true
            default: false
            }
            self.error = error.words
        }
    }

    private func unlock() {
        guard !passphrase.isEmpty, !busy else { return }
        busy = true
        let typed = passphrase
        Task {
            await open(typed)
            busy = false
        }
    }

    private func save(_ link: ReceivedLink) {
        // Busy from the tap, so a second one does not ask for a folder and save again.
        guard !busy else { return }
        busy = true
        error = nil
        Task {
            defer { busy = false }
            guard let pick = await router.pickFolder("Save to") else { return }
            do {
                saved = try await services.sharing.save(link, to: pick.id, trail: pick.trail)
                // The sheet may be closed by now: the outcome is still said.
                router.toast("Saving to Drive")
            } catch {
                self.error = error.words
                router.toast("Could not save the file")
            }
        }
    }
}
