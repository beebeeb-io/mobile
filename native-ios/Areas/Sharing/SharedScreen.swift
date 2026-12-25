import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// The Shared tab (0501, 0502, 0508, 0509). Its Requests segment is the list of the Requests area.
struct SharedScreen: View {
    private enum Segment: String, CaseIterable { case with = "With me", by = "By me", requests = "Requests" }
    /// Everyone one file or folder is shared with.
    private struct SharedGroup: Identifiable {
        var invites: [Invite]
        var id: String { invites[0].itemID ?? invites[0].id }
        var first: Invite { invites[0] }
        var thing: SharedThing? { first.itemID.map { SharedThing(id: $0, name: first.name, isFolder: first.isFolder) } }
        var people: String {
            var names: [String] = []
            for name in invites.map({ $0.personName ?? $0.email }) where !names.contains(name) { names.append(name) }
            return names.joined(separator: ", ")
        }
        var waiting: Bool { !invites.contains { $0.status == .approved } }
    }
    private enum Warned { case answer(Invite), open(SharedWithMe) }
    private enum Stopping {
        case link(DriveCore.ShareLink), people(SharedGroup)
    }

    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    @State private var segment = Segment.with
    @State private var sort = FileSort.modified
    @State private var withMe: [SharedWithMe]?
    @State private var withMeNext: String?
    @State private var links: [DriveCore.ShareLink]?
    @State private var linksNext: String?
    /// Newest first.
    @State private var invites: [Invite]?
    @State private var error: String?
    /// Counts the reads, so an older answer never replaces a newer one.
    @State private var reads = 0
    /// The read that last filled the list.
    @State private var settled = 0
    /// Rows with a call running.
    @State private var busy: Set<String> = []
    @State private var stopping: Stopping?
    @State private var leaving: SharedWithMe?
    @State private var declining: Invite?
    @State private var expiring: DriveCore.ShareLink?
    @State private var people: SharedThing?
    @State private var warning: KeyWarning?
    /// What the key warning came up for.
    @State private var warned: Warned?
    @State private var comparing: KeyWarning?
    /// Why the next page could not be read.
    @State private var moreFailed: String?
    /// false = this server has no shared folders, so there is no folder activity.
    @State private var folders = true

    var body: some View {
        // The ZStack stays while the content changes: on a branching view the task below would start itself again.
        ZStack { content }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .safeAreaBar(edge: .top) {
                Picker("Shared view", selection: $segment) {
                    ForEach(Segment.allCases, id: \.self) { Text($0.rawValue) }
                }
                .pickerStyle(.segmented).padding(.horizontal, Space.lg).padding(.bottom, Space.sm)
            }
            .background(t.surface)
            .navigationTitle("Shared")
            .toolbar {
                if segment != .requests && loaded && !nothing {
                    ToolbarItem(placement: .primaryAction) { sortMenu }
                }
            }
            .onChange(of: router.requestsAsked, initial: true) {
                guard router.requestsAsked else { return }
                router.requestsAsked = false
                segment = .requests
            }
            .task(id: segment) { await load() }
            .task { for await _ in services.files.changes { readOffline() } }
            .task { folders = (try? await services.sharing.folderSharing()) ?? folders }
            // Another order needs all of the list, not the pages scrolled to.
            .task(id: "\(segment) \(sort) \(settled)") { await readRest() }
            .onChange(of: router.presented.count) { old, new in
                if new < old { Task { await load() } }
            }
            .navigationDestination(item: $people) { PeopleScreen(thing: $0) }
            .onChange(of: people) { _, now in if now == nil { Task { await load() } } }
            .navigationDestination(item: $comparing) { found in
                // The new key is trusted; accepting stays the person's own tap.
                SafetyScreen(email: found.email, name: found.name ?? found.email) {
                    try await services.sharing.accept(found)
                    comparing = nil
                }
            }
            .alert("Stop sharing?", isPresented: Binding(get: { stopping != nil }, set: { if !$0 { stopping = nil } }), presenting: stopping) { what in
                Button("Stop sharing", role: .destructive) { stop(what) }
                Button("Cancel", role: .cancel) {}
            } message: { what in
                switch what {
                case .link(let link):
                    Text(isFolder(link) ? "The link stops working now. Someone who already saved the folder key could still decrypt files they downloaded."
                                        : "The link stops working now.")
                case .people(let group):
                    Text("Everyone you invited to \(group.first.name) loses access. Copies they already saved stay with them.")
                }
            }
            .alert(leaving?.item.isFolder == true ? "Leave this folder?" : "Leave this file?",
                   isPresented: Binding(get: { leaving != nil }, set: { if !$0 { leaving = nil } }), presenting: leaving) { shared in
                Button("Leave", role: .destructive) { leave(shared) }
                Button("Cancel", role: .cancel) {}
            } message: { shared in
                let who = shared.fromName ?? shared.from
                Text(shared.item.isFolder ? "You lose access, and \(who) sees that you left. What you added stays there."
                                          : "You lose access, and \(who) sees that you left.")
            }
            .alert("Decline invite?", isPresented: Binding(get: { declining != nil }, set: { if !$0 { declining = nil } }), presenting: declining) { invite in
                Button("Decline", role: .destructive) { answer(invite, false) }
                Button("Cancel", role: .cancel) {}
            } message: { invite in
                Text(invite.incoming ? "\(invite.personName ?? invite.email) would have to invite you again."
                                     : "\(invite.personName ?? invite.email) gets no access to \(invite.name). You can invite them again.")
            }
            .confirmationDialog("Change expiry", isPresented: Binding(get: { expiring != nil }, set: { if !$0 { expiring = nil } }),
                                titleVisibility: .visible, presenting: expiring) { link in
                Button("In 1 day") { expire(link, 24) }
                Button("In 7 days") { expire(link, 24 * 7) }
                Button("In 30 days") { expire(link, 24 * 30) }
                Button("Never") { expire(link, nil) }
            }
            .keyWarningAlert($warning, name: warning?.name ?? warning?.email ?? "", go: opensNext ? "Open anyway" : "Share anyway",
                             compare: { comparing = $0 }, anyway: trustAndGoOn)
    }

