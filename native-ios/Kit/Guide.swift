import BeebeebUIKit
import Observation
import SwiftUI
import TipKit

/// One of the five tips of the first-time guide (DI-0301 to 0305).
public struct GuideTip: Tip {
    public enum Step: Int, CaseIterable, Sendable { case add, fileMenu, shared, photos, settings }

    public let step: Step
    /// The Photos tip says something else when photo backup was skipped.
    let photos: Bool

    public var id: String { "guide.\(step)" }
    public var title: Text {
        switch step {
        case .add: Text("Add files, photos and scans here. They're encrypted before they upload.")
        case .fileMenu: Text("Share, move or keep a file on this iPhone.")
        case .shared: Text("Files and folders you've shared, or that others shared with you.")
        case .photos: Text(photos ? "Your backed-up photos. New ones upload on their own."
                                  : "Your photos from other devices. Turn on backup in Settings.")
        case .settings: Text("Storage, devices, backups and app lock. You can see this guide again here.")
        }
    }
    public var message: Text? { Text("\(step.rawValue + 1) of \(Step.allCases.count)") }
    public var actions: [Action] {
        let skip = Action(id: "skip", title: "Skip") { Guide.shared.act("skip") }
        let next = Action(id: "next", title: step == .settings ? "Done" : "Next") { Guide.shared.act("next") }
        return step == .settings ? [next] : [skip, next]
    }
}

/// The frames' tip (0301 to 0305): the sentence, then "1 of 5" with a grey Skip and an ink Next or Done. No close
/// button: only Skip and Done end the guide.
private struct GuideTipStyle: TipViewStyle {
    func makeBody(configuration: Configuration) -> some View { Card(configuration: configuration) }

    private struct Card: View {
        @Environment(\.theme) private var t
        let configuration: Configuration

        var body: some View {
            VStack(alignment: .leading, spacing: Space.md) {
                configuration.title?.font(.body).foregroundStyle(t.text).fixedSize(horizontal: false, vertical: true)
                HStack(spacing: Space.lg) {
                    configuration.message?.font(.footnote).foregroundStyle(t.textSecondary)
                    Spacer(minLength: 0)
                    ForEach(configuration.actions) { action in
                        Button(action: action.handler) {
                            if action.id == "next" {
                                action.label().fontWeight(.semibold).foregroundStyle(t.surface)
                                    .padding(.horizontal, Space.lg).padding(.vertical, Space.sm)
                                    .background(t.text, in: Capsule())
                            } else {
                                action.label().foregroundStyle(t.textSecondary)
                            }
                        }
                        .buttonStyle(.plain)
                        .frame(minHeight: 44)
                    }
                }
                .font(.subheadline)
            }
            .padding(Space.lg)
            .frame(idealWidth: 300, maxWidth: .infinity, alignment: .leading)
        }
    }
}

/// The guide as one ordered TipKit group. Shell starts it, moves between the tabs and shows the three tab tips; the
/// first two sit on a button of an area, marked with `guideAnchor`.
@MainActor @Observable public final class Guide {
    public static let shared = Guide()
    public private(set) var running = false
    /// Which anchor on screen holds a step's tip: a list has one button on every row, and only one shows it.
    fileprivate var holders: [GuideTip.Step: UUID] = [:]
    private var group: TipGroup?
    private var photos = true

    public var tip: GuideTip? { running ? group?.currentTip as? GuideTip : nil }
    public var step: GuideTip.Step? { tip?.step }

    /// TipKit remembers a tip that was closed, so the guide runs once; `again` is "Show the guide again".
    public func start(photosBackup: Bool, again: Bool = false) async {
        let tips = GuideTip.Step.allCases.map { GuideTip(step: $0, photos: photosBackup) }
        if again { for tip in tips { await tip.resetEligibility() } }
        photos = photosBackup
        group = TipGroup(.ordered) { tips[0]; tips[1]; tips[2]; tips[3]; tips[4] }
        running = true
    }

    public func stop() { running = false }

    fileprivate func act(_ action: String) {
        guard let step else { return }
        if action == "skip" {
            GuideTip.Step.allCases.forEach(pass)
            running = false
        } else {
            pass(step)
            if step == .settings { running = false }
        }
    }

    /// Also for a step with nothing to point at (an account without files).
    public func pass(_ step: GuideTip.Step) { GuideTip(step: step, photos: photos).invalidate(reason: .actionPerformed) }

    public func hasAnchor(_ step: GuideTip.Step) -> Bool { holders[step] != nil }
}

public extension View {
    /// The look of the guide's tips, on a `TipView`.
    func guideTipStyle() -> some View { tipViewStyle(GuideTipStyle()) }

    /// Marks the button a tip of the guide points at: `.add` on the plus, `.fileMenu` on a row's more button.
    func guideAnchor(_ step: GuideTip.Step, on: Bool = true) -> some View { modifier(GuideAnchor(step: step, on: on)) }
}

private struct GuideAnchor: ViewModifier {
    let step: GuideTip.Step
    let on: Bool
    @State private var id = UUID()

    func body(content: Content) -> some View {
        let guide = Guide.shared
        content
            .popoverTip(on && guide.step == step && guide.holders[step] == id ? guide.tip : nil)
            .guideTipStyle()
            .onChange(of: guide.holders[step] == nil, initial: true) { _, free in if on, free { guide.holders[step] = id } }
            .onDisappear { if guide.holders[step] == id { guide.holders[step] = nil } }
    }
}
