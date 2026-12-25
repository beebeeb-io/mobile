import BeebeebUIKit
import DriveCore
import SwiftUI

/// Where a file is shown; decides what `.fileActions` and `BatchBar` offer.
public enum FileContext: Hashable, Sendable { case drive, search, trash, shared, photos, preview }

/// One file or folder in a list: tile, name, subtitle. Given a context it opens on a tap and has the more button,
/// the menu and the swipes; without one it is only the picture of the row (selecting, pickers).
public struct FileRow: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    @ScaledMetric(relativeTo: .body) private var side: CGFloat = 38
    let item: FileItem
    let mark: String?
    let subtitle: String?
    private var context: FileContext?
    private var open: (@MainActor () -> Void)?
    private var leave: (@MainActor () -> Void)?

    /// `mark`: the searched text, to highlight in the name. `subtitle` replaces size and date.
    public init(_ item: FileItem, mark: String? = nil, subtitle: String? = nil) {
        self.item = item; self.mark = mark; self.subtitle = subtitle
    }
    /// `leave` is "Leave" in the menu of something shared with you.
    public init(_ item: FileItem, in context: FileContext, mark: String? = nil, subtitle: String? = nil,
                leave: (@MainActor () -> Void)? = nil, open: @escaping @MainActor () -> Void) {
        self.init(item, mark: mark, subtitle: subtitle)
        self.context = context; self.leave = leave; self.open = open
    }

    public var body: some View {
        Group {
            if let context, let open {
                Button { if let choice { router.present(.conflict(choice)) } else { open() } } label: { row }.buttonStyle(.plain)
                    .modifier(FileActions(item: item, context: context, open: open, leave: leave, more: true))
            } else {
                row
            }
        }
        .listRowInsets(.fileRow)
        .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] + side + Space.md }
        .alignmentGuide(.listRowSeparatorTrailing) { $0[.trailing] }
    }

    /// The upload of a file that is not there yet (0426). Only such a row reads the queue.
    private var queued: UploadItem? {
        guard item.waitingUpload, !item.isFolder else { return nil }
        return services.transfers.items.first { $0.folder == item.parent && $0.name == item.name && $0.state != .done }
    }
    private var upload: UploadItem? { queued?.state == .sending ? queued : nil }
    /// Two versions wait for a choice (0429): what the card is asked for.
    private var choice: String? {
        guard let queued, case .failed(let error) = queued.state, error.kind == .conflict else { return nil }
        return queued.id
    }

    private func uploading(_ upload: UploadItem) -> String {
        let total = upload.size ?? item.size
        let sent = Int64(Double(total) * min(max(upload.progress, 0), 1))
        // The unit once when both have the same (0426).
        let style = ByteCountFormatStyle(style: .file, spellsOutZero: false)
        let all = total.formatted(style)
        var part = sent.formatted(style)
        if let unit = all.split(whereSeparator: \.isWhitespace).last.map(String.init), part.hasSuffix(unit) {
            part = part.dropLast(unit.count).trimmingCharacters(in: .whitespaces)
        }
        return "Uploading, \(part) of \(all)"
    }

    private var row: some View {
        let upload = upload
        return HStack(spacing: Space.md) {
            FileThumbnail(item)
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: Space.xs) {
                    Text(marked).lineLimit(typeSize.isAccessibilitySize ? nil : 1).truncationMode(.middle)
                    FileBadges(item: item)
                }
                Text(choice != nil ? "Two versions, choose one" : upload.map(uploading) ?? subtitle ?? item.meta).font(.footnote)
                    .foregroundStyle(item.offline == .failed ? t.redText : t.textSecondary)
                if let upload { ProgressView(value: min(max(upload.progress, 0), 1)).tint(t.text) }
                if case .loading(let part) = item.offline { ProgressView(value: min(max(part, 0), 1)).tint(t.text) }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }
    private var marked: AttributedString {
        var name = AttributedString(item.name)
        if let mark, !mark.isEmpty, let range = name.range(of: mark, options: [.caseInsensitive, .diacriticInsensitive]) {
            name[range].backgroundColor = t.accent.opacity(0.18)
        }
        return name
    }
}

