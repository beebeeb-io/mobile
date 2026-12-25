import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Who has access to one shared folder or file (0511).
struct PeopleScreen: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    let thing: SharedThing
    @State private var members: [ShareMember]?
    @State private var error: String?
    @State private var person: ShareMember?
    @State private var inviting = false
    /// The file as this iPhone has it: By me knows its name only.
    @State private var found: FileItem?

    private var item: FileItem? { found ?? thing.item }

    var body: some View {
        Group {
            if let members {
                list(members)
            } else if let error {
                StatePage(symbol: "exclamationmark.triangle", title: "Could not load", text: error,
                          action: ("Try again", { Task { await load() } }))
            } else {
                SkeletonList(rows: 4)
            }
        }
        .background(t.bg)
        .navigationTitle("People").navigationBarTitleDisplayMode(.inline)
        .task { await load() }
        .navigationDestination(item: $person) { found in
            PersonScreen(thing: thing, member: found) { person = nil }
        }
        .onChange(of: person) { _, now in if now == nil { Task { await load() } } }
        .sheet(isPresented: $inviting) {
            InviteCard(thing: thing) { Task { await load() } }
        }
    }

    private func list(_ members: [ShareMember]) -> some View {
        let owner = members.first { $0.isOwner }
        let me = services.account.summary.map { $0.name.isEmpty ? $0.email : $0.name }
        return List {
            ErrorLine(text: error)
            HStack(spacing: Space.md) {
                FileIcon(thing.isFolder ? .folder : item?.kind ?? .other)
                VStack(alignment: .leading, spacing: 2) {
                    Text(thing.name)
                    if let line { Text(line).font(.footnote).foregroundStyle(t.textSecondary) }
                }
            }
            .accessibilityElement(children: .combine)
            .listRowBackground(Color.clear)
            Section {
                row(owner?.shownName ?? me ?? "You", "You · Owner")
                ForEach(members.filter { !$0.isOwner }) { member in
                    Button { person = member } label: {
                        row(member.shownName, member.pending ? "\(member.role.title) · \(member.claimed ? "Accepted, waiting for you" : "Invited, waiting")" : member.role.title, chevron: true)
                    }
                    .tint(.primary)
                }
            }
            Section {
                PrimaryButton(title: "Invite someone") { inviting = true }
                    .listRowInsets(EdgeInsets()).listRowBackground(Color.clear)
            }
            // From the old app; no frame draws it.
            if thing.isFolder {
                Section {
                    NavigationLink("Folder activity") { router.screen(.folderActivity(thing.id)) }
                }
            }
        }
        .bbList(t)
        .refreshable { await load() }
    }

    private var line: String? {
        if thing.isFolder { return item?.itemCount.map { "\($0) item\($0 == 1 ? "" : "s")" } }
        return item.map { $0.size.formatted(.byteCount(style: .file)) }
    }

    private func row(_ name: String, _ line: String, chevron: Bool = false) -> some View {
        PlaceRow(name, symbol: "person.2.fill", subtitle: line, chevron: chevron)
    }

    private func load() async {
        error = nil
        do { members = try await services.sharing.members(thing.id) } catch {
            if !Task.isCancelled { self.error = error.words ?? "Try again." }
        }
        if let read = try? await services.files.item(thing.id) { found = read }
    }
}

