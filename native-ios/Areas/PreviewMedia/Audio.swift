import AVFoundation
import BeebeebUIKit
import DriveCore
import DriveKit
import MediaPlayer
import SwiftUI

/// What plays audio. It outlives the screen, so leaving it does not stop the music; signing out does.
@MainActor @Observable final class AudioPlayer {
    static let shared = AudioPlayer()
    /// The audio files of the folder, in the folder's order.
    private(set) var queue: [FileItem] = []
    private(set) var index = 0
    private(set) var title = ""
    private(set) var artist: String?
    private(set) var artwork: UIImage?
    private(set) var playing = false
    private(set) var time: Double = 0
    private(set) var duration: Double = 0
    private(set) var failure: DriveError?
    /// The file it was playing is not there any more: its screen closes.
    private(set) var gone = false
    private var unlocked: Set<FileID> = []
    @ObservationIgnored private var services: Services?
    @ObservationIgnored private var watchesSession = false
    /// Where the track was when the app locked.
    @ObservationIgnored private var shutAt: (time: Double, playing: Bool)?
    /// Where a track that is opened again goes on.
    @ObservationIgnored private var resume: (time: Double, playing: Bool)?
    @ObservationIgnored private var player: AVPlayer?
    /// The file the preview service holds open.
    @ObservationIgnored private var held: FileID?
    @ObservationIgnored private var loading: Task<Void, Never>?
    @ObservationIgnored private var watching: [Task<Void, Never>] = []
    @ObservationIgnored private var ticks: Any?
    @ObservationIgnored private var commands: [(MPRemoteCommand, Any)] = []

    var track: FileItem? { queue.indices.contains(index) ? queue[index] : nil }
    var upNext: [FileItem] { Array(queue.dropFirst(index + 1)) }
    var locked: Bool { track.map { $0.locked && !unlocked.contains($0.id) } ?? false }

    /// Opening the file that already plays leaves it playing.
    func start(_ files: [FileItem], at id: FileID, _ services: Services) {
        let same = track?.id == id && player != nil
        if !same { stop() }
        gone = false
        self.services = services
        queue = files
        index = files.firstIndex { $0.id == id } ?? 0
        if !same { load() }
        if !watchesSession {
            watchesSession = true
            watchSession()
        }
    }

    func toggle() {
        guard let player else {
            if held == nil { load() } // Not while it is still opening.
            return
        }
        if playing { player.pause() } else { player.play() }
        playing.toggle()
        publish()
    }

    func seek(to seconds: Double) {
        time = seconds
        player?.seek(to: CMTime(seconds: seconds, preferredTimescale: 600))
        publish()
    }

    func next() { if index + 1 < queue.count { move(to: index + 1) } }
    /// Back to the start of this one first, as every player does.
    func previous() { if time > 3 || index == 0 { seek(to: 0) } else { move(to: index - 1) } }

    func unlock() async throws {
        guard let id = track?.id, try await services?.files.unlock(id) == true else { return }
        unlocked.insert(id)
        load()
    }

    /// A rename or a removed lock, seen by the screen.
    func update(_ item: FileItem) {
        guard let i = queue.firstIndex(where: { $0.id == item.id }) else { return }
        if item.locked && !queue[i].locked { unlocked.remove(item.id) }
        queue[i] = item
    }