/// A row of the list that is not a file (0401: Backups, Trash), in the shape of `FileRow`. Put it in a Button.
public struct PlaceRow: View {
    @Environment(\.theme) private var t
    @ScaledMetric(relativeTo: .body) private var side: CGFloat = 38
    let title: String
    let subtitle: String?
    let symbol: String
    let chevron: Bool
    public init(_ title: String, symbol: String, subtitle: String? = nil, chevron: Bool = false) {
        self.title = title; self.symbol = symbol; self.subtitle = subtitle; self.chevron = chevron
    }
    public var body: some View {
        HStack(spacing: Space.md) {
            KindTile(symbol: symbol, color: t.textTertiary)
                .frame(width: side, height: side)
                .clipShape(RoundedRectangle(cornerRadius: side / 4, style: .continuous))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                if let subtitle { Text(subtitle).font(.footnote).foregroundStyle(t.textSecondary) }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            if chevron {
                Image(systemName: "chevron.forward").font(.footnote.weight(.semibold)).foregroundStyle(Color(.tertiaryLabel))
                    .accessibilityHidden(true)
            }
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
        .listRowInsets(.fileRow)
        .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] + side + Space.md }
        .alignmentGuide(.listRowSeparatorTrailing) { $0[.trailing] }
    }
}

/// One file or folder in a grid (0421): a photo or video is its picture alone, edge to edge; anything else is an icon
/// with its name. Put photos in their own grid with 2 pt between them.
public struct FileTile: View {
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    let item: FileItem
    public init(_ item: FileItem) { self.item = item }
    public var body: some View {
        // Of a picture somebody else shares there is no small one: its name and icon.
        if item.isPicture && !item.locked && !item.sharedWithMe {
            FileThumbnail(item, size: .tile)
                .overlay(alignment: .bottomTrailing) { OfflineMark(state: item.offline).padding(Space.xs) }
                .contentShape(Rectangle())
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(item.name)
        } else {
            VStack(spacing: Space.sm) {
                Image(systemName: item.locked ? "lock.fill" : item.symbol).font(.title)
                    .foregroundStyle(t.textTertiary).accessibilityHidden(true)
                    .overlay(alignment: .bottomTrailing) { OfflineMark(state: item.offline).offset(x: Space.md) }
                HStack(spacing: Space.xs) {
                    Text(item.name).font(.footnote).foregroundStyle(t.textSecondary)
                        .lineLimit(typeSize.isAccessibilitySize ? nil : 2).multilineTextAlignment(.center)
                    FileBadges(item: item)
                }
            }
            .padding(Space.sm)
            .frame(maxWidth: .infinity)
            .contentShape(Rectangle())
            .accessibilityElement(children: .combine)
        }
    }
}

/// The picture of a file; until there is one its blurred colours, or else its icon (a plain tile for a photo or video). `.row` is 38 pt, `.tile` a square as wide as its place,
/// `.screen` fits its place. A locked file shows only a lock.
public struct FileThumbnail: View {
    @Environment(\.services) private var services
    @Environment(\.displayScale) private var scale
    @Environment(\.theme) private var t
    @ScaledMetric(relativeTo: .body) private var side: CGFloat = 38
    let item: FileItem
    let size: ThumbSize
    let showsIcon: Bool
    @State private var shown: (key: String, step: Int, image: UIImage)?
    /// Its blurred colours, until the picture is there.
    @State private var placeholder: (key: String, image: UIImage)?
    /// A tile's width in steps of 50 pt, so a grid of small tiles holds small pictures.
    @State private var step = 0
    public init(_ item: FileItem, size: ThumbSize = .row, showsIcon: Bool = true) { self.item = item; self.size = size; self.showsIcon = showsIcon }

    private var key: String { "\(item.id) \(item.versionID ?? "") \(item.locked)" }
    private var image: UIImage? { shown?.key == key ? shown?.image : nil }
    /// A picture the lock cut off loads after the unlock.
    private var open: Bool { if case .open = services.session.state { true } else { false } }

