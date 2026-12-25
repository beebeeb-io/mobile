import BeebeebUIKit
import DriveCore
import DriveKit
import Observation
import SwiftUI

public enum FilesScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        switch route {
        case .folder(let id, _): AnyView(FolderScreen(folder: id).id(id))
        case .search: AnyView(SearchScreen())
        case .trash: AnyView(TrashScreen())
        case .syncProblems: AnyView(SyncProblemsScreen())
        case .gettingReady: AnyView(GettingReadyScreen())
        default: nil
        }
    }
}

/// A list read in pages, for the question `Key`.
@MainActor @Observable final class Listing<Key: Equatable> {
    private(set) var items: [FileItem] = []
    private(set) var next: String?
    /// What `items` answers; nil before the first read.
    private(set) var shown: Key?
    private(set) var failed: DriveError?
    private(set) var moreFailed: String?
    /// Reads started, and the newest one taken: an older answer never replaces a newer one.
    @ObservationIgnored private var started = 0
    @ObservationIgnored private var taken = 0

    /// Reads at least as many rows as are on screen, so a reload keeps the place. A newer change does not throw this
    /// read away: with changes coming faster than a read, the list would never move. Returns the error of a failure.
    @discardableResult
    func load(_ key: Key, isCurrent: () -> Bool, read: (String?) async throws -> Page<FileItem>) async -> Error? {
        started += 1
        let ticket = started
        do {
            let atLeast = key == shown ? items.count : 0
            var page = try await read(nil)
            var all = page.items
            while all.count < atLeast, let cursor = page.next {
                page = try await read(cursor)
                all = appending(page.items, to: all)
            }
            guard ticket > taken, isCurrent() else { return nil }
            taken = ticket
            (items, next, shown, failed, moreFailed) = (all, page.next, key, nil, nil)
            return nil
        } catch {
            guard !Task.isCancelled, ticket > taken, isCurrent() else { return nil }
            let drive = driveError(error)
            if drive.kind == .locked || drive.endsShared {
                // Nothing of a locked folder stays on screen, or of one that is not shared with this account any more.
                taken = ticket
                (items, next, shown, failed) = ([], nil, nil, drive)
            } else {
                // A failed reload keeps the list that is on screen.
                failed = key == shown ? nil : drive
            }
            return error
        }
    }

    func more(_ read: (Key, String) async throws -> Page<FileItem>) async {
        guard let cursor = next, let key = shown else { return }
        moreFailed = nil
        do {
            let page = try await read(key, cursor)
            guard cursor == next, key == shown else { return }
            items = appending(page.items, to: items)
            next = page.next
        } catch {
            if Task.isCancelled { return }
            let drive = driveError(error)
            if drive.endsShared, key == shown { (items, next, shown, failed) = ([], nil, nil, drive) } else { moreFailed = error.words }
        }
    }

    /// Forgets the answer, so the next read shows the skeleton and its own error.
    func reset() { (failed, shown) = (nil, nil) }
}

/// A page read after the list changed can bring a row again: each row stands in the list once.
func appending(_ page: [FileItem], to items: [FileItem]) -> [FileItem] {
    let known = Set(items.map(\.id))
    return items + page.filter { !known.contains($0.id) }
}

extension DriveError {
    /// A folder somebody shared: the share ended, or the folder is not in it any more.
    var endsShared: Bool { ["share_ended", "folder_gone"].contains(code) }
}

func driveError(_ error: Error) -> DriveError {
    error as? DriveError ?? DriveError(kind: .other, text: error.localizedDescription)
}

/// What a tap on a file or folder does.
@MainActor final class Opener {
    private var unlocking = false

    /// `items` is the list it stands in: the preview pages through its files. `trail`: of the folder that list is of
    /// (`Router.trail`); empty for a pin, a recent file or a search result.
    func open(_ item: FileItem, among items: [FileItem], trail: [FileID] = [], services: Services, router: Router) {
        if item.waitingUpload && !item.isFolder { return router.present(.uploads) }
        let go: @MainActor () -> Void = {
            if item.isFolder {
                router.push(.folder(item.id, trail: trail + [item.id]))
            } else {
                router.cover(.opening(item, among: items), trail: trail)
            }
        }
        if item.locked { unlock(item.id, services: services, router: router, then: go) } else { go() }
    }

    /// One question at a time, also after two quick taps.
    func unlock(_ id: FileID, services: Services, router: Router, then: @escaping @MainActor () -> Void) {
        guard !unlocking else { return }
        unlocking = true
        Task {
            do {
                if try await services.files.unlock(id) { then() }
            } catch {
                router.fail(error)
            }
            unlocking = false
        }
    }
}

func counted(_ count: Int) -> String { count == 1 ? "1 item" : "\(count.formatted()) items" }

func failurePage(_ error: DriveError, retry: @escaping @MainActor () -> Void) -> StatePage {
    // Trying again brings nothing back.
    if error.endsShared { return StatePage(symbol: "folder.fill", title: error.text, text: "") }
    return StatePage(symbol: error.kind == .offline || error.kind == .unreachable ? "icloud.slash" : "exclamationmark.circle",
              title: "Could not load", text: error.text, action: ("Try again", retry))
}

extension View {
    /// The board's grey note: a service's folder (0424), the Trash line (0747), emptying (0749b), search while loading (0802b).
    func noteCard() -> some View {
        padding(.horizontal, Space.md).padding(.vertical, 10)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
    }

    /// The note as a row of a file list, in line with the files.
    func noteRow() -> some View {
        listRowInsets(EdgeInsets(top: 2, leading: 16, bottom: 10, trailing: 16)).listRowSeparator(.hidden)
    }
}

/// A state page in a scrolling list stands in the middle of the screen (0803, 1106). Large text keeps its own height.
struct MidScreen: ViewModifier {
    @Environment(\.dynamicTypeSize) private var typeSize
    var on = true

    func body(content: Content) -> some View {
        if on && !typeSize.isAccessibilitySize {
            content.containerRelativeFrame(.vertical) { height, _ in height * 0.7 }
        } else {
            content
        }
    }
}
