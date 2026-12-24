import AVKit
import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI
import UIKit
import WebKit

/// One file of the viewer. Only the current page asks the service for content; a page that leaves the screen lets it go.
struct PreviewPage: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    let item: FileItem
    /// Camera, lens and exposure, for a RAW with no picture to show.
    let camera: String
    let isCurrent: Bool
    let isNear: Bool
    /// What the bars and the screen's edges take. Pictures go under them, players and PDF stay between them.
    let insets: EdgeInsets
    @Binding var unlocked: Set<FileID>
    /// The screen has downloaded the original: show that and not the smaller picture.
    let original: Bool
    /// The screen is downloading the original, so this page must not close the file under it.
    let fetching: Bool
    let noOriginal: () -> Void
    let tap: () -> Void
    let keep: (Bool) -> Void
    let close: () -> Void

    @State private var media: Media?
    @State private var opened: FileItem?
    /// `media` is the original.
    @State private var sharp = false
    /// `media` is the small picture, because the original cannot be fetched now.
    @State private var small = false
    /// It turned out to be a PDF when it was opened.
    @State private var paper = false
    @State private var failure: DriveError?
    @State private var unlocking = false
    @State private var attempt = 0
    /// Opening takes longer than about a second.
    @State private var slow = false
    /// "Open in another app".
    @State private var elsewhere = false

    private var shut: Bool { item.locked && !unlocked.contains(item.id) }
    /// The app lock lies over this screen.
    private var away: Bool { services.session.state == .locked }
    private var playerShown: Bool { if case .player = media { true } else { false } }
    /// The kind the content turned out to be when it was opened, not only the name's guess: a video under an unnamed file still says video.
    private var loaded: FileKind {
        switch media {
        case .player: item.kind == .audio ? .audio : .video
        case .image: item.kind == .raw ? .raw : .image
        case .svg: .svg
        default: item.kind
        }
    }
    /// Shown by the document screen, not here. `paper`: it turned out to be a PDF when it was opened.
    private var document: Bool {
        if paper { return true }
        if case .document = Route.opening(item) { return true }
        return false
    }

    private func showDocument() {
        var shown = item
        if paper { shown.kind = .pdf }
        router.push(.document(shown))
    }

    private struct Load: Hashable { let version: String?, kind: FileKind, current: Bool, near: Bool, shut: Bool, away: Bool, original: Bool, attempt: Int }

    var body: some View {
        content
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .task(id: Load(version: item.versionID, kind: item.kind, current: isCurrent, near: isNear, shut: shut, away: away,
                           original: original, attempt: attempt)) { await load() }
            .onDisappear(perform: drop)
            .openElsewhere(item.id, asked: $elsewhere)
            .onChange(of: services.system.online) { _, online in if online, small, isCurrent { retry() } }
    }

    @ViewBuilder private var content: some View {
        if shut {
            tappable(StatePage(symbol: "lock", title: "Locked",
                               text: "Tap to authenticate and view this file. Files opened through the iOS Files app are not locked.",
                               action: (unlocking ? "Authenticating..." : "Unlock", { unlock() })))
        } else if document {
            tappable(ContentUnavailableView {
                Label { Text(item.name) } icon: { FileIcon(item.kind) }
            } actions: {
                Button("Open") { showDocument() }.buttonStyle(.glass)
            })
        } else if let failure {
            tappable(failed(failure))
        } else {
            switch media {
            case .image(let image):
                ZoomImage(image: image, tap: tap, close: close)
                    .accessibilityElement()
                    .accessibilityLabel(item.name)
                    .accessibilityAddTraits(.isImage)
                    .accessibilityAction { tap() }
                    .overlay(alignment: .top) {
                        if small {
                            Button { retry() } label: {
                                Text("Original needs a connection").font(.footnote).foregroundStyle(.white)
                                    .padding(.horizontal, Space.md).padding(.vertical, 6)
                                    .background(.black.opacity(0.5), in: Capsule())
                            }
                            .buttonStyle(.plain)
                            .accessibilityHint("Tries again")
                            .padding(.top, insets.top + Space.sm)
                        }
                    }
            case .svg(let page):
                WebView(page).accessibilityLabel(item.name)
                    .padding(.top, insets.top).padding(.bottom, insets.bottom)
            case .player(let player):
                PlayerView(player: player, tap: tap)
                    .task(id: ObjectIdentifier(player)) { await watch(player) }
                    .padding(.top, insets.top).padding(.bottom, insets.bottom)
            case .other, .pdf:
                // A named file iOS cannot show was not downloaded: offline and not on this iPhone it needs a connection (0408b).
                if item.kind == .other, !(item.name as NSString).pathExtension.isEmpty,
                   item.offline != .ready, !services.system.online {
                    tappable(failed(DriveError(kind: .offline, text: "")))
                } else {
                    tappable(noPreview)
                }
            case nil:
                tappable(waiting)
            }
        }
    }

    /// A page where nothing else takes a tap: all of it brings the bars back.
    private func tappable(_ page: some View) -> some View {
        page.frame(maxWidth: .infinity, maxHeight: .infinity).contentShape(Rectangle()).onTapGesture(perform: tap)
    }

    /// Small files open straight away; a slow one says what is happening (1516). A file with a thumbnail keeps it meanwhile.
    private var waiting: some View {
        let done = services.preview.progress[item.id].map { min(max($0, 0), 1) }
        return ZStack {
            if !item.isFolder { FileThumbnail(item, size: .screen, showsIcon: item.kind == .image || item.kind == .raw).opacity(slow && item.kind != .image && item.kind != .raw ? 0.25 : 1) }
            if slow {
                if item.kind == .image || item.kind == .raw {
                    ProgressView("Loading preview...").padding().glassEffect(in: .rect(cornerRadius: 20))
                } else {
                    StatePage(symbol: "lock.fill", title: "Decrypting on this iPhone",
                              text: "\(item.name) · \(done.map { part($0, of: item.size) } ?? item.size.formatted(.byteCount(style: .file)))", large: true) {
                        Group {
                            if let done { ProgressView(value: done) } else { ProgressView() }
                        }
                        .tint(t.text).frame(maxWidth: 270)
                        StateButton("Cancel", action: close)
                    }
                }
            }
        }
        .task {
            try? await Task.sleep(for: .seconds(1))
            if !Task.isCancelled { slow = true }
        }
        .onDisappear { slow = false }
    }

    /// What iOS cannot show (0408b).
    private var noPreview: some View {
        let format = (item.name as NSString).pathExtension.uppercased()
        let size = item.size.formatted(.byteCount(style: .file))
        let (title, text) = switch loaded {
        case .video: ("This format can't play on iPhone", "Open it in an app that plays \(format.isEmpty ? "it" : format).")
        case .raw: ("Couldn't preview this RAW file",
                    ["No embedded preview could be extracted. Open it in another app.", camera].filter { !$0.isEmpty }.joined(separator: "\n"))
        case .image, .svg: ("This image couldn't be displayed", "Open it in another app.")
        default: ("No preview for this kind of file",
                  "\(item.name) · \(size). Open it in another app, or keep it on this iPhone to open it offline.")
        }
        return StatePage(symbol: "doc.text.fill", title: title, text: text, large: true) {
            StateButton("Open in another app", .amber) { elsewhere = true }
            let absent = item.offline == .no || item.offline == .failed
            StateButton(absent ? "Make available offline" : "Remove from this iPhone") { keep(absent) }
        }
    }

    /// The thumbnail stays behind the sentence: opening it failed, the picture it has is still there.
    @ViewBuilder private func failed(_ error: DriveError) -> some View {
        ZStack {
            if !item.isFolder { FileThumbnail(item, size: .screen, showsIcon: false).opacity(0.25).accessibilityHidden(true) }
            failedPage(error)
        }
    }

    @ViewBuilder private func failedPage(_ error: DriveError) -> some View {
        if item.waitingUpload {
            StatePage(symbol: "arrow.up.circle", title: "Still uploading", text: error.text, action: ("Try again", retry))
        } else {
            switch error.kind {
            case .tooLarge:
                StatePage(symbol: "doc.text.fill", title: "Too large to preview here", text: tooLarge(error),
                          amber: true, action: ("Storage", storage), large: true)
            case .unreadable:
                UnreadableState(item) { retry() }
            case .offline:
                StatePage(symbol: "icloud.slash", title: "Needs a connection",
                          text: "\(item.name) isn't on this iPhone yet. Connect to open it.", action: ("Try again", retry))
                    .onChange(of: services.system.online) { _, online in if online { retry() } }
            case .locked:
                StatePage(symbol: "lock", title: "Locked", text: error.text, action: ("Unlock", { unlock() }))
            default:
                StatePage(symbol: "exclamationmark.triangle",
                          title: error.kind == .updateNeeded ? "Update Beebeeb Drive" : loaded == .video ? "Couldn't load video" : "Couldn't load file",
                          text: error.text) {
                    StateButton("Try again") { retry() }
                    if item.kind == .video, error.kind == .other { StateButton("Open in another app") { elsewhere = true } }
                }
            }
        }
    }

    /// The numbers when the file really does not fit; a refusal for another reason says its own.
    private func tooLarge(_ error: DriveError) -> String {
        let free = services.system.freeSpace
        if !error.text.isEmpty && free.map({ item.size < $0 }) ?? true { return error.text }
        let room = free.map { " (\($0.formatted(.byteCount(style: .file))) free)" } ?? ""
        return "\(item.name) is \(item.size.formatted(.byteCount(style: .file))), more than this iPhone has room to decrypt\(room). Nothing was downloaded. Free up space on this iPhone, or open it on your Mac."
    }

    private func storage() {
        router.presented = []
        router.tab = .settings
        router.paths[.settings] = [.storage]
    }

    private func retry() {
        failure = nil
        attempt += 1
    }

    private func unlock() {
        guard !unlocking else { return }
        unlocking = true
        Task {
            do {
                if try await services.files.unlock(item.id) {
                    unlocked.insert(item.id)
                    retry()
                }
            } catch { router.fail(error) }
            unlocking = false
        }
    }

    private func load() async {
        // A lock closes the service's reading, so a player could not go on from it: it opens again after the unlock.
        if !isNear || shut || (away && playerShown) { return drop() }
        guard isCurrent, !away else {
            if case .player(let player) = media { player.pause() }
            return
        }
        guard !document else { return }
        if media != nil, !small, opened?.versionID == item.versionID, opened?.kind == item.kind {
            if original && !sharp { await sharpen() }
            return
        }
        drop()
        failure = nil
        let file = item, full = original
        opened = file
        do {
            let content = full ? try await services.preview.openOriginal(file.id) : try await services.preview.open(file.id)
            let made = await Media(content, kind: file.kind, original: full)
            if !Task.isCancelled {
                if case .pdf = made {
                    drop()          // lets this copy go BEFORE the push: both screens use the same open/<id> folder, and a later close would delete the document screen's copy
                    paper = true
                    showDocument()
                    return
                }
                media = made
                sharp = full
            } else if opened == nil && !fetching {
                services.preview.close(file.id) // The page left while this loaded.
            }
        } catch {
            if Task.isCancelled || error is CancellationError { return }
            // The original cannot be had again: back to the smaller picture.
            if full { return noOriginal() }
            let known = error as? DriveError ?? DriveError(kind: .other, text: error.localizedDescription)
            if [.offline, .unreachable].contains(known.kind), file.kind == .image || file.kind == .raw,
               let data = try? await services.files.thumbnail(file.id, .screen), let image = UIImage(data: data) {
                if Task.isCancelled { return }
                media = .image(image)
                small = true
                return
            }
            if Task.isCancelled { return }
            failure = known
        }
    }

    /// The original arrived for the picture on screen, which stays until it is decoded.
    private func sharpen() async {
        do {
            let made = await Media(try await services.preview.openOriginal(item.id), kind: item.kind, original: true)
            if Task.isCancelled { return }
            if case .image = made {
                media = made
                sharp = true
                return
            }
            router.failed("The original couldn't be displayed.")
        } catch {
            if Task.isCancelled || error is CancellationError { return }
            router.fail(error, "Couldn't get the original.")
        }
        noOriginal()
    }

    private func drop() {
        if case .player(let player) = media { player.pause() }
        if let opened, !fetching { services.preview.close(opened.id) }
        opened = nil
        media = nil
        sharp = false
        small = false
    }

    private func watch(_ player: AVPlayer) async {
        AudioPlayer.shared.stop()
        try? AVAudioSession.sharedInstance().setCategory(.playback)
        if isCurrent { player.play() }
        guard let playing = player.currentItem else { return }
        for await status in playing.publisher(for: \.status).values where status == .failed {
            let reason = playing.error.map { " (\($0.localizedDescription))" } ?? ""
            drop() // "Try again" opens the file anew.
            failure = DriveError(kind: .other, text: "The player couldn't open this file\(reason).")
        }
    }
}
