import Observation
import SwiftUI

@MainActor @Observable public final class Router {
    public struct Presented: Identifiable {
        public let id = UUID()
        public let route: Route
        public let fullScreen: Bool
        /// Pushes made while this one is on top.
        public var path: [Route] = []
        /// The folder it was opened from, as `Router.trail`; empty when it was opened from no folder.
        public var trail: [FileID] = []
    }
    public struct Toast: Identifiable {
        public let id = UUID()
        public let text: String
        public let undo: (@MainActor () -> Void)?
    }

    public var tab: AppTab = .files
    public var paths: [AppTab: [Route]] = [:]
    /// Sheets and covers, bottom first; each one presents the next.
    public var presented: [Presented] = [] { didSet { cancelClosedPicks() } }
    public var message: Toast?
    /// The source another screen asked Photos for; the Photos tab takes it and sets it back to nil.
    public var photoSource: PhotoSource?
    /// The Shared tab's Requests segment was asked for; that tab takes it and sets it back to false.
    public var requestsAsked = false
    /// Set by `startGuide`; whoever runs the guide (DI-0301 to 0305) sets it back to false.
    public var guideRequested = false
    /// The preview choice the setup takes into the compare screen; its Done writes the picked one back.
    public var comparedPreviews: PreviewSettings?
    /// What stayed on the iPhone after a sign-out; Shell shows it as an alert and empties it.
    public var leftBehind: [String] = []
    /// The app's route table; only Shell calls it, to draw a route.
    @ObservationIgnored public var screen: @MainActor (Route) -> AnyView = { _ in AnyView(EmptyView()) }
    @ObservationIgnored private var picks: [UUID: CheckedContinuation<FolderPick?, Never>] = [:]

    public init() {}

    public func push(_ route: Route) {
        if presented.isEmpty { paths[tab, default: []].append(route) } else { presented[presented.count - 1].path.append(route) }
    }
    /// `trail`: what is on top came out of that folder (`Router.trail`).
    public func present(_ route: Route, trail: [FileID] = []) { presented.append(Presented(route: route, fullScreen: false, trail: trail)) }
    public func cover(_ route: Route, trail: [FileID] = []) { presented.append(Presented(route: route, fullScreen: true, trail: trail)) }
    /// The folder the person is in, with those they tapped their way through to it: top first, itself last. Never from
    /// where the server says a folder is. Each folder on the path has its own, so going back shortens it.
    public var trail: [FileID] {
        // A document lies over the folder it came out of.
        func under(_ path: [Route]) -> Route? { path.last { if case .document = $0 { false } else { true } } }
        if let top = presented.last { return under(top.path)?.trail ?? top.trail }
        return under(paths[tab] ?? [])?.trail ?? []
    }
    /// Closes what is on top: a pushed screen, else the sheet or cover.
    public func dismiss() {
        if let top = presented.last {
            if top.path.isEmpty { presented.removeLast() } else { presented[presented.count - 1].path.removeLast() }
        } else if paths[tab]?.isEmpty == false {
            paths[tab]?.removeLast()
        }
    }
    /// The Photos tab on one source; a device's backup is `.folder(its id)`.
    public func openPhotos(_ source: PhotoSource) {
        presented = []
        tab = .photos
        paths[.photos] = []
        photoSource = source
    }
    /// The first-time guide, over the Files tab's root.
    public func startGuide() {
        presented = []
        tab = .files
        paths[.files] = []
        guideRequested = true
    }
    public func pickFolder(_ title: String) async -> FolderPick? {
        let id = UUID()
        return await withCheckedContinuation {
            picks[id] = $0
            present(.folderPicker(title: title, id: id))
        }
    }
    /// Called by whoever draws `.folderPicker`.
    public func finishPick(_ id: UUID, _ pick: FolderPick?) {
        picks.removeValue(forKey: id)?.resume(returning: pick)
        if let index = presented.firstIndex(where: { Self.pickID($0.route) == id }) { presented.removeSubrange(index...) }
    }
    public func toast(_ text: String, undo: (@MainActor () -> Void)? = nil) { message = Toast(text: text, undo: undo) }

    private static func pickID(_ route: Route) -> UUID? {
        if case .folderPicker(_, let id) = route { id } else { nil }
    }
    private func cancelClosedPicks() {
        let open = Set(presented.compactMap { Self.pickID($0.route) })
        for id in picks.keys where !open.contains(id) { picks.removeValue(forKey: id)?.resume(returning: nil) }
    }
}