    public var body: some View {
        Group {
            switch size {
            case .row:
                square.frame(width: side, height: side).clipShape(RoundedRectangle(cornerRadius: side / 4, style: .continuous))
            case .tile:
                square.aspectRatio(1, contentMode: .fit).clipped()
                    .onGeometryChange(for: Int.self) { Int(($0.size.width / 50).rounded(.up)) } action: { step = $0 }
            case .screen:
                if let image { Image(uiImage: image).resizable().scaledToFit().accessibilityHidden(true) } else if showsIcon { icon } else { Color.clear }
            }
        }
        .task(id: "\(key) \(step) \(open) \(item.hasThumbnail) \(services.system.online)") { await load() }
        // A long grid keeps the state of rows that scrolled away, so their pictures are let go.
        .onDisappear { (shown, placeholder) = (nil, nil) }
    }

    private var square: some View {
        Color.clear
            .overlay {
                // What `scaledToFill` draws past the clip must not take the taps of the file next to it.
                if let image = image ?? (placeholder?.key == key ? placeholder?.image : nil) {
                    Image(uiImage: image).resizable().scaledToFill().allowsHitTesting(false).accessibilityHidden(true)
                } else if size == .tile && item.isPicture && !item.locked {
                    t.tile
                } else { icon }
            }
    }

    private var icon: some View {
        KindTile(symbol: item.locked ? "lock.fill" : item.symbol, color: t.textTertiary)
            // In a list the badge says "Locked"; the icon says what nothing else does.
            .accessibilityHidden(!item.isFolder && !(item.locked && size == .screen))
            .accessibilityLabel(item.isFolder ? "Folder" : "Locked file")
    }

    private func load() async {
        if item.locked { (shown, placeholder) = (nil, nil) }
        let step = self.step
        guard open, !item.locked, !item.isFolder, size != .tile || step > 0, image == nil || (shown?.step ?? 0) < step else { return }
        if image == nil, size != .screen, let colours = await services.files.placeholder(item.id), !Task.isCancelled {
            placeholder = (key, UIImage(cgImage: colours))
        }
        if Task.isCancelled { return }
        var full: UIImage?
        for wait in [0, 2, 5, 15, 30, 60] {
            if wait > 0 { try? await Task.sleep(for: .seconds(wait)) }
            if Task.isCancelled { return }
            do {
                guard let data = try await services.files.thumbnail(item.id, size) else { return }
                full = UIImage(data: data); break
            } catch { continue }
        }
        guard let full else { return }
        // Decoded at no more than the place needs.
        let target: CGFloat = switch size { case .row: side; case .tile: CGFloat(step) * 50; case .screen: 900 }
        let pixels = CGSize(width: full.size.width * full.scale, height: full.size.height * full.scale)
        let ratio = target * scale / max(1, min(pixels.width, pixels.height))
        let small = ratio < 1
            ? await full.byPreparingThumbnail(ofSize: CGSize(width: pixels.width * ratio, height: pixels.height * ratio))
            : await full.byPreparingForDisplay()
        if !Task.isCancelled { (shown, placeholder) = ((key, step, small ?? full), nil) }
    }
}

/// The icon of a kind, 40 pt.
public struct FileIcon: View {
    @Environment(\.theme) private var t
    @ScaledMetric(relativeTo: .body) private var side: CGFloat = 38
    let kind: FileKind
    public init(_ kind: FileKind) { self.kind = kind }
    public var body: some View {
        KindTile(symbol: kind.symbol, color: t.textTertiary)
            .frame(width: side, height: side)
            .clipShape(RoundedRectangle(cornerRadius: side / 4, style: .continuous))
            .accessibilityHidden(true)
    }
}

private struct KindTile: View {
    @Environment(\.theme) private var t
    let symbol: String
    let color: Color
    var body: some View {
        GeometryReader { g in
            Image(systemName: symbol)
                .font(.system(size: min(g.size.width, g.size.height) * 0.42, weight: .medium))
                .foregroundStyle(color)
                .frame(width: g.size.width, height: g.size.height)
        }
        .background(t.tile)
    }
}

struct FileBadges: View {
    @Environment(\.theme) private var t
    let item: FileItem
    var body: some View {
        Group {
            if item.shared { Image(systemName: "person.2").accessibilityLabel("Shared") }
            if item.locked { Image(systemName: "lock.fill").accessibilityLabel("Locked") }
        }
        .font(.caption2).foregroundStyle(t.textTertiary)
    }
}