/// One person's access (0512).
private struct PersonScreen: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    let thing: SharedThing
    let member: ShareMember
    let removed: @MainActor () -> Void
    @State private var role: FolderRole
    /// The role the server has.
    @State private var saved: FolderRole
    @State private var safety: SafetyNumber?
    @State private var comparing = false
    @State private var asking = false
    @State private var busy = false

    init(thing: SharedThing, member: ShareMember, removed: @escaping @MainActor () -> Void) {
        self.thing = thing; self.member = member; self.removed = removed
        _role = State(initialValue: member.role)
        _saved = State(initialValue: member.role)
    }

    var body: some View {
        List {
            Section {
                LabeledContent("Email") { Text(member.email).font(.bbMono).textSelection(.enabled) }
            } footer: {
                if member.claimed {
                    Text(thing.isFolder ? "\(member.firstName) accepted. Approve this on the web."
                                        : "\(member.firstName) accepted. Approve it under Shared, By me.").sectionText()
                }
            }
            // Only a folder can be edited by the people on it; a shared file is view only.
            if thing.isFolder {
                Section {
                    Picker("Access", selection: $role) {
                        // "Can add" is offered only to someone who already has it.
                        ForEach(FolderRole.allCases.filter { $0 != .add || saved == .add }, id: \.self) { Text($0.title) }
                    }
                    .pickerStyle(.segmented)
                    .listRowInsets(EdgeInsets()).listRowBackground(Color.clear)
                    .disabled(busy)
                } header: {
                    SectionHead("Access")
                }
            }
            Section {
                Button { comparing = true } label: {
                    SettingsRow("Safety number", value: safety.map { $0.stopped ? "Didn't match" : $0.compared ? "Compared" : "Not compared" })
                }
                .tint(.primary)
            } header: {
                SectionHead("Identity")
            } footer: {
                Text("Optional. Comparing proves your files go to the real \(member.firstName).").sectionText()
            }
            Section {
                Button("Remove access", role: .destructive) { asking = true }.foregroundStyle(t.redText).disabled(busy)
            } header: {
                SectionHead("Remove")
            }
        }
        .bbList(t)
        .navigationTitle(member.shownName).navigationBarTitleDisplayMode(.inline)
        .task(id: comparing) {
            if !comparing { safety = try? await services.sharing.safetyNumber(member.email) }
        }
        .onChange(of: role) { _, new in change(to: new) }
        .navigationDestination(isPresented: $comparing) {
            SafetyScreen(email: member.email, name: member.firstName, matched: { comparing = false }, remove: (thing, remove))
        }
        .removeAccessAlert($asking, name: member.firstName, thing: thing) {
            Task {
                do { try await remove() } catch { router.fail(error) }
            }
        }
    }

    private func change(to new: FolderRole) {
        guard new != saved else { return }
        busy = true
        Task {
            do {
                try await services.sharing.setRole(member, new)
                saved = new
            } catch {
                role = saved
                router.fail(error, "Couldn't change the access.")
            }
            busy = false
        }
    }

    private func remove() async throws {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        try await services.sharing.remove(member)
        removed()
    }
}

/// Compare a safety number (0513), and what follows when it does not match (0513b).
struct SafetyScreen: View {
    @Environment(\.services) private var services
    let email: String
    let name: String
    /// Runs after "They match" was saved.
    let matched: @MainActor () async throws -> Void
    /// Removing this person from what is open; nil where they have no access yet.
    var remove: (thing: SharedThing, run: @MainActor () async throws -> Void)?

    var body: some View {
        LoadView({ try await services.sharing.safetyNumber(email) }) {
            SafetyContent(number: $0, email: email, name: name, matched: matched, remove: remove)
        }
        .navigationTitle("Safety number").navigationBarTitleDisplayMode(.inline)
    }
}

