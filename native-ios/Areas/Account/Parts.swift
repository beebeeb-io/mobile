import BeebeebAccountKit
import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// A page that is filled in or read through: a line under the large title, the content, and its buttons at the bottom.
struct FormPage<Content: View, Buttons: View>: View {
    @Environment(\.theme) private var t
    let title: String
    let text: String?
    let content: Content
    let buttons: Buttons

    init(_ title: String, text: String? = nil, @ViewBuilder content: () -> Content, @ViewBuilder buttons: () -> Buttons) {
        self.title = title
        self.text = text
        self.content = content()
        self.buttons = buttons()
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Space.lg) {
                if let text { Text(text).foregroundStyle(t.textSecondary) }
                content
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(Space.lg)
        }
        .safeAreaInset(edge: .bottom) {
            VStack(spacing: Space.md) { buttons }
                .padding(.horizontal, Space.lg)
                .padding(.vertical, Space.sm)
        }
        .background(t.bg)
        .navigationTitle(title)
        .navigationBarTitleDisplayMode(.large)
        .toolbar(.hidden, for: .tabBar)
    }
}

/// A note on a grey card: a bold first line and what follows from it.
struct InfoBox: View {
    @Environment(\.theme) private var t
    let symbol: String
    let title: String
    let text: String

    var body: some View {
        HStack(alignment: .top, spacing: Space.md) {
            Image(systemName: symbol).foregroundStyle(t.textSecondary).accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.subheadline.weight(.semibold))
                Text(text).font(.footnote).foregroundStyle(t.textSecondary)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(Space.md)
        .background(t.field, in: RoundedRectangle(cornerRadius: Radius.xl))
        .accessibilityElement(children: .combine)
    }
}

/// The red button of a step that destroys or removes something.
struct RedButton: View {
    let title: String
    var busy = false
    let action: () -> Void

    var body: some View {
        Button(role: .destructive, action: action) {
            ZStack {
                if busy { ProgressView() } else { Text(title).font(.headline) }
            }
            .frame(maxWidth: .infinity)
        }
        .buttonStyle(.glassProminent).controlSize(.large).tint(.red)
        .disabled(busy)
        .accessibilityLabel(title)
    }
}

/// The quiet button under the main one.
struct QuietButton: View {
    @Environment(\.theme) private var t
    let title: String
    let action: () -> Void

    var body: some View {
        Button(action: action) { Text(title).font(.headline).frame(maxWidth: .infinity, minHeight: 44) }
            .buttonStyle(.borderless).tint(t.textSecondary)
    }
}

/// A question that needs a two-factor code: Cancel and the action. It closes itself when the action went through.
struct CodeSheet: View {
    @Environment(\.theme) private var t
    @Environment(\.dismiss) private var dismiss
    let title: String
    let text: String
    let action: String
    var destructive = false
    let run: @MainActor (String) async throws -> Void
    @State private var code = ""
    @State private var busy = false
    @State private var error: String?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Space.md) {
                Text(title).font(.title3.weight(.bold)).accessibilityAddTraits(.isHeader)
                Text(text).font(.subheadline).foregroundStyle(t.textSecondary)
                CodeBoxes(code: $code, failed: error != nil, id: "account-sheet-code") { _ in }
                    .fitsWidth()
                    .onChange(of: code) { if !code.isEmpty { error = nil } }
                ErrorLine(text: error)
                HStack(spacing: Space.md) {
                    GlassButton(title: "Cancel") { dismiss() }.disabled(busy)
                    if destructive {
                        RedButton(title: action, busy: busy) { go() }.disabled(code.count < 6)
                    } else {
                        PrimaryButton(title: action, busy: busy) { go() }.disabled(code.count < 6)
                    }
                }
            }
            .padding(Space.xl)
        }
        .presentationDetents([.medium, .large]).bbSheet(t)
        .interactiveDismissDisabled(busy)
    }

    private func go() {
        guard code.count == 6, !busy else { return }
        busy = true
        error = nil
        Task {
            do {
                try await run(code)
                dismiss()
            } catch {
                self.error = (error as? DriveError)?.code == "invalid_code" ? "Incorrect code. Try again." : error.words
            }
            busy = false
        }
    }
}

/// "Didn't get it? Send again", usable a minute after the last mail.
struct ResendLine: View {
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    let send: @MainActor () async throws -> Void
    @State private var left = 60
    @State private var round = 0
    @State private var busy = false

    var body: some View {
        HStack(spacing: Space.xs) {
            Text("Didn't get it?")
            Button("Send again") {
                busy = true
                Task {
                    do {
                        try await send()
                        left = 60
                        round += 1
                    } catch { router.fail(error) }
                    busy = false
                }
            }
            .buttonStyle(.borderless).underline()
            .disabled(left > 0 || busy)
            if left > 0 { Text("in \(left) s").monospacedDigit() }
        }
        .font(.footnote).foregroundStyle(t.textSecondary)
        .task(id: round) {
            while left > 0 {
                try? await Task.sleep(for: .seconds(1))
                if Task.isCancelled { return }
                left -= 1
            }
        }
    }
}

/// The chevron of a row that opens something, where the row is a button and iOS draws none.
struct Chevron: View {
    @Environment(\.theme) private var t

    var body: some View {
        Image(systemName: "chevron.forward").font(.footnote.weight(.semibold)).foregroundStyle(t.textTertiary)
            .accessibilityHidden(true)
    }
}

extension View {
    /// Shrinks a row of fixed-size boxes that is wider than the page: eight code boxes do not fit an iPhone.
    func fitsWidth() -> some View { modifier(FitsWidth()) }
}

private struct FitsWidth: ViewModifier {
    @State private var natural = CGSize.zero
    @State private var width: CGFloat = 0

    func body(content: Content) -> some View {
        let scale = width > 0 && natural.width > width ? width / natural.width : 1
        Color.clear
            .frame(height: natural.height * scale)
            .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { width = $0 }
            .overlay {
                content.fixedSize()
                    .onGeometryChange(for: CGSize.self) { $0.size } action: { natural = $0 }
                    .scaleEffect(scale)
            }
    }
}