private struct OfflineMark: View {
    @Environment(\.theme) private var t
    let state: OfflineState
    var body: some View {
        switch state {
        case .no: EmptyView()
        case .queued: ProgressView().accessibilityLabel("Queued for offline")
        case .loading(let p):
            HStack(spacing: Space.xs) {
                ProgressView()
                Text(p, format: .percent.precision(.fractionLength(0))).font(.caption2.monospacedDigit()).foregroundStyle(t.accentDeep)
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel("Downloading, \(Int(p * 100)) percent")
        case .ready: Image(systemName: "arrow.down.circle.fill").foregroundStyle(t.accentDeep).accessibilityLabel("Available offline")
        case .failed: Image(systemName: "exclamationmark.circle.fill").foregroundStyle(t.redText).accessibilityLabel("Offline download failed")
        }
    }
}

extension FileKind {
    var symbol: String {
        switch self {
        case .folder: "folder.fill"
        case .image, .svg: "photo"
        case .raw: "camera.aperture"
        case .video: "film"
        case .audio: "music.note"
        case .pdf: "doc.text.fill"
        case .word: "doc.text.fill"
        case .excel: "tablecells"
        case .powerpoint: "play.rectangle"
        case .markdown: "text.alignleft"
        case .code: "chevron.left.forwardslash.chevron.right"
        case .text: "doc.plaintext"
        case .html: "globe"
        case .zip: "doc.zipper"
        case .archive: "archivebox"
        case .other: "doc.fill"
        }
    }
    var label: String {
        switch self {
        case .folder: "Folder"
        case .image: "Image"
        case .raw: "RAW photo"
        case .svg: "SVG image"
        case .video: "Video"
        case .audio: "Audio"
        case .pdf: "PDF document"
        case .word: "Word document"
        case .excel: "Excel spreadsheet"
        case .powerpoint: "PowerPoint presentation"
        case .markdown: "Markdown"
        case .code: "Code"
        case .text: "Text"
        case .html: "HTML"
        case .zip: "ZIP archive"
        case .archive: "Archive"
        case .other: "File"
        }
    }
}

extension EdgeInsets {
    /// A file row is 62 pt with its tile 16 pt in from the edge (0401).
    static let fileRow = EdgeInsets(top: 10, leading: 16, bottom: 10, trailing: 16)
}

extension FileItem {
    var isPicture: Bool { !isFolder && [.image, .raw, .video, .svg].contains(kind) }
    /// The Backups folder at the top of Files has its own sign (0401).
    var symbol: String {
        isBackupsRoot ? "arrow.triangle.2.circlepath" : kind.symbol
    }
    var meta: String {
        let bytes = size.formatted(.byteCount(style: .file))
        if !isFolder {
            if waitingUpload { return "Waiting to upload · \(bytes)" }
            switch offline {
            case .queued: return "Waiting to download"
            case .loading(let part):
                let done = Int64(Double(size) * min(max(part, 0), 1)).formatted(.byteCount(style: .file))
                return "Downloading, \(done) of \(bytes)"
            case .ready: return "On this iPhone"
            case .failed: return "Couldn't download"
            case .no: break
            }
        }
        if isFolder {
            let what = itemCount.map { $0 == 1 ? "1 item" : "\($0.formatted()) items" } ?? "Folder"
            return modified.map { "\(what) · \($0.listText)" } ?? what
        }
        return modified.map { "\(bytes) · \($0.listText)" } ?? bytes
    }
}

public extension Route {
    /// The one place that says which screen opens a file: documents, PDFs too, in the document screen; the rest in
    /// the viewer, which pages through the files of `items`. Present it with `router.cover`. Folders, waiting
    /// uploads and the lock are the caller's.
    static func opening(_ item: FileItem, among items: [FileItem] = []) -> Route {
        switch item.kind {
        case .pdf, .word, .excel, .powerpoint, .markdown, .code, .text, .html, .zip, .archive:
            return .document(item)
        default:
            let pages = items.contains { $0.id == item.id } ? items.filter { !$0.isFolder && !$0.waitingUpload } : [item]
            return .preview(pages, start: item.id)
        }
    }
}
