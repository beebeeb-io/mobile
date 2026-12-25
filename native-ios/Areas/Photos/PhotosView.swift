import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// The timeline (0601): one grid section per day, pages of a day loaded as its cells appear.
struct PhotosView: View {
    private struct Day {
        var items: [FileItem]
        var next: String?
        var epoch: Int
    }
    /// One tile of the grid. Smaller is higher up: newer days first, then the place in the day.
    private struct Slot: Hashable, Comparable, Sendable {
        let day: Date
        let index: Int
        static func < (a: Slot, b: Slot) -> Bool { a.day == b.day ? a.index < b.index : a.day > b.day }
    }
    /// What gestures need to know about the tiles. Not observed: scrolling must not redraw.
    private final class Tiles {
        var visible: [Slot] = []
        /// Where each tile lies in the grid. Whose it is comes from `days`: a tile can get another photo without moving.
        var places: [Slot: CGRect] = [:]
        /// Where a drag began: the tile, what was selected then, and whether the drag adds or takes away.
        var drag: (from: Slot, before: Set<FileID>, adds: Bool)?
    }
    private struct Chip: Identifiable {
        let id: PhotoSource
        let title: String
        var locked = false
    }

    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.scenePhase) private var scene
    @Environment(\.theme) private var t
    @State private var source = PhotoSource.all
    /// Empty while there is only one source.
    @State private var chips: [Chip] = []
    /// The source another screen opened Photos on: it keeps its pill also when the list would not offer it.
    @State private var opened: PhotoSource?
    @State private var nothingChosen = false
    @State private var sections: [PhotoSection]?
    @State private var days: [Date: Day] = [:]
    @State private var totals: PhotoTotals?
    /// Goes up on every reload; a day with an older number is read again when it is on screen.
    @State private var epoch = 0
    /// Only the newest read of the sections counts.
    @State private var reads = 0
    @State private var busy: Set<Date> = []
    @State private var failed: String?
    @State private var denied = false
    @State private var limited = false
    @State private var selecting = false
    @State private var selection: Set<FileID> = []
    /// "3 photos · 42 MB" of what is checked. Counted when the checks change: a timeline can hold thousands.
    @State private var picked = ""
    /// Set while "Select all" reads the rest of the timeline.
    @State private var selectingAll: Task<Void, Never>?
    @State private var columns = 4
    @State private var tiles = Tiles()
    /// nil = no drag; else whether it selects (it began sideways) or scrolls.
    @GestureState private var sideways: Bool?
    private static let steps = [3, 4, 5, 7]

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                VStack(spacing: Space.sm) {
                    header
                    content
                }
            }
            .scrollDisabled(sideways == true)
            .onScrollTargetVisibilityChange(idType: Slot.self, threshold: 0.1) { tiles.visible = $0 }
            .refreshable {
                await loadChips()
                await reload()
            }
            .simultaneousGesture(MagnifyGesture().onEnded { pinch($0.magnification, proxy) })
            .toolbar { toolbar(proxy) }
        }
        .background(t.surface)
        .navigationTitle(selecting ? "\(selection.count.formatted()) selected" : "Photos")
        .navigationSubtitle(subtitle)
        .toolbarTitleDisplayMode(.large)
        .toolbarVisibility(selecting ? .hidden : .automatic, for: .tabBar)
        .safeAreaInset(edge: .bottom) {
            if selecting {
                // A batch action empties the selection when it is done: that ends selecting, and the grid is read again.
                BatchBar(Binding(get: { selection }, set: {
                    selection = $0
                    if $0.isEmpty {
                        done()
                        Task { await reload() }
                    }
                }), context: .photos)
                    .disabled(selectingAll != nil)
            }
        }
        .sensoryFeedback(.selection, trigger: selection)
        .onChange(of: selection) { picked = measure() }
        .onChange(of: sideways) { _, now in if now == nil { tiles.drag = nil } }
        .onAppear {
            let stored = services.settings.photoColumns
            columns = Self.steps.min { abs($0 - stored) < abs($1 - stored) } ?? 4
        }
        .onChange(of: router.photoSource, initial: true) {
            guard let asked = router.photoSource else { return }
            router.photoSource = nil
            opened = asked
            show(asked)
            Task { await loadChips() }
        }
        // These three also run on return from another tab.
        .task { await loadChips() }
        .task(id: source) { await reload() }
        .task { for await _ in services.photos.changes { await reload() } }
        .task(id: scene) {
            let access = try? await services.system.permission(.photos)
            (denied, limited) = (access == .denied, access == .limited)
        }
        // Photo sources, the viewer and the share card lie over this screen: it does not reappear when they close.
        // On another tab nothing is read: coming back does that.
        .onChange(of: router.presented.isEmpty) { _, closed in
            if closed && router.tab == .photos {
                Task {
                    await loadChips()
                    await reload()
                }
            }
        }
    }

    // MARK: head

    @ToolbarContentBuilder private func toolbar(_ proxy: ScrollViewProxy) -> some ToolbarContent {
        if selecting {
            SelectionToolbar(allSelected: allSelected, selectAll: selectAll, done: done)
        } else {
            ToolbarItem(placement: .topBarTrailing) {
                Menu("Grid size", systemImage: "square.grid.2x2") {
                    Picker("Photos across", selection: Binding(get: { columns }, set: { resize($0, proxy) })) {
                        ForEach(Self.steps, id: \.self) { step in
                            Text(step == 3 ? "3, larger" : step == 7 ? "7, smallest" : "\(step)").tag(step)
                        }
                    }
                    .pickerStyle(.inline)
                }
            }
            ToolbarSpacer(.fixed, placement: .topBarTrailing)
            ToolbarItem(placement: .topBarTrailing) {
                Button("Photo sources", systemImage: "slider.horizontal.3") { router.present(.photoSources) }
            }
            ToolbarSpacer(.fixed, placement: .topBarTrailing)
            ToolbarItem(placement: .topBarTrailing) {
                Button("Select", systemImage: "checkmark.circle") { selecting = true }
                    .disabled(sections?.isEmpty != false)
            }
        }
    }

    /// The totals of the source, or of what is selected.
    private var subtitle: String {
        if selecting { return selectingAll != nil ? "Selecting all…" : picked }
        guard let totals, sections?.isEmpty == false else { return "" }
        return Self.line(totals.photos, totals.videos, totals.bytes)
    }

    private func measure() -> String {
        if selection.isEmpty { return "" }
        var seen: Set<FileID> = []
        var videos = 0
        var bytes: Int64 = 0
        for day in days.values {
            for item in day.items where selection.contains(item.id) && seen.insert(item.id).inserted {
                if item.kind == .video { videos += 1 }
                bytes += item.size
            }
        }
        return seen.isEmpty ? "" : Self.line(seen.count - videos, videos, bytes)
    }

    private static func line(_ photos: Int, _ videos: Int, _ bytes: Int64) -> String {
        [photos > 0 ? "\(photos.formatted()) \(photos == 1 ? "photo" : "photos")" : nil,
         videos > 0 ? "\(videos.formatted()) \(videos == 1 ? "video" : "videos")" : nil,
         bytes.formatted(.byteCount(style: .file))].compactMap(\.self).joined(separator: " · ")
    }

    /// The listing line, the source pills and the backup strip.
    private var header: some View {
        VStack(spacing: Space.sm) {
            if let notice = services.photos.listingNotice {
                HStack(spacing: Space.sm) {
                    if notice.canRetry { Image(systemName: "icloud.slash").accessibilityHidden(true) } else { ProgressView() }
                    Text(notice.text).frame(maxWidth: .infinity, alignment: .leading)
                    if notice.canRetry {
                        Button("Retry") { Task { await reload() } }.accessibilityLabel("Retry loading your library")
                    }
                }
                .font(.footnote)
                .padding(.horizontal)
            }
            if !chips.isEmpty { pills }
            // An empty page that already says what to do about backup gets no second line about it.
            if !selecting, !(sections?.isEmpty == true && (denied || !services.backup.settings.photos)) {
                BackupStrip(denied: denied, limited: limited)
            }
        }
    }

    private var pills: some View {
        PillBar(chips.map { (id: $0.id, title: $0.title) }, selected: source) { id in
            if let chip = chips.first(where: { $0.id == id }) { choose(chip) }
        }
    }

    // MARK: content

    @ViewBuilder private var content: some View {
        if let sections, !sections.isEmpty {
            grid(sections)
        } else if sections != nil {
            // While the library is still being listed, the line on top says so.
            if services.photos.listingNotice == nil { centred(empty) }
        } else if let failed {
            centred(StatePage(symbol: "icloud.slash", title: "Could not load photos", text: failed,
                              action: ("Try again", { Task { await reload() } })))
        } else {
            LazyVGrid(columns: gridColumns, spacing: 2) {
                ForEach(0..<columns * 8, id: \.self) { _ in square }
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel("Loading photos")
        }
    }

    private func centred(_ page: some View) -> some View {
        page.containerRelativeFrame(.vertical) { height, _ in height * 0.7 }
    }

    /// 0115, 0116.
    private var empty: StatePage {
        if source != .all {
            let name = chips.first { $0.id == source }?.title ?? "this source"
            return StatePage(symbol: "photo.fill", title: "No photos yet",
                             text: "Your backed-up photos and videos from \(name) will appear here.")
        }
        if denied {
            return StatePage(symbol: "photo.fill", title: "Photo access is off",
                             text: "Allow Photos access in iOS Settings to back up your photos.", amber: true,
                             action: ("Open iOS Settings", { services.system.openSettings() }))
        }
        if nothingChosen {
            return StatePage(symbol: "photo.fill", title: "No photo sources chosen",
                             text: "Choose which devices and folders show here.",
                             action: ("Choose sources", { router.present(.photoSources) }))
        }
        var turnOn: (title: String, run: @MainActor () -> Void)?
        if !services.backup.settings.photos { turnOn = ("Turn on photo backup", { router.openBackups() }) }
        return StatePage(symbol: "photo.fill", title: "No photos yet", text: "Your backed-up photos and videos will appear here.",
                         amber: true, action: turnOn)
    }

    private var gridColumns: [GridItem] { Array(repeating: GridItem(.flexible(), spacing: 2), count: columns) }
    private var square: some View { Rectangle().fill(t.tile).aspectRatio(1, contentMode: .fit) }

    private func grid(_ sections: [PhotoSection]) -> some View {
        LazyVGrid(columns: gridColumns, spacing: 2) {
            ForEach(sections) { dayGrid($0) }
        }
        .scrollTargetLayout()
        .simultaneousGesture(dragSelect, isEnabled: selecting && selectingAll == nil)
        // Outside the gesture: a named space is only found from inside it.
        .coordinateSpace(.named("grid"))
    }

    private func dayGrid(_ section: PhotoSection) -> some View {
        let day = days[section.day]
        // Once a day is read to its end, what was read is the count.
        let count: Int = if let day, day.epoch == epoch, day.next == nil { day.items.count } else { section.count }
        return Section {
            ForEach((0..<count).lazy.map { Slot(day: section.day, index: $0) }, id: \.self) { slot in
                tile(item(at: slot), at: slot)
                    .task(id: [epoch, day?.epoch ?? -1, day?.items.count ?? 0]) { fill(section, slot.index) }
            }
        } header: {
            Text(Self.title(section.day)).font(.subheadline.weight(.semibold))
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal).padding(.top, 10).padding(.bottom, 6)
                .accessibilityAddTraits(.isHeader)
        }
    }

    /// "Today", "Yesterday", the weekday this week, else "12 October".
    private static func title(_ date: Date) -> String {
        let calendar = Calendar.current
        if calendar.isDateInToday(date) { return "Today" }
        if calendar.isDateInYesterday(date) { return "Yesterday" }
        let style = Date.FormatStyle(locale: Locale(identifier: "en_GB"))
        let ago = calendar.dateComponents([.day], from: calendar.startOfDay(for: date), to: calendar.startOfDay(for: .now)).day ?? 99
        if ago > 0, ago < 7 { return date.formatted(style.weekday(.wide)) }
        let day = style.day().month(.wide)
        return date.formatted(calendar.isDate(date, equalTo: .now, toGranularity: .year) ? day : day.year())
    }

    @ViewBuilder private func tile(_ item: FileItem?, at slot: Slot) -> some View {
        if let item {
            let selected = selection.contains(item.id)
            FileThumbnail(item, size: .tile)
                .overlay(alignment: .bottomTrailing) { mark(item, selected: selected) }
                .contentShape(Rectangle())
                .onTapGesture { tap(item) }
                .onLongPressGesture {
                    selecting = true
                    selection.insert(item.id)
                }
                .onGeometryChange(for: CGRect.self) { $0.frame(in: .named("grid")) } action: { tiles.places[slot] = $0 }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(label(item))
                .accessibilityAddTraits(selected ? [.isButton, .isSelected] : .isButton)
                .accessibilityAction { tap(item) }
                .accessibilityAction(named: selected ? "Deselect" : "Select") {
                    selecting = true
                    selection.formSymmetricDifference([item.id])
                }
        } else {
            square.accessibilityHidden(true)
        }
    }

    /// The corner of a tile: the check while selecting, else still uploading or a video's length.
    @ViewBuilder private func mark(_ item: FileItem, selected: Bool) -> some View {
        if selecting {
            Image(systemName: "checkmark").font(.caption.weight(.bold))
                .foregroundStyle(selected ? Color(.systemBackground) : .clear)
                .frame(width: 22, height: 22)
                .background(selected ? Color(.label) : .clear, in: Circle())
                .overlay { Circle().strokeBorder(.white, lineWidth: 2) }
                .shadow(color: .black.opacity(0.3), radius: 2)
                .padding(5)
        } else if item.waitingUpload {
            Image(systemName: "arrow.up").font(.caption.weight(.bold)).foregroundStyle(.white)
                .frame(width: 20, height: 20)
                .background(.black.opacity(0.55), in: Circle())
                .padding(5)
        } else if item.kind == .video {
            Group {
                if let length = item.duration {
                    Text(Duration.seconds(length), format: .time(pattern: length < 3600 ? .minuteSecond : .hourMinuteSecond))
                } else {
                    Image(systemName: "play.fill")
                }
            }
            .font(.caption2.weight(.semibold)).foregroundStyle(.white)
            .shadow(color: .black.opacity(0.6), radius: 2)
            .padding(5)
        }
    }

    private func label(_ item: FileItem) -> String {
        let video = item.kind == .video
        let length = video ? item.duration.map { Duration.seconds($0).formatted(.units(width: .wide)) } : nil
        let parts: [String?] = [video ? "Video" : "Photo", item.name, length, item.locked ? "locked" : nil,
                                item.waitingUpload ? "still uploading" : nil]
        return parts.compactMap(\.self).joined(separator: ", ")
    }

    // MARK: grid size

    private func pinch(_ scale: CGFloat, _ proxy: ScrollViewProxy) {
        let move = scale < 0.5 ? 2 : scale < 0.85 ? 1 : scale > 1.8 ? -2 : scale > 1.18 ? -1 : 0
        let at = Self.steps.firstIndex(of: columns) ?? 1
        resize(Self.steps[min(max(at + move, 0), Self.steps.count - 1)], proxy)
    }

    private func resize(_ next: Int, _ proxy: ScrollViewProxy) {
        guard next != columns else { return }
        let top = tiles.visible.min()
        tiles.places = [:]
        withAnimation { columns = next }
        services.settings.photoColumns = next
        // The photo at the top stays at the top. At the very start there is nothing to keep.
        if let top, top.index > 0 || top.day != sections?.first?.day {
            Task { proxy.scrollTo(top, anchor: .top) }
        }
    }

    // MARK: selecting

    private func tap(_ item: FileItem) {
        if selecting { selection.formSymmetricDifference([item.id]) } else { open(item) }
    }

    /// A drag that starts sideways selects everything between where it began and where the finger is; up and down scrolls.
    private var dragSelect: some Gesture {
        DragGesture(minimumDistance: 10, coordinateSpace: .named("grid"))
            .updating($sideways) { value, state, _ in
                if state == nil { state = abs(value.translation.width) > abs(value.translation.height) }
            }
            .onChanged { value in
                guard abs(value.translation.width) > abs(value.translation.height) || tiles.drag != nil, sideways != false else { return }
                if tiles.drag == nil {
                    guard let first = slot(at: value.startLocation), let id = item(at: first)?.id else { return }
                    tiles.drag = (first, selection, !selection.contains(id))
                }
                guard let drag = tiles.drag, let to = slot(at: value.location) else { return }
                let ids = ids(min(drag.from, to)...max(drag.from, to))
                selection = drag.adds ? drag.before.union(ids) : drag.before.subtracting(ids)
            }
    }

    private func item(at slot: Slot) -> FileItem? {
        guard let items = days[slot.day]?.items, slot.index < items.count else { return nil }
        return items[slot.index]
    }

    /// The tile under a point. Only tiles in sight count: one that has scrolled away can still have its old place.
    private func slot(at point: CGPoint) -> Slot? {
        let shown = tiles.visible.isEmpty ? Array(tiles.places.keys) : tiles.visible
        return shown.first { tiles.places[$0]?.contains(point) == true && item(at: $0) != nil }
    }

    /// What lies between two tiles. A range runs from its newest day down to its oldest.
    private func ids(_ range: ClosedRange<Slot>) -> Set<FileID> {
        var found: Set<FileID> = []
        for section in sections ?? [] where section.day <= range.lowerBound.day && section.day >= range.upperBound.day {
            for (index, item) in (days[section.day]?.items ?? []).enumerated()
            where range.contains(Slot(day: section.day, index: index)) {
                found.insert(item.id)
            }
        }
        return found
    }

    private var allSelected: Bool {
        let count = (sections ?? []).reduce(0) { $0 + $1.count }
        return count > 0 && selection.count >= count
    }

    /// Reads the whole timeline first: "all" is not just what has been scrolled past.
    private func selectAll() {
        guard selectingAll == nil else { return }
        if allSelected { return selection = [] }
        let from = source, asked = epoch, all = sections ?? []
        selectingAll = Task {
            do {
                var ids: Set<FileID> = []
                for section in all {
                    var items: [FileItem] = []
                    var next: String?
                    repeat {
                        let page = try await services.photos.photos(section, from: from, after: next)
                        try Task.checkCancellation()
                        items += page.items
                        next = page.next == next ? nil : page.next
                    } while next != nil
                    days[section.day] = Day(items: items, next: nil, epoch: asked)
                    ids.formUnion(items.map(\.id))
                }
                selection = ids
            } catch {
                if Task.isCancelled { return }
                router.fail(error, "Couldn't select everything.")
            }
            selectingAll = nil
        }
    }

    private func done() {
        selectingAll?.cancel()
        selectingAll = nil
        selecting = false
        selection = []
    }

    // MARK: reading

    /// The viewer gets the photos around the one tapped, from the unbroken run of loaded ones: it never swipes over a gap.
    private func open(_ item: FileItem) {
        var run: [FileItem] = []
        for section in sections ?? [] {
            let day = days[section.day]
            run += day?.items ?? []
            if day == nil || day?.next != nil {
                if run.contains(where: { $0.id == item.id }) { break }
                run = []
            }
        }
        guard let at = run.firstIndex(where: { $0.id == item.id }) else { return }
        router.cover(.preview(Array(run[max(0, at - 12)..<min(run.count, at + 13)]), start: item.id))
    }

    /// A locked folder asks for Face ID or the password before its pill shows anything.
    private func choose(_ chip: Chip) {
        guard chip.locked, chip.id != source, case .folder(let id) = chip.id else { return show(chip.id) }
        Task {
            do {
                guard try await services.files.unlock(id) else { return }
                show(chip.id)
                await loadChips()
            } catch { router.fail(error) }
        }
    }

    private func show(_ new: PhotoSource) {
        guard new != source else { return }
        // Totals and checks belong to the source that is left.
        selectingAll?.cancel()
        selectingAll = nil
        selection = []
        source = new
        sections = nil
        totals = nil
        days = [:]
        busy = []
        tiles.places = [:]
        failed = nil
    }

    /// All, then one pill per device and folder, when there is more than one. A read that fails keeps them as they were.
    private func loadChips() async {
        guard let roll = try? await services.photos.cameraRoll(), let folders = try? await services.photos.sources() else { return }
        var found = roll.devices.filter { roll.enabled && roll.selected?.contains($0.id) != false }
            .map { Chip(id: .folder($0.id), title: $0.name) }
        for id in folders where !found.contains(where: { $0.id == .folder(id) }) {
            do {
                let item = try await services.files.item(id)
                found.append(Chip(id: .folder(id), title: item.name, locked: item.locked))
            } catch let error as DriveError where error.kind == .notFound {
                // A folder that is gone gets no pill. Photo sources still lists it, to turn it off.
            } catch {
                let locked = (error as? DriveError)?.kind == .locked
                found.append(Chip(id: .folder(id), title: locked ? "Locked folder" : "Folder", locked: locked))
            }
        }
        nothingChosen = found.isEmpty && !roll.devices.isEmpty
        if case .folder(let id) = opened, !found.contains(where: { $0.id == .folder(id) }) {
            var name = roll.devices.first { $0.id == id }?.name
            if name == nil { name = try? await services.files.item(id).name }
            found.append(Chip(id: .folder(id), title: name ?? "Folder"))
        }
        guard !Task.isCancelled else { return }
        // A locked source shows nothing under All, so its pill is there also when it is the only one.
        chips = found.count > 1 || found.contains { $0.locked || $0.id == opened } ? [Chip(id: .all, title: "All")] + found : []
        // A pill that is no longer offered counts as All.
        if !chips.contains(where: { $0.id == source }) { show(.all) }
    }

    private func reload() async {
        reads += 1
        let mine = reads, asked = source
        if sections == nil { failed = nil }
        do {
            let found = try await services.photos.sections(asked)
            guard mine == reads, asked == source else { return }
            sections = found
            if found.isEmpty { done() }
            epoch += 1
            failed = nil
        } catch {
            // Leaving the tab cancels the read; that is not an error to show.
            guard mine == reads, asked == source, !Task.isCancelled else { return }
            if sections == nil { failed = error.words ?? "" } else { router.fail(error) }
            return
        }
        // No totals, no line.
        let sums = try? await services.photos.totals(asked)
        if mine == reads, asked == source { totals = sums }
    }

    /// Reads a day on until the cell at `index` has its photo.
    private func fill(_ section: PhotoSection, _ index: Int) {
        let day = days[section.day]
        let current = day?.epoch == epoch
        if let day, current, index < day.items.count || day.next == nil { return }
        guard busy.insert(section.day).inserted else { return }
        let asked = epoch, from = source
        let had = day?.items.count ?? 0
        // Not the cell's own task: scrolling the cell away must not cancel the page.
        Task {
            defer { busy.remove(section.day) }
            var items = current ? day?.items ?? [] : []
            var next = current ? day?.next : nil
            do {
                repeat {
                    let page = try await services.photos.photos(section, from: from, after: next)
                    // The pill changed meanwhile: these belong to a grid that is gone.
                    guard from == source else { return }
                    items += page.items
                    next = page.next == next ? nil : page.next
                    // A day read before is not cut short while it is read again.
                    if next == nil || items.count >= had { days[section.day] = Day(items: items, next: next, epoch: asked) }
                } while next != nil && items.count < max(index + 1, had)
            } catch {
                if from == source { router.fail(error) }
            }
        }
    }
}

