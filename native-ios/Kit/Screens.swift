import BeebeebUIKit
import DriveCore
import QuickLook
import SwiftUI

/// A screen with nothing to list: empty, failed or blocked. `amber` makes the one action the screen's main button;
/// for several ways on, or a bar above them, pass `actions:` with `StateButton`s. `green` is the tile of something done.
public struct StatePage: View {
    @Environment(\.theme) private var t
    @ScaledMetric(relativeTo: .title) private var unit: CGFloat = 1
    let symbol: String
    let title: String
    let text: String
    let green: Bool
    let large: Bool
    private let actions: AnyView
    public init<Actions: View>(symbol: String, title: String, text: String, green: Bool = false, large: Bool = false,
                               @ViewBuilder actions: () -> Actions) {
        self.symbol = symbol; self.title = title; self.text = text; self.green = green; self.large = large
        self.actions = AnyView(actions())
    }
    /// `large`: the 64 pt tile of a document that cannot be shown.
    public init(symbol: String, title: String, text: String, amber: Bool = false, action: (title: String, run: @MainActor () -> Void)? = nil,
                green: Bool = false, large: Bool = false) {
        self.init(symbol: symbol, title: title, text: text, green: green, large: large) {
            if let action { StateButton(action.title, amber ? .amber : .plain, action: action.run) }
        }
    }
    public var body: some View {
        let side = (large ? 64 : 52) * unit
        ContentUnavailableView {
            VStack(spacing: Space.md) {
                Image(systemName: symbol).font(large ? .title : .title2).foregroundStyle(green ? t.greenText : t.textTertiary)
                    .frame(width: side, height: side)
                    .background(green ? t.greenTint : t.tile, in: RoundedRectangle(cornerRadius: side / 4, style: .continuous))
                    .accessibilityHidden(true)
                Text(title).font(.title3.weight(.bold)).accessibilityAddTraits(.isHeader)
            }
        } description: {
            if !text.isEmpty { Text(text) }
        } actions: {
            actions
        }
    }
}

/// A button of a `StatePage`: the main one in amber, a second in glass, the quiet ones plain.
public struct StateButton: View {
    public enum Style: Sendable { case amber, glass, plain }
    @Environment(\.theme) private var t
    let title: String
    let style: Style
    let action: @MainActor () -> Void
    public init(_ title: String, _ style: Style = .plain, action: @escaping @MainActor () -> Void) {
        self.title = title; self.style = style; self.action = action
    }
    public var body: some View {
        let button = Button(action: action) { Text(title).fontWeight(.semibold) }
        switch style {
        case .amber: button.buttonStyle(.glassProminent).controlSize(.large).tint(t.accent).foregroundStyle(t.accentTextOn)
        case .glass: button.buttonStyle(.glass).controlSize(.large)
        case .plain: button.buttonStyle(.borderless).tint(t.text)
        }
    }
}

/// Decryption failed (1518): nothing is shown and nothing changed. An earlier version can still be read.
public struct UnreadableState: View {
    @Environment(\.services) private var services
    @Environment(\.openURL) private var openURL
    @Environment(Router.self) private var router
    let item: FileItem
    let retry: @MainActor () -> Void
    @State private var previous: FileVersion?
    @State private var copy: URL?
    @State private var busy = false
    public init(_ item: FileItem, retry: @escaping @MainActor () -> Void) { self.item = item; self.retry = retry }

    public var body: some View {
        StatePage(symbol: "exclamationmark.triangle", title: "Couldn't decrypt this file",
                  text: "Nothing was changed: the copy in Beebeeb is untouched. Try again; if it keeps failing, report it so we can check this file's version.",
                  large: true) {
            StateButton("Try again", .amber, action: retry)
            StateButton("Report a problem") { report() }
            if let previous {
                StateButton(busy ? "Opening…" : "Open the previous version") { open(previous) }.disabled(busy)
            }
        }
        .quickLookPreview($copy)
        .onChange(of: copy) { old, _ in if let old { services.files.discardCopies([old]) } }
        .task {
            let versions = (try? await services.files.details(item.id))?.versions ?? []
            previous = versions.filter { !$0.current }.max { $0.number < $1.number }
        }
    }

    /// Only the file's id and version, never its name or contents.
    private func report() {
        UIPasteboard.general.string = "File \(item.id), version \(item.versionID ?? "unknown")"
        router.toast("File ID copied. Paste it in your report.")
        if let url = URL(string: "https://beebeeb.io/support") { openURL(url) }
    }

    private func open(_ version: FileVersion) {
        busy = true
        Task {
            do { copy = try await services.files.exportVersion(item.id, version.id) } catch { router.fail(error, "Couldn't open it.") }
            busy = false
        }
    }
}