    /// What is kept on this iPhone changes without the list being read again.
    private func readOffline() {
        guard var rows = withMe else { return }
        for index in rows.indices { rows[index].item.offline = services.files.offline(rows[index].item.id) }
        withMe = rows
    }

    @ViewBuilder private var content: some View {
        if segment == .requests {
            router.screen(.requests)
        } else if !loaded {
            if let error {
                StatePage(symbol: "icloud.slash", title: "Could not load", text: error, action: ("Try again", { Task { await load() } }))
            } else {
                SkeletonList(rows: 6)
            }
        } else {
            List {
                ErrorLine(text: error).listRowSeparator(.hidden)
                if segment == .with { withMeRows } else { byMeRows }
            }
            .fileList(t)
            .overlay { empty }
            .refreshable { await load() }
        }
    }

    private var sortMenu: some View {
        Menu("Sort", systemImage: "line.3.horizontal.decrease") {
            Picker("Sort by", selection: $sort) {
                Text("Name").tag(FileSort.name)
                Text("Date").tag(FileSort.modified)
                Text("Size").tag(FileSort.size)
                Text("Kind").tag(FileSort.kind)
            }
            // From the old app; no frame draws it.
            if folders {
                Section {
                    Button("Folder activity", systemImage: "clock") { router.push(.folderActivity(nil)) }
                }
            }
        }
    }

    // MARK: What is shown

    private var loaded: Bool {
        switch segment {
        case .with: withMe != nil && invites != nil
        case .by: links != nil && invites != nil
        case .requests: true
        }
    }

    private var nothing: Bool {
        switch segment {
        case .with: waiting.isEmpty && withMe?.isEmpty == true && withMeNext == nil
        case .by: groups.isEmpty && shownLinks.isEmpty && linksNext == nil
        case .requests: true
        }
    }

    /// Invites to this person that are not through yet.
    private var waiting: [Invite] { invites?.filter { $0.incoming && ($0.status == .pending || $0.status == .claimed) } ?? [] }

    /// Sent invites the other person accepted, waiting for this person's yes.
    private var approvals: [Invite] {
        let sent = invites?.filter { !$0.incoming } ?? []
        return sent.filter { claimed in
            claimed.status == .claimed && !sent.contains { $0.status == .approved && $0.itemID == claimed.itemID && $0.email == claimed.email }
        }
    }

    private var groups: [SharedGroup] {
        var found: [SharedGroup] = []
        for invite in invites ?? [] where !invite.incoming && [.pending, .claimed, .approved].contains(invite.status) {
            if let id = invite.itemID, let i = found.firstIndex(where: { $0.first.itemID == id }) {
                found[i].invites.append(invite)
            } else {
                found.append(SharedGroup(invites: [invite]))
            }
        }
        guard sort == .name || sort == .kind else { return found }
        return found.sorted {
            if sort == .kind && $0.first.isFolder != $1.first.isFolder { return $0.first.isFolder }
            return $0.first.name.localizedStandardCompare($1.first.name) == .orderedAscending
        }
    }