private struct SafetyContent: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    @ScaledMetric(relativeTo: .title2) private var tile: CGFloat = 72
    let number: SafetyNumber
    let email: String
    let name: String
    let matched: @MainActor () async throws -> Void
    let remove: (thing: SharedThing, run: @MainActor () async throws -> Void)?
    @State private var stopped: Bool
    @State private var busy = false
    @State private var error: String?
    @State private var asking = false

    init(number: SafetyNumber, email: String, name: String, matched: @escaping @MainActor () async throws -> Void,
         remove: (thing: SharedThing, run: @MainActor () async throws -> Void)?) {
        self.number = number; self.email = email; self.name = name; self.matched = matched; self.remove = remove
        _stopped = State(initialValue: number.stopped)
    }

    var body: some View {
        ScrollView {
            VStack(spacing: Space.lg) {
                if stopped {
                    stoppedHead
                    note("\(name) can't be invited until the numbers match. If \(name) is already in a folder you share, they stay in it until you remove them.")
                    note(remove == nil ? "To remove them: under Shared, By me, open the menu of the folder, choose People, then \(name), then Remove access."
                                       : "Remove \(name)'s access below. For another folder: under Shared, By me, open its menu and choose People.")
                } else {
                    note("Compare this with \(name), in person or on a call. It should be exactly the same on both devices.")
                }
                LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: typeSize.isAccessibilitySize ? 2 : 3), spacing: Space.lg) {
                    ForEach(Array(number.groups.enumerated()), id: \.offset) { _, group in
                        Text(group).font(.title3.monospaced().weight(.semibold))
                            .accessibilityLabel(group.map(String.init).joined(separator: " "))
                    }
                }
                .padding(.vertical, Space.lg).padding(.horizontal, Space.sm)
                .background(t.card, in: RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
                if stopped {
                    note(number.contact
                        ? "Compare again when you can see or hear \(name). If their number changed because they set up a new account, it will match their new key."
                        : "This is the number of the account you compared before. If \(name) set up a new account, ask them to share something with you first. Their new number shows here after that.", .footnote)
                }
                ErrorLine(text: error)
                VStack(spacing: Space.xs) {
                    if stopped {
                        PrimaryButton(title: "Compare again") { stopped = false }
                        if remove != nil { quiet("Remove \(name)'s access") { asking = true } }
                    } else {
                        PrimaryButton(title: "They match", busy: busy) { answer(true) }
                        quiet("They don't match") { answer(false) }
                    }
                }
            }
            .padding(Space.lg)
        }
        .background(t.bg)
        .disabled(busy)
        .removeAccessAlert($asking, name: name, thing: remove?.thing ?? SharedThing(id: "", name: "", isFolder: true)) {
            run { try await remove?.run() }
        }
    }

    /// The red warning over a stopped person (0513b).
    private var stoppedHead: some View {
        VStack(spacing: Space.sm) {
            Image(systemName: "exclamationmark.triangle").font(.largeTitle).foregroundStyle(t.red)
                .frame(width: tile, height: tile)
                .background(t.redTint, in: RoundedRectangle(cornerRadius: tile / 4, style: .continuous))
                .padding(.bottom, Space.xs)
                .accessibilityHidden(true)
            Text("\(name) can't be invited").font(.title2.weight(.bold)).accessibilityAddTraits(.isHeader)
            Text("The safety numbers didn't match").font(.subheadline).foregroundStyle(t.textSecondary)
        }
        .multilineTextAlignment(.center)
    }

    private func note(_ text: String, _ font: Font = .subheadline) -> some View {
        Text(text).font(font).foregroundStyle(t.textSecondary).frame(maxWidth: .infinity, alignment: .leading)
    }

    private func quiet(_ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) { Text(title).fontWeight(.semibold).frame(maxWidth: .infinity, minHeight: 44) }
            .buttonStyle(.borderless).tint(t.textSecondary)
    }

    private func answer(_ match: Bool) {
        run {
            try await services.sharing.setSafetyMatch(email, match)
            if match { try await matched() } else { stopped = true }
        }
    }

    private func run(_ work: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        error = nil
        Task {
            do { try await work() } catch { self.error = error.words }
            busy = false
        }
    }
}

/// Invite someone by e-mail (0514).
struct InviteCard: View {
    @Environment(\.services) private var services
    @Environment(\.dismiss) private var dismiss
    @Environment(\.theme) private var t
    let thing: SharedThing
    /// Runs after the invite went out.
    let sent: @MainActor () -> Void
    @State private var email = ""
    @State private var role = FolderRole.view
    /// Who has access or an invite now; nil = not read yet.
    @State private var members: [ShareMember]?
    @State private var busy = false
    @State private var error: String?
    @State private var warning: KeyWarning?
    @State private var comparing: KeyWarning?
    @State private var detent = PresentationDetent.medium
    /// How many items in the folder the invite that just went out does not hold.
    @State private var leftOut: Int?
    @FocusState private var typing: Bool

    private var address: String { email.trimmingCharacters(in: .whitespacesAndNewlines) }
    /// The person of this address, when they are on the folder already.
    private var member: ShareMember? { thing.isFolder ? find(address, members) : nil }
    private var hasAccess: Bool { member.map { !$0.pending } ?? false }
    private var unchanged: Bool { hasAccess && member?.role == role }
    /// What this person can do now, and what the choice makes of it.
    private var change: String? {
        guard let member else { return nil }
        let now = "\(member.shownName) \(member.pending ? "was invited with" : "has") \"\(member.role.title)\"."
        return member.role == role ? now : "\(now) This changes their access to \"\(role.title)\"."
    }

