import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Files (`folder` nil) or one folder (0401, 0420, 0421).
struct FolderScreen: View {
    let folder: FileID?
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize

    @State private var list = Listing<Ask>()
    @State private var opener = Opener()
    @State private var version = 0
    /// What was chosen here; nil reads what is remembered for this folder.
    @State private var chosen: FolderView?
    @State private var selecting = false
    @State private var selection: Set<FileID> = []
    /// "Select all" while it reads the rest of the folder.
    @State private var selectingAll: Task<Void, Never>?
    @State private var pins: [FileItem] = []
    @State private var recent: [FileItem] = []
    @State private var trash: TrashSummary?
    /// This folder itself.
    @State private var here: FileItem?
    /// It was asked for, also when it did not open.
    @State private var asked = false
    @State private var ancestors: [FileItem] = []

    private struct Ask: Hashable { var sort: FileSort; var reversed: Bool; var foldersFirst: Bool }
    private struct LoadKey: Hashable { var ask: Ask; var version: Int }

    private var shownAs: FolderView {
        chosen ?? services.settings.folderView(folder) ?? FolderView(mode: services.settings.viewMode)
    }
    private var ask: Ask { Ask(sort: shownAs.sort, reversed: shownAs.reversed, foldersFirst: shownAs.foldersFirst) }
    private var grid: Bool { shownAs.mode == .grid }
    /// Set for a folder somebody else shares with this account.
    private var theirs: SharedFolderNote? { folder.flatMap(services.files.sharedWithMe) }
    /// The Backups root, a service's folder and somebody else's take nothing from here.
    private var readOnly: Bool { theirs != nil || here.map { $0.readOnly || $0.isBackupsRoot || $0.managedBy != nil } == true }
    /// A folder read and found empty (1106): a small title, and nothing to sort.
    private var bare: Bool { folder != nil && list.shown != nil && rows.isEmpty && list.next == nil }
    private var locked: Bool { list.failed?.kind == .locked }

    /// Files starts with Backups. It stays where it is: no rename, move or Trash, and it cannot be selected.
    private var backups: FileItem? {
        guard folder == nil, var item = list.items.first(where: { $0.isBackupsRoot })
        else { return nil }
        item.readOnly = true
        return item
    }
    private var rows: [FileItem] {
        guard let id = backups?.id else { return list.items }
        return list.items.filter { $0.id != id }
    }
    private var selectable: Set<FileID> { Set(rows.filter { !$0.readOnly }.map(\.id)) }
    private var allSelected: Bool { list.next == nil && !selection.isEmpty && selection == selectable }
    private var title: String {
        if selecting { return "\(selection.count) selected" }
        return folder == nil ? "Files" : here?.name ?? (asked && theirs != nil ? "Shared folder" : "")
    }