    private var shownWithMe: [SharedWithMe] { sorted(withMe ?? []) { $0.item } }

    /// Stopped links are gone; expired ones stay 30 days.
    private var shownLinks: [DriveCore.ShareLink] {
        let cutoff = Date.now.addingTimeInterval(-30 * 86400)
        return sorted((links ?? []).filter { $0.state != .revoked && !($0.state == .expired && ($0.expires ?? .now) < cutoff) }) { $0.item }
    }

    /// "Date" is the order the server sends.
    private func sorted<Value>(_ list: [Value], _ item: (Value) -> FileItem?) -> [Value] {
        guard sort != .modified else { return list }
        return list.sorted { a, b in
            let (x, y) = (item(a), item(b))
            if sort == .size && x?.size != y?.size { return (x?.size ?? 0) > (y?.size ?? 0) }
            if sort == .kind, let x, let y, x.kind != y.kind { return String(describing: x.kind) < String(describing: y.kind) }
            return (x?.name ?? "").localizedStandardCompare(y?.name ?? "") == .orderedAscending
        }
    }

    @ViewBuilder private var empty: some View {
        if nothing && error == nil {
            if segment == .with {
                StatePage(symbol: "person.2.fill", title: "Nothing shared with you",
                          text: "When someone shares a file or folder with you, it appears here.")
            } else {
                StatePage(symbol: "square.and.arrow.up", title: "You haven't shared anything",
                          text: "Use the ⋯ menu on any file or folder in Files to share it.")
            }
        }
    }

    // MARK: With me

    @ViewBuilder private var withMeRows: some View {
        if !waiting.isEmpty {
            Section {
                ForEach(waiting) { waitingCard($0) }
            } header: {
                SectionHead("Waiting for you")
            }
        }
        if withMe?.isEmpty == false || withMeNext != nil {
            Section {
                ForEach(shownWithMe) { shared in
                    FileRow(shared.item, in: .shared, subtitle: line(shared), leave: leave(from: shared)) {
                        open(shared)
                    }
                }
                more(withMeNext)
            } header: {
                SectionHead("Shared with you")
            }
        }
    }

    /// The menu item, where the server can do it.
    private func leave(from shared: SharedWithMe) -> (() -> Void)? {
        FirstBuild.on ? nil : { leaving = shared }
    }

    private func line(_ shared: SharedWithMe) -> String {
        let item = shared.item
        let amount = item.isFolder ? item.itemCount.map { "\($0) item\($0 == 1 ? "" : "s")" } : item.size.formatted(.byteCount(style: .file))
        return ["From \(shared.fromName ?? shared.from)", amount, shared.expires.map { expiry($0) }].compactMap { $0 }.joined(separator: " · ")
    }