    /// Ends playback and lets the decrypted file go.
    func stop() {
        guard !queue.isEmpty else { return }
        release()
        (shutAt, resume) = (nil, nil)
        for (command, target) in commands { command.removeTarget(target) }
        commands = []
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
        queue = []
        index = 0
        unlocked = []
        failure = nil
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    private func release() {
        loading?.cancel()
        watching.forEach { $0.cancel() }
        watching = []
        if let ticks { player?.removeTimeObserver(ticks) }
        ticks = nil
        player?.pause()
        player = nil
        if let held { services?.preview.close(held) }
        held = nil
        playing = false
        time = 0
        duration = 0
    }

    private func move(to i: Int) {
        release()
        resume = nil
        index = i
        load()
    }

    func load() {
        release()
        guard let track, let services else { return }
        title = (track.name as NSString).deletingPathExtension
        artist = nil
        artwork = nil
        failure = nil
        watching = [watchFile(track, services)]
        if locked { return publish() }
        held = track.id
        loading = Task {
            do {
                let content = try await services.preview.open(track.id)
                let asset: AVURLAsset
                switch content {
                case .stream(let stream): asset = stream
                case .file(let url): asset = AVURLAsset(url: url)
                default: throw DriveError(kind: .other, text: "")
                }
                if Task.isCancelled { return }
                begin(asset)
                await readTags(asset)
            } catch {
                if Task.isCancelled || error is CancellationError { return }
                let known = error as? DriveError
                let decode = known == nil || known?.kind == .other
                release()
                failure = decode ? DriveError(kind: .other, text: "Couldn't play this audio file. Nothing was changed.") : known
                publish()
            }
        }
    }

    private func begin(_ asset: AVURLAsset) {
        let item = AVPlayerItem(asset: asset)
        let player = AVPlayer(playerItem: item)
        self.player = player
        try? AVAudioSession.sharedInstance().setCategory(.playback)
        try? AVAudioSession.sharedInstance().setActive(true)
        ticks = player.addPeriodicTimeObserver(forInterval: CMTime(seconds: 0.5, preferredTimescale: 600), queue: .main) { @Sendable [weak self] at in
            MainActor.assumeIsolated {
                guard let self, let player = self.player else { return }
                self.time = at.seconds
                // This is also called when playback stops or starts by itself: a call, or headphones pulled out.
                let moving = player.timeControlStatus != .paused
                let length = player.currentItem?.duration.seconds
                let known = length.flatMap { $0.isFinite ? $0 : nil } ?? self.duration
                if moving != self.playing || known != self.duration {
                    self.playing = moving
                    self.duration = known
                    self.publish()
                }
            }
        }
        watching += [
            Task { [weak self] in
                for await status in item.publisher(for: \.status).values where status == .failed {
                    self?.release()
                    self?.failure = DriveError(kind: .other, text: "Couldn't play this audio file. Nothing was changed.")
                    self?.publish()
                }
            },
            Task { [weak self] in
                for await _ in NotificationCenter.default.notifications(named: AVPlayerItem.didPlayToEndTimeNotification, object: item).map({ _ in () }) {
                    guard let self else { return }
                    // The end of the folder lets the decrypted file go; Play opens it again.
                    if index + 1 < queue.count { next() } else { release(); publish() }
                }
            },
        ]
        player.play()
        playing = true
        addCommands()
        if let resume {
            self.resume = nil
            seek(to: resume.time)
            if !resume.playing { toggle() }
        }
        publish()
    }

    /// Renamed, locked or gone, also when no screen is looking: a trashed song does not play on.
    private func watchFile(_ file: FileItem, _ services: Services) -> Task<Void, Never> {
        Task { [weak self] in
            for await folder in services.files.changes where folder == file.parent {
                do {
                    let fresh = try await services.files.item(file.id)
                    if Task.isCancelled { return }
                    if fresh.trashed != nil { self?.end() } else { self?.update(fresh) }
                } catch let error as DriveError where error.kind == .notFound {
                    if !Task.isCancelled { self?.end() }
                } catch {}
            }
        }
    }

    private func end() {
        gone = true
        stop()
    }

    private func readTags(_ asset: AVURLAsset) async {
        guard let tags = try? await asset.load(.commonMetadata) else { return }
        for tag in tags {
            switch tag.commonKey {
            case .commonKeyTitle: if let text = try? await tag.load(.stringValue), !Task.isCancelled { title = text }
            case .commonKeyArtist: if let text = try? await tag.load(.stringValue), !Task.isCancelled { artist = text }
            case .commonKeyArtwork: if let data = try? await tag.load(.dataValue), !Task.isCancelled { artwork = UIImage(data: data) }
            default: break
            }
        }
        if !Task.isCancelled { publish() }
    }

    /// The Lock Screen and Control Center (1504).
    private func publish() {
        guard track != nil, player != nil || !commands.isEmpty else { return }
        var info: [String: Any] = [MPMediaItemPropertyTitle: title, MPMediaItemPropertyPlaybackDuration: duration,
                                   MPNowPlayingInfoPropertyElapsedPlaybackTime: time,
                                   MPNowPlayingInfoPropertyPlaybackRate: playing ? 1.0 : 0.0]
        if let artist { info[MPMediaItemPropertyArtist] = artist }
        if let artwork { info[MPMediaItemPropertyArtwork] = nowPlayingArtwork(artwork) }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info
    }

    private func addCommands() {
        guard commands.isEmpty else { return }
        let center = MPRemoteCommandCenter.shared()
        func add(_ command: MPRemoteCommand, _ run: @escaping @MainActor @Sendable (AudioPlayer) -> Void) {
            commands.append((command, command.addTarget { @Sendable _ in
                Task { @MainActor in run(AudioPlayer.shared) }
                return .success
            }))
        }
        add(center.playCommand) { if !$0.playing { $0.toggle() } }
        add(center.pauseCommand) { if $0.playing { $0.toggle() } }
        add(center.nextTrackCommand) { $0.next() }
        add(center.previousTrackCommand) { $0.previous() }
        let scrub = center.changePlaybackPositionCommand
        commands.append((scrub, scrub.addTarget { @Sendable event in
            guard let at = (event as? MPChangePlaybackPositionCommandEvent)?.positionTime else { return .commandFailed }
            Task { @MainActor in AudioPlayer.shared.seek(to: at) }
            return .success
        }))
    }

    /// The app lock leaves the music on; anything else that closes the account ends it.
    private func watchSession() {
        guard let services else { return }
        let state = withObservationTracking { services.session.state } onChange: {
            Task { @MainActor in AudioPlayer.shared.watchSession() }
        }
        switch state {
        case .locked: if shutAt == nil { shutAt = (time, playing) }
        case .open:
            // The lock took the stream's reader with it: a streamed track opens again where it was.
            if let was = shutAt, failure != nil || (player?.currentItem?.asset as? AVURLAsset)?.url.scheme == "beebeeb-stream" {
                resume = (max(was.time, time), player == nil ? was.playing : playing)
                load()
            }
            shutAt = nil
        default: stop()
        }
    }
}

/// Outside the main actor: the system asks for the picture on its own queue.
private func nowPlayingArtwork(_ image: UIImage) -> MPMediaItemArtwork {
    MPMediaItemArtwork(boundsSize: image.size) { _ in image }
}

/// The player (1503).
struct AudioScreen: View {
    @Environment(\.services) private var services
    @Environment(\.theme) private var t
    @Environment(Router.self) private var router
    private let files: [FileItem]
    private let start: FileID
    @State private var folder = "Files"
    @State private var started = false
    @State private var scrubbing: Double?
    /// "Open in another app", for a file that does not play.
    @State private var elsewhere = false
    private var player: AudioPlayer { .shared }

