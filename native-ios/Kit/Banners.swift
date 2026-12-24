import BeebeebAccountKit
import BeebeebUIKit
import DriveCore
import SwiftUI

/// Which page the banners stand on.
public enum BannerPage: Sendable {
    /// Files, Shared and Photos: everything.
    case list
    /// Any other page of the signed-in app: no offline line.
    case other
    /// Before sign-in: only offline and what the server announces.
    case outside
}

/// What was closed by hand. The counts are no secrets and stay over a restart; an announcement stays closed for this run.
@MainActor @Observable private final class BannerMemory {
    static let shared = BannerMemory()
    var sync = UserDefaults.standard.integer(forKey: "banner.sync") { didSet { UserDefaults.standard.set(sync, forKey: "banner.sync") } }
    var backup = UserDefaults.standard.integer(forKey: "banner.backup") { didSet { UserDefaults.standard.set(backup, forKey: "banner.backup") } }
    /// The percentage in use when "almost full" was closed.
    var almost = UserDefaults.standard.integer(forKey: "banner.almost") { didSet { UserDefaults.standard.set(almost, forKey: "banner.almost") } }
    var news: String?
    /// How many items are in Can't sync; nil while the service has no list.
    var problems: Int?
    /// When the list was last read whole, kept while it reconnects.
    @ObservationIgnored var updated: Date?
    @ObservationIgnored var announced: Set<String> = []

    func forget() { (sync, backup, almost, news, problems, updated, announced) = (0, 0, 0, nil, nil, nil, []) }
}

/// The banners in their order (0101-0106): signed out (alone), storage full, offline, sync problem, backup problem,
/// storage almost full, then what the server announces. Only Shell places it, under the title.
public struct BannerStack: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    let page: BannerPage
    @State private var signingIn = false
    public init(_ page: BannerPage) { self.page = page }

    /// Signed out: what one account closed says nothing about the next.
    public static func forget() { BannerMemory.shared.forget() }

    private struct Count: Hashable { let sync: SyncState; let failed: Int }

    public var body: some View {
        let memory = BannerMemory.shared
        let inside = page != .outside
        let ended = inside && services.session.sessionEnded
        let plan = inside ? services.plan : nil
        let used = plan.map { $0.limit > 0 ? Int(Double($0.used) * 100 / Double($0.limit)) : 0 } ?? 0
        let full = plan.map { $0.limit > 0 && $0.used >= $0.limit } ?? false
        let failedUploads = inside ? services.transfers.items.filter { if case .failed = $0.state { true } else { false } }.count : 0
        // The number in Can't sync; until there is such a list, the uploads that failed.
        let stuck = inside ? memory.problems ?? failedUploads : 0
        let unsaved = inside ? services.backup.status.failed : 0
        let deletion = inside ? services.account.summary?.deletionDate : nil
        let news = services.system.announcement.flatMap { $0.id == memory.news ? nil : $0 }
        let offline = page != .other && !services.system.online

        VStack(spacing: 0) {
            if ended {
                // The others wait until this is solved.
                // Files keeps its place only while iOS holds changes that were not sent, or cannot say.
                Banner(.orange, "Backup and sync have stopped.",
                       services.system.filesLocation
                           ? "Enter your password to continue. Beebeeb Drive stays in Files while changes there wait to be uploaded."
                           : "Enter your password to continue. Nothing has been lost.",
                       action: ("Sign in", { signingIn = true }))
            } else {
                if let deletion {
                    let day = deletion.formatted(Date.FormatStyle(locale: Locale(identifier: "en_GB")).day().month(.wide))
                    Banner(.orange, "Your account will be deleted", "after \(day) at \(deletion.clockTime).",
                           action: ("Undo", undoDeletion))
                }
                if full {
                    Banner(.red, "Your storage is full.", "New uploads and backups are paused. Your files are safe.",
                           action: ("Storage", { settings(.storage) }))
                }
                if offline {
                    Banner(.neutral, "You're offline.", (memory.updated.map { "This list is from \(Self.when($0)). " } ?? "")
                           + "Uploads continue when you're back.")
                }
                if stuck > memory.sync {
                    Banner(.orange, "\(stuck) \(stuck == 1 ? "item" : "items") can't sync.", "Everything else is up to date.",
                           // Without that list the failed uploads are what was counted, so those are shown.
                           action: ("View", { memory.problems == nil ? router.present(.uploads) : router.push(.syncProblems) }),
                           close: { memory.sync = stuck })
                }
                if unsaved > memory.backup {
                    Banner(.orange, "\(unsaved) \(unsaved == 1 ? "item" : "items") couldn't back up.",
                           services.backup.restIsBackedUp ? "Everything else is backed up." : "",
                           action: ("View", { settings(.settingsPage(.backups), .backupFailures) }), close: { memory.backup = unsaved })
                }
                if let plan, !full, used >= 90, memory.almost == 0 || used >= memory.almost + 2 {
                    Banner(.orange, "Your storage is almost full.",
                           "\(plan.used.formatted(.byteCount(style: .file))) of \(plan.limit.formatted(.byteCount(style: .file))) used.",
                           action: ("Storage", { settings(.storage) }), close: { memory.almost = used })
                }
                if let notice = plan?.notice { Banner(.orange, notice, "") }
                if let news {
                    Banner(.neutral, news.text, "", url: news.url, close: { memory.news = news.id })
                }
            }
        }
        .padding(.horizontal, 16)
        .sheet(isPresented: $signingIn) { SignInAgain() }
        .task(id: Count(sync: services.files.syncState, failed: failedUploads)) { await count() }
        .task {
            for await _ in services.files.anyChange { await count() }
        }
        .onChange(of: services.files.syncState, initial: true) { _, state in
            if case .idle(let date?) = state { memory.updated = date }
        }
        // What got better is forgotten, so the next problem shows and is read out again.
        .onChange(of: services.system.online) { _, online in if online { memory.announced.remove("You're offline.") } }
        .onChange(of: stuck) { _, now in if inside, now < memory.sync { memory.sync = now } }
        .onChange(of: unsaved) { _, now in if inside, now < memory.backup { memory.backup = now } }
        .onChange(of: used, initial: true) { _, now in if (plan?.limit ?? 0) > 0, now < 90 { memory.almost = 0 } }
    }

    private func undoDeletion() {
        Task {
            do {
                // The server takes an undo only with the password again.
                guard try await services.session.stepUp("Undo the account deletion") else { return }
                try await services.account.deletion.cancel()
                router.toast("Deletion cancelled")
            } catch { router.fail(error, "Couldn't undo the deletion.") }
        }
    }

    private func count() async {
        guard page != .outside, let problems = try? await services.files.syncProblems() else { return }
        BannerMemory.shared.problems = problems.count
    }

    private func settings(_ path: Route...) {
        router.tab = .settings
        router.paths[.settings] = path
    }

    private static func when(_ date: Date) -> String {
        let time = date.clockTime
        if Calendar.current.isDateInToday(date) { return "today at \(time)" }
        if Calendar.current.isDateInYesterday(date) { return "yesterday at \(time)" }
        return "\(date.dayText) at \(time)"
    }
}

