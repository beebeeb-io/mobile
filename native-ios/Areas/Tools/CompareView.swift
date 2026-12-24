import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

extension PhotosService {
    /// The newest backed up photo; videos have no preview to compare.
    func newestPicture() async throws -> FileItem? {
        for section in try await sections() {
            var after: String?
            repeat {
                let page = try await photos(section, after: after)
                if let found = page.items.first(where: { $0.kind == .image || $0.kind == .raw }) { return found }
                after = page.next
            } while after != nil && !Task.isCancelled
            if Task.isCancelled { break }
        }
        return nil
    }
}

/// Compare, full screen (0745): the original next to a preview. Done hands the chosen size and format back.
struct CompareView: View {
    private enum Mode: String, CaseIterable { case stacked = "Stacked", wipe = "Wipe", hold = "Hold to flip" }
    /// What should be on screen; a change loads it and drops the load before.
    private struct Want: Hashable {
        let photo: FileID?
        let choice: PreviewSettings
        let attempt: Int
    }

    @Environment(\.services) private var services
    @Environment(\.dismiss) private var dismiss
    @Environment(\.displayScale) private var displayScale
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.theme) private var t
    let done: (PreviewSettings) -> Void
    /// The size and format compared.
    @State private var choice: PreviewSettings
    @State private var photo: FileItem?
    @State private var none = false
    @State private var original: (id: FileID, image: UIImage, bytes: Int64)?
    /// The previews made of this photo so far, so each choice can say its size.
    @State private var made: [PreviewSettings: Data] = [:]
    @State private var shown: (choice: PreviewSettings, image: UIImage)?
    @State private var error: String?
    @State private var attempt = 0
    @State private var choosing = false
    @State private var mode = Mode.wipe
    @State private var zoom: CGFloat = 1
    @State private var offset = CGSize.zero
    @State private var zoomStart: CGFloat?
    @State private var dragStart: CGSize?
    @State private var wipe = 0.5
    @State private var holding = false
    @State private var paneSize = CGSize.zero

    init(start: PreviewSettings, done: @escaping (PreviewSettings) -> Void) {
        _choice = State(initialValue: start)
        self.done = done
    }

    var body: some View {
        VStack(spacing: Space.md) {
            HStack(spacing: Space.md) {
                Button("Done") { done(choice); dismiss() }.fontWeight(.semibold).tint(.white)
                Picker("Comparison", selection: $mode) {
                    ForEach(Mode.allCases, id: \.self) { Text($0.rawValue) }
                }
                .pickerStyle(.segmented)
            }
            .padding(.horizontal, Space.lg)
            Group {
                if let error {
                    StatePage(symbol: "photo", title: "Could not open this photo", text: error, action: ("Try again", { attempt += 1 }))
                } else if let original {
                    panes(original)
                        .overlay(alignment: .bottom) { tag("Pinch to zoom · double-tap for 1:1") }
                } else if none {
                    StatePage(symbol: "photo", title: "No photos", text: "Back up a photo to compare its original with a preview.")
                } else {
                    ProgressView("Opening photo…")
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            choices
            Button("Choose photo", systemImage: "photo") { choosing = true }.tint(.white).padding(.bottom, Space.sm)
        }
        .background(.black)
        .preferredColorScheme(.dark)
        .sheet(isPresented: $choosing) {
            PhotoChooser { photo = $0; attempt += 1; choosing = false }.bbSheet(t)
        }
        .onChange(of: mode) { holding = false }
        .task(id: Want(photo: photo?.id, choice: choice, attempt: attempt)) { await load() }
    }

    // MARK: Choices

    private var choices: some View {
        VStack(spacing: Space.sm) {
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: Space.sm), count: typeSize.isAccessibilitySize ? 2 : 4),
                      spacing: Space.sm) {
                ForEach(PreviewSettings.sizes, id: \.pixels) { size in
                    option(size.name, choice.with(pixels: size.pixels), on: choice.pixels == size.pixels)
                }
            }
            HStack(spacing: Space.sm) {
                ForEach(PreviewSettings.Format.allCases, id: \.self) { format in
                    option(format == .heic ? "HEIC" : "JPEG", choice.with(format: format), on: choice.format == format)
                }
            }
        }
        .padding(.horizontal, Space.lg)
    }

    private func option(_ name: String, _ settings: PreviewSettings, on: Bool) -> some View {
        Button { choice = settings } label: {
            VStack(spacing: 2) {
                Text(name).font(.subheadline.weight(.semibold))
                Text(made[settings].map { size(Int64($0.count)) } ?? " ").font(.caption2).opacity(0.7)
            }
            .frame(maxWidth: .infinity, minHeight: 44)
            .foregroundStyle(on ? .black : .white)
            .background(on ? Color.white : Color.white.opacity(0.12), in: RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    // MARK: Panes

    @ViewBuilder private func panes(_ original: (id: FileID, image: UIImage, bytes: Int64)) -> some View {
        let preview = shown.flatMap { $0.choice == choice ? $0.image : nil }
        let originalText = "Original · \(size(original.bytes))"
        let previewText = made[choice].map { "\(choice.name) · \(size(Int64($0.count)))" } ?? choice.name
        switch mode {
        case .stacked:
            VStack(spacing: Space.xs) {
                pane(original.image, originalText)
                    .overlay(alignment: .topLeading) { tag(originalText) }
                pane(preview, previewText)
                    .overlay(alignment: .topLeading) { tag(previewText) }
            }
        case .wipe:
            pane(original.image, originalText)
                .overlay {
                    GeometryReader { area in
                        pane(preview, previewText)
                            .mask(alignment: .trailing) { Rectangle().frame(width: area.size.width * (preview == nil ? 1 : 1 - wipe)) }
                        Rectangle().fill(.white).frame(width: 2).offset(x: area.size.width * wipe - 1)
                            .allowsHitTesting(false)
                        handle(area.size.width)
                            .position(x: area.size.width * wipe, y: area.size.height / 2)
                    }
                    .coordinateSpace(.named("wipe"))
                }
                .overlay(alignment: .topLeading) { tag(originalText) }
                .overlay(alignment: .topTrailing) { tag(previewText) }
        case .hold:
            pane(holding ? original.image : preview, holding ? originalText : previewText)
                .overlay(alignment: .topLeading) { tag(holding ? originalText : "\(previewText) · hold for original") }
                .onLongPressGesture(minimumDuration: .infinity, maximumDistance: .infinity, perform: {}, onPressingChanged: { holding = $0 })
                .accessibilityAction(named: holding ? "Show preview" : "Show original") { holding.toggle() }
        }
    }

    private func handle(_ width: CGFloat) -> some View {
        Image(systemName: "chevron.left.chevron.right").font(.footnote.weight(.bold)).foregroundStyle(.black)
            .frame(width: 44, height: 44)
            .background(.white, in: Circle())
            .gesture(DragGesture(coordinateSpace: .named("wipe")).onChanged { wipe = min(max($0.location.x / max(width, 1), 0), 1) })
            .accessibilityElement()
            .accessibilityLabel("Wipe position")
            .accessibilityValue(wipe.formatted(.percent.precision(.fractionLength(0))))
            .accessibilityAdjustableAction { wipe = min(max(wipe + ($0 == .increment ? 0.1 : -0.1), 0), 1) }
    }

    private func tag(_ text: String) -> some View {
        Text(text).font(.caption).foregroundStyle(.white)
            .padding(.horizontal, Space.md).padding(.vertical, Space.xs)
            .background(.black.opacity(0.6), in: Capsule())
            .padding(Space.md)
            .allowsHitTesting(false)
            .accessibilityHidden(true)
    }

    /// Every pane shares one zoom and position. No image yet means its preview is being made.
    private func pane(_ image: UIImage?, _ name: String) -> some View {
        Color.black
            .overlay {
                if let image {
                    // What is zoomed past the pane must not take touches from the controls around it.
                    Image(uiImage: image).resizable().scaledToFit().scaleEffect(zoom).offset(offset).allowsHitTesting(false)
                } else {
                    ProgressView("Making preview…")
                }
            }
            .clipped()
            .contentShape(Rectangle())
            .onGeometryChange(for: CGSize.self) { $0.size } action: {
                paneSize = $0
                offset = held(offset, at: zoom)
            }
            .simultaneousGesture(MagnifyGesture()
                .onChanged { value in
                    let start = zoomStart ?? zoom
                    zoomStart = start
                    setZoom(start * value.magnification)
                }
                .onEnded { _ in zoomStart = nil })
            .simultaneousGesture(DragGesture()
                .onChanged { value in
                    guard zoom > 1 else { return }
                    let start = dragStart ?? offset
                    dragStart = start
                    offset = held(CGSize(width: start.width + value.translation.width, height: start.height + value.translation.height), at: zoom)
                }
                .onEnded { _ in dragStart = nil })
            .onTapGesture(count: 2) {
                if zoom > 1 { zoom = 1; offset = .zero } else { setZoom(max(actualSize ?? 1, 2)) }
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(name)
            .accessibilityAddTraits(.isImage)
            .accessibilityZoomAction { setZoom($0.direction == .zoomIn ? zoom * 2 : zoom / 2) }
    }

    // MARK: Zoom

    private var pixels: CGSize? {
        original.map { CGSize(width: $0.image.size.width * $0.image.scale, height: $0.image.size.height * $0.image.scale) }
    }

    /// Points per pixel of the original when the whole photo fits its pane.
    private var fit: CGFloat? {
        guard let pixels, pixels.width > 0, pixels.height > 0, paneSize.width > 0, paneSize.height > 0 else { return nil }
        return min(paneSize.width / pixels.width, paneSize.height / pixels.height)
    }

    /// The zoom at which one pixel of the original is one pixel of the screen.
    private var actualSize: CGFloat? { fit.map { 1 / ($0 * displayScale) } }

    private func setZoom(_ new: CGFloat) {
        let next = min(max(new, 1), 20)
        let ratio = next / zoom
        zoom = next
        offset = held(CGSize(width: offset.width * ratio, height: offset.height * ratio), at: next)
    }

    /// The photo cannot be dragged out of its pane.
    private func held(_ offset: CGSize, at zoom: CGFloat) -> CGSize {
        guard let pixels, let fit else { return .zero }
        let x = max(0, (pixels.width * fit * zoom - paneSize.width) / 2)
        let y = max(0, (pixels.height * fit * zoom - paneSize.height) / 2)
        return CGSize(width: min(max(offset.width, -x), x), height: min(max(offset.height, -y), y))
    }

    // MARK: Loading

    private func load() async {
        error = nil
        none = false
        do {
            guard let photo else {
                // The newest photo until one is chosen.
                let newest = try await services.photos.newestPicture()
                if Task.isCancelled { return }
                if let newest { self.photo = newest } else { none = true }
                return
            }
            let choice = self.choice
            if original?.id != photo.id {
                original = nil
                shown = nil
                made = [:]
                zoom = 1
                offset = .zero
            }
            if made[choice] == nil || original == nil {
                let data = try await services.photos.compare(photo.id, as: choice)
                if original == nil {
                    let image = await decode(data.original)
                    if Task.isCancelled { return }
                    guard let image else { error = "Try another one."; return }
                    // The file's own size: what `compare` gives as the original is a rendering of it.
                    original = (photo.id, image, photo.size)
                }
                if Task.isCancelled { return }
                made[choice] = data.preview
            }
            let image = await decode(made[choice] ?? Data())
            if Task.isCancelled { return }
            guard let image else { made[choice] = nil; error = "Try another one."; return }
            shown = (choice, image)
            // The other choices, one at a time, for their sizes.
            let others = PreviewSettings.sizes.map { choice.with(pixels: $0.pixels) } + PreviewSettings.Format.allCases.map { choice.with(format: $0) }
            for other in others where made[other] == nil {
                let data = try? await services.photos.compare(photo.id, as: other)
                if Task.isCancelled { return }
                made[other] = data?.preview
            }
        } catch {
            // An encoder's own error is not a text for a person.
            if !Task.isCancelled { self.error = (error as? DriveError)?.text ?? "Try another one." }
        }
    }

    /// Decoded off the main thread, at no more than 4K on the long side.
    private func decode(_ data: Data) async -> UIImage? {
        guard let image = UIImage(data: data) else { return nil }
        let long = max(image.size.width, image.size.height) * image.scale
        guard long > 3840 else { return await image.byPreparingForDisplay() }
        let ratio = 3840 / long
        return await image.byPreparingThumbnail(ofSize: CGSize(width: image.size.width * ratio, height: image.size.height * ratio))
    }
}

/// The backed up photos, newest first, a day's page at a time.
private struct PhotoChooser: View {
    let choose: (FileItem) -> Void
    @Environment(\.services) private var services
    @Environment(\.dismiss) private var dismiss
    @Environment(\.theme) private var t
    @State private var items: [FileItem] = []
    @State private var days: [PhotoSection]?
    @State private var day = 0
    @State private var after: String?
    @State private var loading = false
    @State private var error: String?

    var body: some View {
        NavigationStack {
            List {
                ForEach(items) { item in
                    Button { choose(item) } label: { FileRow(item) }
                        .onAppear { if item.id == items.last?.id, error == nil { Task { await more() } } }
                }
                if let error {
                    ErrorLine(text: error)
                    Button("Try again") { Task { await more() } }
                } else if loading || days == nil {
                    ProgressView().frame(maxWidth: .infinity)
                } else if items.isEmpty {
                    Text("Back up a photo to compare its original with a preview.").foregroundStyle(t.textSecondary)
                }
            }
            .bbList(t)
            .navigationTitle("Choose photo")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
            }
        }
        .task { await more() }
    }

    private func more() async {
        guard !loading else { return }
        loading = true
        error = nil
        defer { loading = false }
        do {
            if days == nil { days = try await services.photos.sections() }
            guard let days else { return }
            // Enough rows to fill the screen, so the last one can ask for more.
            let target = items.count + 30
            while items.count < target, day < days.count, !Task.isCancelled {
                let page = try await services.photos.photos(days[day], after: after)
                items += page.items.filter { $0.kind == .image || $0.kind == .raw }
                after = page.next
                if page.next == nil { day += 1 }
            }
        } catch {
            self.error = error.words
        }
    }
}