    init(_ files: [FileItem], start: FileID) {
        self.files = files
        self.start = start
    }

    var body: some View {
        Group {
            if let track = player.track {
                screen(track)
            } else {
                Color.clear
            }
        }
        .navigationTitle(folder)
        .navigationBarTitleDisplayMode(.inline)
        .toolbarVisibility(.hidden, for: .tabBar)
        .toolbar {
            ToolbarItem(placement: .topBarLeading) { Button("Back", systemImage: "chevron.backward") { router.dismiss() } }
        }
        .onChange(of: player.gone) { _, gone in if gone { router.closePreview(start) } }
        .task {
            // Coming back to the screen must not go back to the first track.
            guard !started else { return }
            started = true
            player.start(files, at: start, services)
            if let parent = files.first(where: { $0.id == start })?.parent, let name = try? await services.files.item(parent).name {
                folder = name
            }
        }
    }

    private func screen(_ track: FileItem) -> some View {
        content(track)
            .toolbar {
                if !track.sharedWithMe {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button("Share", systemImage: "square.and.arrow.up") { router.present(.share(track)) }
                            .disabled(track.waitingUpload || player.locked)
                    }
                    ToolbarSpacer(.fixed, placement: .topBarTrailing)
                }
            }
            // Also when the service does not say it is trashed yet: what left from here stops playing.
            .fileActions(track, in: .preview, gone: { player.stop() })
            .openElsewhere(track.id, asked: $elsewhere)
    }