    private func find(_ address: String, _ members: [ShareMember]?) -> ShareMember? {
        members?.first { !$0.isOwner && $0.email.lowercased() == address.lowercased() }
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: Space.sm) {
                    SectionHead("Email")
                    TextField("name@example.com", text: $email)
                        .keyboardType(.emailAddress).textContentType(.emailAddress)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                        .submitLabel(.send).onSubmit(send).focused($typing)
                        .padding(Space.md)
                        .background(t.card, in: RoundedRectangle(cornerRadius: Radius.xl))
                        .overlay(RoundedRectangle(cornerRadius: Radius.xl).strokeBorder(t.separatorStrong))
                        .accessibilityLabel("Email")
                    // A shared file is view only: there is nothing to choose.
                    if thing.isFolder {
                        SectionHead("Access").padding(.top, Space.sm)
                        Picker("Access", selection: $role) {
                            // "Can add" is offered only to someone who already has it.
                            ForEach(FolderRole.allCases.filter { $0 != .add || member?.role == .add }, id: \.self) { Text($0.title) }
                        }
                        .pickerStyle(.segmented)
                        if let change { Text(change).font(.footnote).foregroundStyle(t.textSecondary) }
                    }
                    Text("The first time you share with someone, Beebeeb supplies their key, so you're trusting Beebeeb for that step. You can compare safety numbers afterwards.")
                        .font(.footnote).foregroundStyle(t.textSecondary)
                    ErrorLine(text: error)
                    PrimaryButton(title: hasAccess ? "Change access" : "Send invite", busy: busy, action: send)
                        .disabled(address.isEmpty || unchanged)
                }
                .padding(Space.lg)
                .disabled(busy)
            }
            .navigationTitle("Invite someone").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() }.disabled(busy) } }
            .navigationDestination(item: $comparing) { found in
                // The new key is trusted, nothing is sent: that stays the person's own tap.
                SafetyScreen(email: found.email, name: found.name ?? found.email) {
                    try await services.sharing.accept(found)
                    comparing = nil
                }
            }
        }
        .presentationDetents([.medium, .large], selection: $detent)
        .presentationBackground(t.surface)
        // The twelve groups need the whole height.
        .onChange(of: comparing) { _, now in if now != nil { detent = .large } }
        .interactiveDismissDisabled(busy)
        .onAppear { typing = true }
        .task { if thing.isFolder, members == nil { members = try? await services.sharing.members(thing.id) } }
        // The role starts at what the person has now, so that nobody's access is lowered unseen.
        .onChange(of: member) { _, now in role = now?.role ?? .view }
        .leftOutAlert($leftOut) { finish() }
        .keyWarningAlert($warning, name: warning?.name ?? warning?.email ?? address, compare: { comparing = $0 }, anyway: { found in
            run {
                try await services.sharing.accept(found)
                try await invite(found.email)
            }
        })
    }

    private func send() {
        let address = address
        guard !address.isEmpty, !unchanged else { return }
        run {
            if thing.isFolder, members == nil {
                let read = try await services.sharing.members(thing.id)
                members = read
                // Shown first: the card now says what this person has.
                if find(address, read) != nil { return }
            }
            if let found = try await services.sharing.keyWarning(address, refused: false) {
                warning = found
            } else {
                try await invite(address)
            }
        }
    }

    private func invite(_ address: String) async throws {
        let left: Int
        do {
            left = try await services.files.unlocking(thing.id) { try await services.sharing.invite(address, to: thing.id, role) }
        } catch let error as DriveError where error.code == "safety_stopped" {
            // The page to compare the number again, the only way to lift it.
            comparing = KeyWarning(email: address)
            return
        } catch let error as DriveError where error.code == "peer_key_changed" {
            guard let found = try await services.sharing.keyWarning(address, refused: true) else { throw error }
            warning = found
            return
        }
        if left > 0 { leftOut = left } else { finish() }
    }

    private func finish() {
        dismiss()
        sent()
    }

    private func run(_ work: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        error = nil
        Task {
            do { try await work() } catch { self.error = error.words }
            busy = false
        }
    }
}