    var body: some View {
        Group {
            if let failed = list.failed {
                if failed.kind == .locked, let folder {
                    StatePage(symbol: "lock", title: "Locked",
                              text: "Tap to authenticate and open this folder. Files opened through the iOS Files app are not locked.",
                              action: ("Unlock", { opener.unlock(folder, services: services, router: router) { reload() } }))
                } else {
                    failurePage(failed) { reload() }
                }
            } else if list.shown == nil {
                SkeletonList()
            } else if grid {
                gridView
            } else {
                listView
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(t.surface)
        .navigationTitle(title)
        .toolbarTitleDisplayMode(bare ? .inline : .large)
        .toolbarTitleMenu { if folder != nil, !selecting { pathMenu } }
        .toolbar { toolbar }
        .navigationBarBackButtonHidden(selecting)
        .toolbarVisibility(selecting ? .hidden : .automatic, for: .tabBar)
        .safeAreaInset(edge: .bottom) { if selecting { BatchBar($selection, context: .drive) } }
        .refreshable { await refresh() }
        .task(id: LoadKey(ask: ask, version: version)) { await load() }
        .task(id: version) { await loadAround() }
        .task {
            for await changed in services.files.changes where changed == folder { version += 1 }
        }
        // Coming back from Trash or a folder: the counts may have changed without this folder changing.
        .onAppear { if list.shown != nil { version += 1 } }
    }

    // MARK: reading

    private func read(_ ask: Ask, after: String?) async throws -> Page<FileItem> {
        try await services.files.children(of: folder, sort: ask.sort, reversed: ask.reversed,
                                          foldersFirst: ask.foldersFirst, after: after)
    }

    private func load() async {
        let ask = ask
        // A read of its own: a newer change does not cancel it, and an older answer never replaces a newer one.
        _ = await Task { await list.load(ask, isCurrent: { ask == self.ask }) { try await read(ask, after: $0) } }.value
        if locked {
            stopSelecting()
        } else if selecting, !selection.isEmpty {
            // What was moved or trashed from the batch bar is gone: selection follows the list.
            selection.formIntersection(selectable)
            if selection.isEmpty { stopSelecting() }
        }
    }

    private func reload() {
        list.reset()
        version += 1
    }

    private func more() async { await list.more { try await read($0, after: $1) } }

    private func loadAround() async {
        pins = (try? await services.files.pins()) ?? pins
        if let folder {
            here = (try? await services.files.item(folder)) ?? here
            asked = true
            ancestors = (try? await services.files.path(folder)) ?? ancestors
        } else {
            if let newest = try? await services.files.recent() { recent = Array(newest.prefix(3)) }
            trash = (try? await services.files.trashSummary()) ?? trash
        }
    }

    private func refresh() async {
        do {
            try await services.files.refresh(folder: folder)
        } catch {
            router.fail(error)
        }
        version += 1
    }

    // MARK: actions

    private func open(_ item: FileItem) {
        opener.open(item, among: rows, trail: router.trail, services: services, router: router)
    }

    private func openBackups(_ item: FileItem) {
        if item.locked {
            opener.unlock(item.id, services: services, router: router) { router.push(.backups) }
        } else {
            router.push(.backups)
        }
    }

    private func show(_ change: (inout FolderView) -> Void) {
        var view = shownAs
        change(&view)
        chosen = view
        services.settings.setFolderView(folder, view)
    }

    private func stopSelecting() {
        // A "Select all" still reading must not select in the next round.
        selectingAll?.cancel()
        selectingAll = nil
        selecting = false
        selection = []
    }

    /// Select all means the whole folder, not only the pages read so far.
    private func selectAll() {
        if allSelected { return selection = [] }
        guard selectingAll == nil else { return }
        selectingAll = Task {
            while !Task.isCancelled, let cursor = list.next {
                await more()
                if list.next == cursor { break }
            }
            if Task.isCancelled { return }
            if list.next == nil { selection = selectable } else if let failed = list.moreFailed { router.failed(failed) }
            selectingAll = nil
        }
    }

    private func toggle(_ id: FileID) {
        if selection.remove(id) == nil { selection.insert(id) }
    }

    /// Files and the folders above belong to the Files tab, wherever this folder was opened; what somebody else shares
    /// to the Shared tab.
    private func jump(_ chain: [FileItem]) {
        let tab: AppTab = theirs == nil ? .files : .shared
        router.presented = []
        router.paths[tab] = chain.map { .folder($0.id) }
        router.tab = tab
    }

    // MARK: head

    @ViewBuilder private var pathMenu: some View {
        if theirs == nil {
            Button("Files", systemImage: "folder") { jump([]) }
        } else {
            Button("Shared", systemImage: "person.2") { jump([]) }
        }
        ForEach(ancestors) { above in
            Button(above.name, systemImage: "folder") { jump(Array(ancestors.prefix { $0.id != above.id }) + [above]) }
        }
        Divider()
        Button("Copy name", systemImage: "doc.on.doc") {
            UIPasteboard.general.string = here?.name
            router.toast("Folder name copied")
        }
    }

    @ToolbarContentBuilder private var toolbar: some ToolbarContent {
        if selecting {
            SelectionToolbar(allSelected: allSelected, selectAll: selectAll, done: stopSelecting)
        } else if !locked {
            if !bare {
                ToolbarItem(placement: .topBarTrailing) {
                    Button(grid ? "List view" : "Grid view", systemImage: grid ? "list.bullet" : "square.grid.2x2") {
                        show { $0.mode = grid ? .list : .grid }
                    }
                }
                ToolbarSpacer(.fixed, placement: .topBarTrailing)
                ToolbarItem(placement: .topBarTrailing) { sortMenu }
            }
            // A service's folder takes nothing, and nothing in it is moved or trashed.
            if !readOnly {
                if !rows.isEmpty {
                    ToolbarSpacer(.fixed, placement: .topBarTrailing)
                    ToolbarItem(placement: .topBarTrailing) {
                        Button("Select", systemImage: "checkmark.circle") { selecting = true }
                    }
                }
                ToolbarSpacer(.fixed, placement: .topBarTrailing)
                ToolbarItem(placement: .topBarTrailing) { plusMenu.guideAnchor(.add) }
            }
        }
    }

    /// 1520: the plus is a menu; each row opens its picker or card.
    private var plusMenu: some View {
        Menu("Add", systemImage: "plus") {
            AddRows { router.present(.add(folder, $0), trail: router.trail) }
        }
        .menuOrder(.fixed)
        .buttonStyle(.glassProminent).tint(t.accent).foregroundStyle(t.accentTextOn)
    }

    /// 0404. A choice re-sorts at once and the menu stays open.
    private var sortMenu: some View {
        let sort = shownAs.sort
        let order = switch sort {
        case .modified: ("Newest first", "Oldest first")
        case .size: ("Largest first", "Smallest first")
        case .name, .kind: ("A to Z", "Z to A")
        }
        return Menu("Sort", systemImage: "line.3.horizontal.decrease") {
            Group {
                Picker("Sort by", selection: Binding(get: { sort }, set: { new in show { ($0.sort, $0.reversed) = (new, false) } })) {
                    Text("Name").tag(FileSort.name)
                    Text("Date changed").tag(FileSort.modified)
                    Text("Size").tag(FileSort.size)
                    Text("Type").tag(FileSort.kind)
                }
                Picker("Order", selection: Binding(get: { shownAs.reversed }, set: { new in show { $0.reversed = new } })) {
                    Text(order.0).tag(false)
                    Text(order.1).tag(true)
                }
                Section {
                    Toggle("Folders first", isOn: Binding(get: { shownAs.foldersFirst }, set: { new in show { $0.foldersFirst = new } }))
                }
            }
            .pickerStyle(.inline)
            .menuActionDismissBehavior(.disabled)
        }
    }

    // MARK: content

    private var listView: some View {
        List(selection: $selection) {
            if !selecting { top.listRowSeparator(.hidden).selectionDisabled() }
            if let backups { backupsRow(backups) }
            ForEach(rows) { row($0) }
            if let next = list.next { MoreRow(cursor: next, failed: list.moreFailed, more: more).selectionDisabled() }
            if rows.isEmpty, list.next == nil {
                empty.modifier(MidScreen(on: folder != nil)).listRowSeparator(.hidden).selectionDisabled()
            }
            if let count { footer(count).listRowSeparator(.hidden, edges: .bottom).selectionDisabled() }
            if showsTrash { trashRow.selectionDisabled() }
        }
        .fileList(t)
        // The checks are black, not amber.
        .tint(selecting ? t.text : nil)
        .environment(\.editMode, .constant(selecting ? .active : .inactive))
    }

    private var gridView: some View {
        let backups = backups
        let others = (backups.map { [$0] } ?? []) + rows.filter { !isPicture($0) }
        let pictures = rows.filter(isPicture)
        let across = typeSize.isAccessibilitySize ? 2 : 3
        let columns = Array(repeating: GridItem(.flexible(), spacing: 2, alignment: .top), count: across)
        return ScrollView {
            LazyVStack(spacing: 2) {
                if !selecting { top.padding(.horizontal, 16) }
                LazyVGrid(columns: columns, spacing: 2) {
                    ForEach(others) { item in
                        tile(item, isBackups: item.id == backups?.id) {
                            // A square, taller only when large text needs it.
                            ZStack {
                                Color.clear.aspectRatio(1, contentMode: .fit)
                                FileTile(item)
                            }
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                            .background(Color(.secondarySystemBackground))
                        }
                    }
                }
                LazyVGrid(columns: columns, spacing: 2) {
                    ForEach(pictures) { item in tile(item) { FileTile(item) } }
                }
                if let next = list.next { MoreRow(cursor: next, failed: list.moreFailed, more: more) }
                if rows.isEmpty, list.next == nil { empty.modifier(MidScreen(on: folder != nil)) }
                if let count { footer(count) }
                if showsTrash { trashRow.padding(.horizontal, 16).padding(.top, Space.md) }
            }
        }
    }

    private func isPicture(_ item: FileItem) -> Bool {
        !item.isFolder && !item.locked && !item.sharedWithMe && [.image, .raw, .video, .svg].contains(item.kind)
    }

    @ViewBuilder private func row(_ item: FileItem) -> some View {
        if selecting {
            FileRow(item).selectionDisabled(item.readOnly)
        } else {
            // Offline a file says whether it can be opened, and is dimmed when it cannot (1108).
            let file = !services.system.online && !item.isFolder && !item.waitingUpload
            let away = file && item.offline != .ready
            let place = away ? "Needs a connection to open" : "On this iPhone"
            FileRow(item, in: .drive, subtitle: file ? "\(item.size.formatted(.byteCount(style: .file))) · \(place)" : nil) { open(item) }
                .opacity(away ? 0.5 : 1)
        }
    }

    @ViewBuilder private func backupsRow(_ item: FileItem) -> some View {
        let subtitle = "Photos, contacts, mail and more"
        if selecting {
            FileRow(item, subtitle: subtitle).opacity(0.4).selectionDisabled()
        } else {
            FileRow(item, in: .drive, subtitle: subtitle) { openBackups(item) }
        }
    }

    @ViewBuilder private func tile(_ item: FileItem, isBackups: Bool = false, @ViewBuilder content: () -> some View) -> some View {
        if selecting {
            let on = selection.contains(item.id)
            Button { toggle(item.id) } label: {
                content().overlay(alignment: .topLeading) {
                    if !item.readOnly {
                        Image(systemName: on ? "checkmark.circle.fill" : "circle")
                            .font(.title3)
                            .foregroundStyle(on ? t.text : t.textSecondary)
                            .background(.regularMaterial, in: Circle())
                            .padding(Space.sm)
                            .accessibilityHidden(true)
                    }
                }
            }
            .buttonStyle(.plain)
            .disabled(item.readOnly)
            .opacity(item.readOnly ? 0.4 : 1)
            .accessibilityAddTraits(on ? .isSelected : [])
        } else {
            let tap: @MainActor () -> Void = { if isBackups { openBackups(item) } else { open(item) } }
            Button(action: tap) { content() }
                .buttonStyle(.plain)
                .fileActions(item, in: .drive, open: tap)
        }
    }

    /// What stands above the files.
    @ViewBuilder private var top: some View {
        switch theirs {
        case .readOnly?: note("Someone shares this folder with you. You can open and download its files.")
        case .unreadable?: note("This folder's keys are unavailable, so its files can't be opened.")
        case nil: if let service = here?.managedBy { ServiceFolderNotice(service) }
        }
        if folder == nil, let load = services.files.firstLoad { FirstLoadStrip(load: load) }
        FolderNotices(root: folder == nil, empty: rows.isEmpty)
        // What the old app had and no frame draws.
        if folder == nil, !pins.isEmpty {
            strip("Pinned") {
                ForEach(pins) { pin in
                    Button(pin.name, systemImage: "folder") { open(pin) }.buttonStyle(.bordered).tint(t.text)
                }
            }
        }
        if folder == nil, !recent.isEmpty {
            strip("Recent") {
                ForEach(recent) { file in
                    Button { open(file) } label: { FileTile(file).frame(width: typeSize.isAccessibilitySize ? 200 : 104) }
                        .buttonStyle(.plain)
                }
            }
        }
    }

    private func note(_ text: String) -> some View {
        Text(text).font(.footnote).foregroundStyle(t.textSecondary).noteCard().noteRow()
    }

    private func strip(_ title: String, @ViewBuilder content: () -> some View) -> some View {
        VStack(alignment: .leading, spacing: Space.sm) {
            SectionHead(title).accessibilityAddTraits(.isHeader)
            ScrollView(.horizontal) {
                HStack(alignment: .top, spacing: Space.md) { content() }
            }
            .scrollIndicators(.hidden)
        }
    }

    /// The count after the last row of a long folder (0420b).
    private var count: Int? {
        guard folder != nil, let count = list.next == nil ? list.items.count : here?.itemCount, count >= 20 else { return nil }
        return count
    }

    private func footer(_ count: Int) -> some View {
        Text(selecting ? "\(selection.count.formatted()) of \(count.formatted()) selected" : counted(count))
            .font(.footnote).foregroundStyle(t.textSecondary)
            .frame(maxWidth: .infinity)
            .padding(.vertical, Space.sm)
    }

    /// An empty Trash does not show on an empty account.
    private var showsTrash: Bool {
        folder == nil && !selecting && !(rows.isEmpty && list.next == nil && trash?.count == 0)
    }

    private var trashRow: some View {
        Button { router.push(.trash) } label: {
            PlaceRow("Trash", symbol: "trash",
                     subtitle: trash.map { "\(counted($0.count)) · \($0.bytes.formatted(.byteCount(style: .file)))" }, chevron: true)
        }
        .buttonStyle(.plain)
        // A button keeps the insets of the row inside it to itself: the file rows' own.
        .listRowInsets(EdgeInsets(top: 10, leading: 16, bottom: 10, trailing: 16))
        .listRowSeparator(.hidden, edges: .bottom)
    }

    @ViewBuilder private var empty: some View {
        if theirs == nil, services.files.syncState == .reading {
            // The first read of a large account takes a while: nothing is called empty before it ends.
            ProgressView("Reading your files…").frame(maxWidth: .infinity).padding(.vertical, Space.xl)
        } else if readOnly {
            StatePage(symbol: "folder.fill", title: "Nothing here yet", text: "")
        } else {
            StatePage(symbol: "folder.fill", title: "Nothing here yet",
                      text: "Add files or photos. They're encrypted on this iPhone before they upload.",
                      amber: true, action: ("Add files", { router.present(.addMenu(folder), trail: router.trail) }))
        }
    }
}