    private func waitingCard(_ invite: Invite) -> some View {
        VStack(alignment: .leading, spacing: Space.md) {
            ShareRow(kind: invite.isFolder ? .folder : .other, name: invite.name,
                     line: waitingLine(invite))
            if invite.status == .pending || !invite.incoming {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: Space.md) { answerButtons(invite) }
                    VStack(spacing: Space.sm) { answerButtons(invite) }
                }
                .buttonStyle(.borderless)
                .disabled(busy.contains(invite.id))
            }
        }
        .padding(.horizontal, Space.md).padding(.vertical, Space.lg)
        .background(t.accentTint, in: RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
        .listRowSeparator(.hidden)
        .listRowBackground(Color.clear)
    }

    private func waitingLine(_ invite: Invite) -> String {
        let who = invite.personName ?? invite.email
        if !invite.incoming { return invite.isFolder ? "\(who) accepted. Approve this on the web." : "\(who) accepted and waits for your approval" }
        return invite.status == .claimed ? "Accepted, waiting for \(who)" : "\(who) wants to share this \(invite.isFolder ? "folder" : "file")"
    }

    @ViewBuilder private func answerButtons(_ invite: Invite) -> some View {
        let yes = invite.incoming ? "Accept" : "Approve"
        // Core approves files only.
        if invite.incoming || !invite.isFolder {
            PrimaryButton(title: yes, busy: busy.contains(invite.id)) { accept(invite) }
                .accessibilityLabel("\(yes) \(invite.name)")
        }
        GlassButton(title: "Decline") { declining = invite }
            .accessibilityLabel("Decline \(invite.name)")
    }

    // MARK: By me

    @ViewBuilder private var byMeRows: some View {
        if !approvals.isEmpty {
            Section {
                ForEach(approvals) { waitingCard($0) }
            } header: {
                SectionHead("Waiting for you")
            }
        }
        if !groups.isEmpty {
            Section {
                ForEach(groups) { group in
                    row(kind: group.first.isFolder ? .folder : .other, name: group.first.name, line: group.people,
                        badge: group.waiting ? ("Pending", true) : nil, busy: busy.contains(group.id),
                        open: group.first.itemID.map { id in { open(id, row: group.id) } }) {
                        if let thing = group.thing {
                            Button("People", systemImage: "person.2") { people = thing }
                        }
                        Button("Stop sharing", systemImage: "trash", role: .destructive) { stopping = .people(group) }
                    }
                }
            } header: {
                SectionHead("With people")
            }
        }
        if !shownLinks.isEmpty || linksNext != nil {
            Section {
                ForEach(shownLinks) { linkRow($0) }
                more(linksNext)
            } header: {
                SectionHead("Links")
            }
        }
    }

    private func isFolder(_ link: DriveCore.ShareLink) -> Bool { link.role != nil || link.item?.isFolder == true }

    private func linkRow(_ link: DriveCore.ShareLink) -> some View {
        let name = link.item?.name ?? link.label ?? "Shared file"
        let expired = link.state == .expired
        return row(kind: link.item?.kind ?? (isFolder(link) ? .folder : .other), name: name, line: line(link),
                   badge: expired ? ("Expired", false) : link.paused ? ("Paused", false) : nil, busy: busy.contains(link.id),
                   open: link.item.map { item in { open(item.id, row: link.id) } }) {
            Section {
                if let url = link.url, !expired {
                    Button("Copy link", systemImage: "square.and.arrow.up") {
                        services.system.copySecret(url.absoluteString)
                        router.toast("Link copied")
                    }
                }
                // Only a folder link's expiry can change.
                if isFolder(link) {
                    Button("Change expiry", systemImage: "calendar") { expiring = link }
                    // From the old app; no frame draws these two.
                    Button(link.paused ? "Resume" : "Pause", systemImage: link.paused ? "play" : "pause") { pause(link) }
                }
                if let url = link.url, !expired {
                    SwiftUI.ShareLink(item: url) { Label("Share link", systemImage: "paperplane") }
                }
                if let item = link.item {
                    Button("Open", systemImage: item.isFolder ? "folder" : "doc") { open(item.id, row: link.id) }
                }
            }
            Section {
                if let item = link.item { Button("People", systemImage: "person.2") { people = SharedThing(item) } }
                Button("Stop sharing", systemImage: "trash", role: .destructive) { stopping = .link(link) }
            }
        }
        .swipeActions(allowsFullSwipe: false) {
            Button("Stop sharing") { stopping = .link(link) }.tint(t.red)
        }
    }

    private func line(_ link: DriveCore.ShareLink) -> String {
        let used = link.maxOpens.map { link.opens >= $0 } ?? false
        var line = if link.state == .expired, used, link.expires.map({ $0 > .now }) ?? true {
            "All opens used"
        } else if link.state == .expired {
            link.expires.map { "Expired \($0.dayText)" } ?? "Expired"
        } else {
            link.expires.map { expiry($0) } ?? "Never expires"
        }
        if link.hasPassphrase { line += ", with password" }
        // What the old app showed besides.
        var more: [String] = []
        if let max = link.maxOpens {
            more.append("\(link.opens) of \(max) view\(max == 1 ? "" : "s")")
        } else if link.opens > 0 { more.append("\(link.opens) view\(link.opens == 1 ? "" : "s")") }
        if let max = link.maxBytes {
            more.append("\((link.usedBytes ?? 0).formatted(.byteCount(style: .file))) of \(max.formatted(.byteCount(style: .file)))")
        }
        if isFolder(link), let label = link.label, link.item != nil { more.append(label) }
        if link.url == nil { more.append("Not stored on this iPhone") }
        return ([line] + more).joined(separator: " · ")
    }

    private func expiry(_ date: Date) -> String {
        let left = date.timeIntervalSinceNow
        if left <= 0 { return "Expired \(date.dayText)" }
        if left < 86400 { return "Expires within a day" }
        let days = Int((left / 86400).rounded(.up))
        return "Expires in \(days) days"
    }

    /// A row of By me: what is shared, a badge and the more button.
    private func row(kind: FileKind, name: String, line: String, badge: (text: String, amber: Bool)?, busy: Bool,
                     open: (@MainActor () -> Void)?, @ViewBuilder menu: @escaping () -> some View) -> some View {
        HStack(spacing: Space.sm) {
            Button { open?() } label: { ShareRow(kind: kind, name: name, line: line) }
                .buttonStyle(.plain)
                .disabled(open == nil)
            if let badge {
                Text(badge.text).font(.caption.weight(.semibold)).foregroundStyle(badge.amber ? t.accentDeep : t.textSecondary)
                    .padding(.horizontal, 10).padding(.vertical, 4).background(badge.amber ? t.accentTint : t.card, in: Capsule())
            }
            if busy {
                ProgressView()
            } else {
                Menu { menu() } label: {
                    Image(systemName: "ellipsis").foregroundStyle(t.textTertiary)
                        .frame(minWidth: 32, minHeight: 44).contentShape(Rectangle())
                }
                .buttonStyle(.borderless)
                .accessibilityLabel("More, \(name)")
            }
        }
        .contextMenu { menu() }
        .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] + 38 + Space.md }
    }

    // MARK: Actions

    /// A locked item asks Face ID or the password first.
    private func open(_ item: FileItem) async throws {
        if item.locked { guard try await services.files.unlock(item.id) else { return } }
        if item.isFolder { router.push(.folder(item.id)) } else { router.cover(.opening(item)) }
    }

    private func open(_ shared: SharedWithMe) {
        let tapped = place
        act(shared.id) { try await ask(shared, from: tapped) }
    }

    /// Asked for first: with a new key of who shares it, nothing of it opens until the person says so. What the server
    /// has opens, as the list can lack its name and kind.
    private func ask(_ shared: SharedWithMe, from tapped: [Int]) async throws {
        var item = shared.item
        do { item = try await services.files.item(item.id) } catch let error as DriveError {
            switch error.code {
            case "peer_key_changed":
                guard let found = try await services.sharing.keyWarning(shared.from, refused: true) else { throw error }
                (warned, warning) = (.open(shared), found)
                return
            case "share_ended":
                await load()
                throw error
            // Offline, what is kept on this iPhone still opens.
            default: break
            }
        }
        if place == tapped { try await open(item) }
    }

    private func open(_ id: FileID, row: String) {
        let tapped = place
        act(row) {
            let item = try await services.files.item(id)
            // Nothing opens by itself once the person has moved on.
            if place == tapped { try await open(item) }
        }
    }

    private var place: [Int] {
        [router.tab.hashValue, router.paths[router.tab]?.count ?? 0, router.presented.count]
    }

    /// One call for one row at a time.
    private func act(_ id: String, _ failed: String? = nil, _ work: @escaping @MainActor () async throws -> Void) {
        guard !busy.contains(id) else { return }
        busy.insert(id)
        Task {
            do { try await work() } catch { router.fail(error, failed) }
            busy.remove(id)
        }
    }

    private func stop(_ what: Stopping) {
        switch what {
        case .link(let link):
            act(link.id, "Couldn't stop sharing.") {
                try await services.sharing.revoke(link)
                links?.removeAll { $0.id == link.id }
                router.toast("Sharing stopped")
            }
        case .people(let group):
            act(group.id, "Couldn't stop sharing.") {
                // Everyone on the file or folder, waiting ones too. An invite whose file cannot be opened is taken back by itself.
                var others = group.invites.map { ShareMember(id: $0.id, folder: "", email: $0.email, role: .view) }
                if let id = group.first.itemID { others = try await services.sharing.members(id).filter { !$0.isOwner } }
                // Never say it stopped when there was nobody to take off.
                guard !others.isEmpty else {
                    router.failed("Couldn't stop sharing. Nobody can be removed yet.")
                    return
                }
                do {
                    for member in others { try await services.sharing.remove(member) }
                } catch {
                    // Some may be gone already: show who is left.
                    await load()
                    throw error
                }
                router.toast("Sharing stopped")
                await load()
            }
        }
    }

    private func expire(_ link: DriveCore.ShareLink, _ hours: Int?) {
        act(link.id, "Couldn't change the expiry.") {
            try await services.sharing.setExpiry(link, hours: hours)
            await load()
        }
    }

    private func pause(_ link: DriveCore.ShareLink) {
        act(link.id) {
            try await services.sharing.setPaused(link, !link.paused)
            if let i = links?.firstIndex(where: { $0.id == link.id }) { links?[i].paused = !link.paused }
        }
    }

    private func accept(_ invite: Invite) {
        act(invite.id) {
            if let found = try await services.sharing.keyWarning(invite.email, refused: false) {
                (warned, warning) = (.answer(invite), found)
            } else {
                try await approve(invite)
            }
        }
    }

    /// Someone whose number did not match gets nothing; the page to compare it again opens.
    private func approve(_ invite: Invite) async throws {
        do { try await services.sharing.answer(invite, true) } catch let error as DriveError where error.code == "safety_stopped" {
            comparing = KeyWarning(email: invite.email, name: invite.personName)
            return
        } catch let error as DriveError where error.code == "peer_key_changed" {
            guard let found = try await services.sharing.keyWarning(invite.email, refused: true) else { throw error }
            (warned, warning) = (.answer(invite), found)
            return
        }
        await load()
    }

    private var opensNext: Bool { if case .open = warned { true } else { false } }

    private func trustAndGoOn(_ found: KeyWarning) {
        switch warned {
        case .answer(let invite):
            act(invite.id) {
                do {
                    try await services.sharing.accept(found)
                    if !invite.incoming, let itemID = invite.itemID {
                        // A sent invite may be gone already: this approves one that still waits and else makes a new one.
                        _ = try await services.sharing.invite(invite.email, to: itemID, .view)
                    } else {
                        try await approve(invite)
                    }
                } catch let error as DriveError where error.code == "safety_stopped" {
                    await load()
                    comparing = KeyWarning(email: invite.email, name: invite.personName)
                    return
                } catch {
                    await load()
                    throw error
                }
                await load()
            }
        case .open(let shared):
            let tapped = place
            act(shared.id) {
                try await services.sharing.accept(found)
                try await ask(shared, from: tapped)
            }
        case nil: break
        }
    }

    private func answer(_ invite: Invite, _ accept: Bool) {
        act(invite.id) {
            try await services.sharing.answer(invite, accept)
            await load()
        }
    }

    private func leave(_ shared: SharedWithMe) {
        act(shared.id, "Couldn't leave.") {
            try await services.sharing.leave(shared)
            withMe?.removeAll { $0.id == shared.id }
            router.toast("Removed from your list")
        }
    }

    // MARK: Reading

    private func load() async {
        reads += 1
        let read = reads
        error = nil
        moreFailed = nil
        do {
            switch segment {
            case .with:
                let page = try await services.sharing.withMe(after: nil)
                let all = try await services.sharing.invites()
                guard read == reads else { return }
                (withMe, withMeNext, invites) = (page.items, page.next, newestFirst(all))
            case .by:
                let page = try await services.sharing.byMe(after: nil)
                let all = try await services.sharing.invites()
                guard read == reads else { return }
                (links, linksNext, invites) = (page.items, page.next, newestFirst(all))
            case .requests:
                break
            }
            settled = read
        } catch {
            if read == reads && !Task.isCancelled { self.error = error.words ?? "Try again." }
        }
    }

    private func newestFirst(_ all: [Invite]) -> [Invite] {
        all.sorted { ($0.created ?? .distantPast) > ($1.created ?? .distantPast) }
    }

    private var next: String? { segment == .with ? withMeNext : segment == .by ? linksNext : nil }

    /// The page after `cursor`, once.
    private func nextPage(_ cursor: String) async throws {
        if segment == .with {
            let page = try await services.sharing.withMe(after: cursor)
            guard cursor == withMeNext else { return }
            withMe?.append(contentsOf: page.items)
            withMeNext = page.next
        } else {
            let page = try await services.sharing.byMe(after: cursor)
            guard cursor == linksNext else { return }
            links?.append(contentsOf: page.items)
            linksNext = page.next
        }
    }

    private func readRest() async {
        guard sort != .modified else { return }
        while !Task.isCancelled, let cursor = next {
            // A failure is shown, with its retry, by the last row.
            do { try await nextPage(cursor) } catch { return }
            if next == cursor { return }
        }
    }

    @ViewBuilder private func more(_ next: String?) -> some View {
        if let next {
            // After a failure the button only clears it: the spinner that comes back reads again.
            MoreRow(cursor: next, failed: moreFailed) {
                if moreFailed != nil { moreFailed = nil; return }
                do { try await nextPage(next) } catch { if !Task.isCancelled { moreFailed = error.words ?? "Try again." } }
            }
            .id(next)
        }
    }
}