    @ViewBuilder private func content(_ track: FileItem) -> some View {
        if player.locked {
            StatePage(symbol: "lock", title: "Locked", text: "Tap to authenticate and play this file.",
                      action: ("Unlock", { Task { do { try await player.unlock() } catch { router.fail(error) } } }))
        } else if let failure = player.failure {
            StatePage(symbol: "music.note", title: track.name, text: failure.text) {
                StateButton("Open in another app", .glass) { elsewhere = true }
                StateButton("Try again") { player.load() }
            }
        } else {
            ScrollView { controls(track).padding(.horizontal, Space.xl).padding(.vertical, Space.lg) }
        }
    }

    private func controls(_ track: FileItem) -> some View {
        VStack(spacing: Space.xl) {
            Group {
                if let art = player.artwork {
                    Image(uiImage: art).resizable().scaledToFill()
                } else {
                    Image(systemName: "music.note").font(.system(size: 72)).foregroundStyle(t.textTertiary)
                        .frame(maxWidth: .infinity, maxHeight: .infinity).background(t.tile)
                }
            }
            .aspectRatio(1, contentMode: .fit).frame(maxWidth: 280)
            .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
            .accessibilityHidden(true)

            VStack(alignment: .leading, spacing: 2) {
                Text(player.title).font(.title3.weight(.bold))
                Text([player.artist, folder].compactMap { $0 }.joined(separator: " · ")).foregroundStyle(t.textSecondary)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .accessibilityElement(children: .combine)

            scrubber

            HStack(spacing: 52) {
                Button("Previous", systemImage: "backward.fill") { player.previous() }
                Button { player.toggle() } label: {
                    Image(systemName: player.playing ? "pause.fill" : "play.fill").font(.title)
                        .foregroundStyle(Color(.systemBackground))
                        .frame(width: 64, height: 64).background(Color(.label), in: Circle())
                }
                .accessibilityLabel(player.playing ? "Pause" : "Play")
                Button("Next", systemImage: "forward.fill") { player.next() }.disabled(player.upNext.isEmpty)
            }
            .labelStyle(.iconOnly).font(.title2).buttonStyle(.borderless).tint(t.text)

            if !player.upNext.isEmpty {
                let names = player.upNext.prefix(3).map { ($0.name as NSString).deletingPathExtension }.joined(separator: ", ")
                Text("\(Text("Up next in \(folder):").fontWeight(.semibold)) \(names)")
                    .font(.footnote).foregroundStyle(t.textSecondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(Space.md)
                    .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: Radius.xl))
            }

            Text("Decrypted on this iPhone · keeps playing when you leave")
                .font(.caption).foregroundStyle(t.textSecondary).multilineTextAlignment(.center)
        }
    }

    private var scrubber: some View {
        let length = max(player.duration, 1)
        let at = min(scrubbing ?? player.time, length)
        let clock = { (seconds: Double) in Duration.seconds(seconds).formatted(.time(pattern: .minuteSecond)) }
        return VStack(spacing: Space.xs) {
            Slider(value: Binding(get: { at }, set: { scrubbing = $0 }), in: 0...length) { editing in
                if !editing, let to = scrubbing {
                    player.seek(to: to)
                    scrubbing = nil
                }
            }
            .tint(t.text)
            .accessibilityLabel("Position")
            .accessibilityValue("\(clock(at)) of \(clock(length))")
            HStack {
                Text(clock(at))
                Spacer()
                Text("-\(clock(max(player.duration - at, 0)))")
            }
            .font(.caption.monospaced()).foregroundStyle(t.textSecondary)
            .accessibilityHidden(true)
        }
    }
}