/// "A newer version arrived" over an open file (1519). Nothing is swapped until "Show it".
public struct NewerVersionNote: View {
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    let device: String?
    let date: Date?
    let show: @MainActor () -> Void
    public init(device: String?, date: Date?, show: @escaping @MainActor () -> Void) {
        self.device = device; self.date = date; self.show = show
    }
    public var body: some View {
        let from = device.map { " from \($0)" } ?? ""
        let when = date.map { ", \(Calendar.current.isDateInToday($0) ? $0.clockTime : $0.dayText)" } ?? ""
        let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: Space.sm))
            : AnyLayout(HStackLayout(spacing: Space.md))
        layout {
            Text("\(Text("A newer version arrived").fontWeight(.semibold))\(from)\(when).").font(.footnote)
                .frame(maxWidth: .infinity, alignment: .leading)
            Button("Show it", action: show).font(.footnote.weight(.semibold)).buttonStyle(.glass).tint(t.text)
        }
        // The orange of the banners.
        .foregroundStyle(Color.solid(light: 0xB83A06, dark: 0xF5A623))
        .padding(Space.md)
        .background(Color.solid(light: 0xFDF2E0, dark: 0x2E1C03), in: RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
        .padding(.horizontal, Space.lg).padding(.vertical, Space.sm)
    }
}

/// Loads once, then shows `content`; a skeleton before that, an error with a retry after a failure.
/// Give it an `.id` to load again for something else.
public struct LoadView<Value, Content: View>: View {
    @Environment(\.services) private var services
    let load: @MainActor () async throws -> Value
    let content: (Value) -> Content
    @State private var value: Value?
    @State private var failed: Error?
    public init(_ load: @escaping @MainActor () async throws -> Value, @ViewBuilder content: @escaping (Value) -> Content) {
        self.load = load; self.content = content
    }
    public var body: some View {
        if let value {
            content(value)
        } else if let failed {
            let kind = (failed as? DriveError)?.kind
            StatePage(symbol: kind == .locked ? "lock" : kind == .offline ? "icloud.slash" : "exclamationmark.triangle",
                      title: kind == .locked ? "Locked" : kind == .offline ? "Needs a connection" : "Could not load",
                      text: failed.words ?? "", action: ("Try again", { self.failed = nil }))
                .onChange(of: services.system.online) { _, online in if online, kind == .offline { self.failed = nil } }
        } else {
            SkeletonList().task {
                do { value = try await load() } catch { if !Task.isCancelled { failed = error } }
            }
        }
    }
}

public extension Error {
    /// The text ready to show; nil when there is nothing to say (a cancelled Face ID prompt or task).
    var words: String? {
        if self is CancellationError { return nil }
        let text = (self as? DriveError)?.text ?? localizedDescription
        return text.isEmpty ? nil : text
    }
}

public extension FilesService {
    /// Runs `read`; when the item is locked, asks Face ID or the password once and reads again.
    func unlocking<Value>(_ id: FileID?, _ read: @MainActor () async throws -> Value) async throws -> Value {
        do { return try await read() } catch let error as DriveError where error.kind == .locked {
            guard let id, (try? await unlock(id)) == true else { throw error }
            return try await read()
        }
    }
}

/// The password question (`SessionService.passwordQuestion`), as a sheet. Only Shell presents it.
public struct StepUpSheet: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @State private var password = ""
    @State private var failed: String?
    @State private var busy = false
    @FocusState private var typing: Bool
    let title: String
    let reason: String
    let confirm: String
    private var code = false
    /// nil = it answers the open password question.
    let send: (@MainActor (String?) async throws -> Void)?
    public init(_ reason: String) {
        self.reason = reason; title = "Confirm it's you"; confirm = "Confirm"; send = nil
    }
    /// `code`: it asks for the two-step code instead of the password.
    init(title: String, reason: String, confirm: String, code: Bool = false, send: @escaping @MainActor (String?) async throws -> Void) {
        self.title = title; self.reason = reason; self.confirm = confirm; self.code = code; self.send = send
    }
    public var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Text(reason).font(.subheadline).foregroundStyle(t.textSecondary)
                    BBField(title: code ? "Two-step code" : "Password", text: $password, secure: !code, error: failed)
                        .textContentType(code ? .oneTimeCode : .password).keyboardType(code ? .numberPad : .default)
                        .submitLabel(.done).onSubmit { answer(password) }
                        .focused($typing)
                    PrimaryButton(title: confirm, busy: busy) { answer(password) }.disabled(password.isEmpty || busy)
                }
                .padding(Space.xl)
            }
            .navigationTitle(title).navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { answer(nil) }.disabled(busy) } }
        }
        .presentationDetents([.medium, .large]).bbSheet(t)
        .interactiveDismissDisabled()
        .onAppear { typing = true }
    }
    private func answer(_ text: String?) {
        guard !busy, text?.isEmpty != true else { return }
        busy = true; failed = nil
        Task {
            do {
                if let send { try await send(text) } else { try await services.session.answerPassword(text) }
            } catch { failed = error.words }
            password = ""; busy = false
        }
    }
}