/// "Sign in" on the signed-out banner (0105): the key and the list are still here, so only the password is asked,
/// and the two-step code where the account has one.
public struct SignInAgain: View {
    @Environment(\.services) private var services
    @Environment(\.dismiss) private var dismiss
    @State private var needsCode: Bool
    /// `code`: the password was taken already (`Services.asksCode`) and only the code is left.
    public init(code: Bool = false) { _needsCode = State(initialValue: code) }

    public var body: some View {
        if needsCode {
            StepUpSheet(title: "Sign in", reason: "Enter the code from your authenticator app.", confirm: "Sign in", code: true) {
                if let code = $0 {
                    try await services.auth.verifySecondFactor(code: code.trimmingCharacters(in: .whitespaces))
                }
                dismiss()
            }
        } else {
            StepUpSheet(title: "Sign in", reason: "Enter your password to continue backup and sync.", confirm: "Sign in") {
                if let password = $0, try await services.asksCode(password, { try await services.session.signInAgain(password: password) }) {
                    needsCode = true
                    return
                }
                dismiss()
            }
        }
    }
}

public extension Services {
    /// Runs what takes the password alone. True = the account has two-step: the full sign-in was started with that
    /// password, and `SignInAgain(code: true)` finishes it.
    @MainActor func asksCode(_ password: String, _ work: @MainActor () async throws -> Void) async throws -> Bool {
        do { try await work() } catch let error as DriveError where error.code == "second_factor_required" {
            guard let email = session.accountEmail else { throw error }
            if case .secondFactor = try await auth.signIn(email: email, password: password) { return true }
        }
        return false
    }
}

private struct Banner: View {
    enum Tone { case neutral, orange, red }
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    let tone: Tone
    let lead: String
    let text: String
    var url: URL?
    var action: (title: String, run: @MainActor () -> Void)?
    var close: (@MainActor () -> Void)?

    init(_ tone: Tone, _ lead: String, _ text: String, url: URL? = nil,
         action: (title: String, run: @MainActor () -> Void)? = nil, close: (@MainActor () -> Void)? = nil) {
        self.tone = tone; self.lead = lead; self.text = text; self.url = url; self.action = action; self.close = close
    }

    private var ink: Color {
        switch tone {
        case .neutral: t.textSecondary
        case .orange: .solid(light: 0xB83A06, dark: 0xF5A623)
        case .red: .solid(light: 0xC00014, dark: 0xFF6961)
        }
    }
    private var fill: Color {
        switch tone {
        case .neutral: Color(.secondarySystemBackground)
        case .orange: .solid(light: 0xFDF2E0, dark: 0x2E1C03)
        case .red: .solid(light: 0xFDE5E7, dark: 0x2F0C0B)
        }
    }

    var body: some View {
        let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: Space.sm))
            : AnyLayout(HStackLayout(spacing: Space.md))
        layout {
            VStack(alignment: .leading, spacing: 2) {
                Text("\(Text(lead).fontWeight(.semibold)) \(text)").font(.footnote)
                if let url { Link("Read more", destination: url).font(.footnote.weight(.semibold)) }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            if let action {
                Button(action: action.run) { Text(action.title).font(.footnote.weight(.semibold)).foregroundStyle(t.text) }
                    .buttonStyle(.glass)
            }
            if let close { IconButton(symbol: "xmark", label: "Dismiss", action: close) }
        }
        .foregroundStyle(ink)
        .padding(Space.md)
        .background(fill, in: RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
        .padding(.bottom, Space.sm)
        .onAppear {
            // Once per banner, not again on every page it stands on.
            if BannerMemory.shared.announced.insert(lead).inserted { AccessibilityNotification.Announcement("\(lead) \(text)").post() }
        }
    }
}
