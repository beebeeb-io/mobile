import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// The Share card (0407, 0607): a link for anyone, or an invite for one person.
struct ShareCard: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    let item: FileItem

    @State private var role = FolderRole.view
    @State private var hours: Int? = 24 * 30
    @State private var opens: Int?
    @State private var maxBytes: Int64?
    @State private var label = ""
    @State private var passphrase = ""
    @State private var typed = ""
    @State private var askingPassword = false
    @State private var askingName = false
    /// The link being made; cancelled when the card goes.
    @State private var creation: Task<Void, Never>?
    /// The export sheet for "Send a copy".
    @State private var sending = false
    /// false = this server has no shared folders: a folder's link is a snapshot. nil = not asked yet.
    @State private var sharedFolders: Bool?
    /// Counts the tries to ask that.
    @State private var asked = 0
    @State private var error: String?
    @State private var inviting = false
    @State private var people = false
    /// How many items in the folder the link just copied does not hold.
    @State private var leftOut: Int?

    private var busy: Bool { creation != nil }
    /// A folder link with a role, a name and people; a file's link and a snapshot of a folder have none of these.
    private var folderLink: Bool { item.isFolder && sharedFolders != false }
    private var isPicture: Bool { [.image, .raw, .video, .svg].contains(item.kind) }

    var body: some View {
        List {
            Group {
                header
                if folderLink { folderRows } else { fileRows }
                Button {
                    typed = passphrase
                    askingPassword = true
                } label: {
                    LabeledContent("Password", value: passphrase.isEmpty ? "Off" : "On")
                }
                .tint(.primary)
                buttons
            }
            .listRowBackground(Color.clear)
        }
        .listStyle(.plain).scrollContentBackground(.hidden).background(t.surface)
        .disabled(busy)
        .navigationTitle("Share").navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("Cancel") { router.dismiss() } }
        }
        .presentationDetents([.fraction(0.7), .large])
        .onDisappear {
            // The invite card and People lie over this one; only a closed card stops its work.
            guard !inviting, !people, !sending else { return }
            creation?.cancel()
        }
        .task(id: asked) {
            guard item.isFolder else { return }
            do { sharedFolders = try await services.sharing.folderSharing() } catch {
                if !Task.isCancelled { self.error = error.words }
            }
        }
        .alert("Password", isPresented: $askingPassword) {
            SecureField("Password", text: $typed).textInputAutocapitalization(.never).autocorrectionDisabled()
            Button("Set") { passphrase = typed; typed = "" }
            if !passphrase.isEmpty { Button("Turn off", role: .destructive) { passphrase = ""; typed = "" } }
            Button("Cancel", role: .cancel) { typed = "" }
        } message: {
            Text("The link asks for it before anything opens.")
        }
        .alert("Link name", isPresented: $askingName) {
            TextField("Optional", text: $typed)
            Button("Set") { label = String(typed.trimmingCharacters(in: .whitespacesAndNewlines).prefix(40)); typed = "" }
            Button("Cancel", role: .cancel) { typed = "" }
        }
        .leftOutAlert($leftOut) { router.dismiss() }
        .sheet(isPresented: $inviting) {
            InviteCard(thing: SharedThing(item)) { people = true }
        }
        .sheet(isPresented: $sending) { ExportSheet([item.id], name: item.name) }
        .navigationDestination(isPresented: $people) { PeopleScreen(thing: SharedThing(item)) }
    }

    private var header: some View {
        HStack(spacing: Space.md) {
            FileThumbnail(item)
            VStack(alignment: .leading, spacing: 2) {
                Text(item.name)
                if let line = item.isFolder ? item.itemCount.map({ "\($0) item\($0 == 1 ? "" : "s")" }) : item.size.formatted(.byteCount(style: .file)) {
                    Text(line).font(.footnote).foregroundStyle(t.textSecondary)
                }
            }
        }
        .accessibilityElement(children: .combine)
        .listRowSeparator(.hidden)
    }

    @ViewBuilder private var fileRows: some View {
        // No choice: core cannot make a view-only link yet, so every file link downloads.
        LabeledContent("Anyone with the link", value: "Can download")
        expiryRow
        if item.isFolder {
            Text("The link holds the files that are in the folder now.").font(.footnote).foregroundStyle(t.textSecondary)
        }
        // From the old app; no frame draws it.
        Picker("Opens", selection: $opens) {
            Text("Unlimited").tag(Int?.none)
            Text("Once").tag(Int?.some(1))
            Text("5 times").tag(Int?.some(5))
        }
        .tint(t.textSecondary)
    }

    @ViewBuilder private var folderRows: some View {
        Picker("Anyone with the link", selection: $role) {
            ForEach(FolderRole.allCases, id: \.self) { Text($0.title) }
        }
        .tint(t.textSecondary)
        expiryRow
        // From the old app; no frame draws these two.
        Picker("Storage limit", selection: $maxBytes) {
            Text("No limit").tag(Int64?.none)
            Text("1 GB").tag(Int64?.some(1_000_000_000))
            Text("5 GB").tag(Int64?.some(5_000_000_000))
            Text("25 GB").tag(Int64?.some(25_000_000_000))
        }
        .tint(t.textSecondary)
        Button {
            typed = label
            askingName = true
        } label: {
            LabeledContent("Link name", value: label.isEmpty ? "None" : label)
        }
        .tint(.primary)
    }

    private var expiryRow: some View {
        Picker("Link expires", selection: $hours) {
            Text("In 1 day").tag(Int?.some(24))
            Text("In 7 days").tag(Int?.some(24 * 7))
            Text("In 30 days").tag(Int?.some(24 * 30))
            Text("Never").tag(Int?.none)
        }
        .tint(t.textSecondary)
    }

    private var buttons: some View {
        VStack(spacing: Space.sm) {
            ErrorLine(text: error)
            if item.isFolder && sharedFolders == nil && error != nil {
                GlassButton(title: "Try again") { error = nil; asked += 1 }
            }
            PrimaryButton(title: "Copy link", busy: creation != nil, action: copyLink)
                .disabled(item.isFolder && sharedFolders == nil)
            if let p = services.sharing.preparing, creation != nil, p.done < p.total {
                Text("Preparing: \(p.done) of \(p.total)").font(.footnote).foregroundStyle(t.textSecondary)
            }
            if isPicture { GlassButton(title: "Send a copy") { sending = true } }
            // Photos shares a photo (0607); everywhere else a person can be invited (0407).
            if !(isPicture && router.tab == .photos), !item.isFolder || sharedFolders == true {
                GlassButton(title: "Invite someone") { inviting = true }
            }
        }
        .buttonStyle(.borderless)
        .padding(.top, Space.sm)
        .listRowSeparator(.hidden)
    }

    private func copyLink() {
        guard !busy else { return }
        error = nil
        let folder = folderLink
        let options = LinkOptions(expiresInHours: hours, maxOpens: folder ? nil : opens,
                                  passphrase: passphrase.isEmpty ? nil : passphrase, role: folder ? role : nil,
                                  label: folder && !label.isEmpty ? label : nil, maxBytes: folder ? maxBytes : nil)
        creation = Task {
            do {
                let link = try await services.files.unlocking(item.id) { try await services.sharing.createLink(item.id, options) }
                if !Task.isCancelled {
                    if let url = link.url {
                        services.system.copySecret(url.absoluteString)
                        if link.leftOut > 0 { leftOut = link.leftOut } else { router.dismiss() }
                        router.toast("Link copied")
                    } else {
                        error = "The link was made but could not be kept on this iPhone. Stop it under Shared, By me, and make a new one."
                    }
                }
            } catch {
                if !Task.isCancelled { self.error = error.words }
            }
            creation = nil
        }
    }
}