private extension Router {
    /// Settings, then Backups (0737).
    func openBackups() {
        tab = .settings
        paths[.settings] = [.settingsPage(.backups)]
    }
}

/// What backup is doing, in one line (0601). It leads to Backups.
private struct BackupStrip: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    let denied: Bool
    let limited: Bool

    private var line: (symbol: String, title: String, detail: String?) {
        let status = services.backup.status, settings = services.backup.settings
        if !settings.photos { return ("pause.circle", "Photo backup is off", nil) }
        if denied { return ("exclamationmark.circle", "Photo access is off", "Open iOS Settings") }
        if !services.system.online { return ("wifi.slash", "Backup paused", "No connection") }
        let busy = "arrow.triangle.2.circlepath"
        let summary = services.backup.summary
        switch summary {
        case .uploading: return (busy, summary.title, settings.wifiOnly ? "Wi-Fi" : nil)
        case .noAccess: return ("exclamationmark.circle", "Photo access is off", "Open iOS Settings")
        case .scanning: return (busy, "Checking backup…", nil)
        case .waitingForWifi: return ("wifi", "Backup paused", "Waiting for Wi-Fi")
        case .paused: return ("pause.circle", "Backup paused", status.blocked)
        case .blocked: return ("exclamationmark.circle", "Backup paused", status.blocked ?? "Can't check backup, retrying")
        case .failed: return ("exclamationmark.circle", summary.title, nil)
        case .waiting, .off: return ("arrow.up.circle", "Photo backup is on", status.lastBackup?.listText)
        case .done:
            let any = status.total > 0, all = limited || settings.albums != nil ? "Selected photos backed up" : "All photos backed up"
            return (any ? "checkmark.circle" : "arrow.up.circle", any ? all : "Photo backup is on",
                    status.lastBackup?.listText)
        }
    }

    var body: some View {
        let line = line
        Button {
            if denied && services.backup.settings.photos { services.system.openSettings() } else { router.openBackups() }
        } label: {
            HStack(spacing: Space.md) {
                Image(systemName: line.symbol).foregroundStyle(t.textSecondary).accessibilityHidden(true)
                Text("\(Text(line.title).fontWeight(.semibold))\(Text(line.detail.map { " · \($0)" } ?? "").foregroundStyle(t.textSecondary))")
                    .font(.subheadline)
                    .frame(maxWidth: .infinity, alignment: .leading)
                Image(systemName: "chevron.forward").font(.footnote.weight(.semibold)).foregroundStyle(t.textTertiary)
                    .accessibilityHidden(true)
            }
            .padding(Space.md)
            .frame(minHeight: 44)
            .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .padding(.horizontal)
    }
}
