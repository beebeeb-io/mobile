import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// The Search tab (0801 to 0803): names across the whole drive.
struct SearchScreen: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t

    @State private var list = Listing<Ask>()
    @State private var opener = Opener()
    @State private var version = 0
    @State private var query = ""
    /// `query` after a short pause in typing.
    @State private var text = ""
    @State private var filter = SearchFilter.all
    @State private var searchOpen = false

    private struct Ask: Hashable { var text: String; var filter: SearchFilter }
    private struct LoadKey: Hashable { var ask: Ask; var version: Int }

    private var ask: Ask { Ask(text: text, filter: filter) }
    /// The pills in the frame's order; Videos is the old app's.
    private let pills: [(id: SearchFilter, title: String)] =
        [(.all, "All"), (.folders, "Folders"), (.photos, "Photos"), (.videos, "Videos"), (.documents, "Documents")]

    var body: some View {
        List {
            if text.isEmpty {
                recents
            } else {
                filters
                if let load = services.files.firstLoad { incomplete(load) }
                results
            }
        }
        .fileList(t)
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle("Search")
        .toolbarTitleDisplayMode(.large)
        .searchable(text: $query, isPresented: $searchOpen, prompt: "Search names")
        .searchPresentationToolbarBehavior(.avoidHidingContent)
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
        .onSubmit(of: .search) { remember() }
        .onChange(of: searchOpen) { _, open in if !open { (query, text, filter) = ("", "", .all) } }
        .task(id: query) { await settle() }
        .task(id: LoadKey(ask: ask, version: version)) { await load() }
        .task {
            for await _ in services.files.changes { version += 1 }
        }
        // The rest of the list has arrived: the results follow by themselves.
        .onChange(of: services.files.firstLoad == nil) { _, done in if done { version += 1 } }
    }

    private func settle() async {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty { try? await Task.sleep(for: .milliseconds(200)) }
        if Task.isCancelled { return }
        text = trimmed
        // The next search does not start with the last one's results.
        if trimmed.isEmpty {
            filter = .all
            list.reset()
        }
    }

    private func load() async {
        let ask = ask
        guard !ask.text.isEmpty else { return }
        await list.load(ask, isCurrent: { ask == self.ask }) {
            try await services.files.search(ask.text, filter: ask.filter, after: $0)
        }
    }

    private func more() async {
        await list.more { try await services.files.search($0.text, filter: $0.filter, after: $1) }
    }

    /// Recent searches stay on this iPhone: newest first, at most ten.
    private func remember() {
        let term = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !term.isEmpty else { return }
        let others = services.settings.recentSearches.filter { $0.caseInsensitiveCompare(term) != .orderedSame }
        services.settings.recentSearches = Array(([term] + others).prefix(10))
    }

    private func forget(_ term: String) {
        services.settings.recentSearches = services.settings.recentSearches.filter { $0 != term }
    }

    @ViewBuilder private var recents: some View {
        let terms = services.settings.recentSearches
        if !terms.isEmpty {
            SectionHead("Recent").accessibilityAddTraits(.isHeader).listRowSeparator(.hidden)
            ForEach(terms, id: \.self) { term in
                Button {
                    query = term
                    searchOpen = true
                } label: {
                    Label { Text(term) } icon: { Image(systemName: "magnifyingglass").foregroundStyle(t.textTertiary) }
                }
                .tint(.primary)
                .contextMenu { Button("Remove", systemImage: "trash", role: .destructive) { forget(term) } }
                .swipeActions { Button("Remove", role: .destructive) { forget(term) } }
            }
        }
        Text("Searches file and folder names on this iPhone, even offline. It doesn't look inside files.")
            .font(.footnote).foregroundStyle(t.textSecondary)
            .listRowSeparator(.hidden, edges: .bottom)
    }

    private var filters: some View {
        PillBar(pills, selected: filter) { filter = $0 }
            .listRowInsets(EdgeInsets())
            .listRowSeparator(.hidden)
    }

    private func incomplete(_ load: FirstLoad) -> some View {
        Text("\(Text("Still getting your files ready.").fontWeight(.semibold)) Results may be incomplete until the list has loaded: \(load.done.formatted()) of \(load.total.formatted()).")
            .font(.footnote).foregroundStyle(t.textSecondary)
            .noteCard()
            .noteRow()
    }

    @ViewBuilder private var results: some View {
        if let failed = list.failed {
            failurePage(failed) { list.reset(); version += 1 }.listRowSeparator(.hidden)
        } else if list.shown == nil || (list.shown != ask && list.items.isEmpty) {
            ProgressView().frame(maxWidth: .infinity).listRowSeparator(.hidden)
        } else {
            ForEach(list.items) { item in
                ResultRow(item: item, mark: list.shown?.text ?? "") {
                    remember()
                    opener.open(item, among: list.items, services: services, router: router)
                }
            }
            if let next = list.next { MoreRow(cursor: next, failed: list.moreFailed, more: more) }
            if list.items.isEmpty, list.next == nil {
                ContentUnavailableView {
                    Text("No results for “\(list.shown?.text ?? text)”")
                } description: {
                    Text("Check the spelling, or try fewer letters. Search only looks at names, not inside files.")
                }
                .modifier(MidScreen())
                .listRowSeparator(.hidden)
            }
        }
    }
}

/// A result, with where it is.
private struct ResultRow: View {
    let item: FileItem
    let mark: String
    let open: @MainActor () -> Void
    @Environment(\.services) private var services
    @State private var place: String?

    var body: some View {
        FileRow(item, in: .search, mark: mark, subtitle: subtitle, open: open)
            .task(id: item.parent) {
                guard let above = try? await services.files.path(item.id) else { return }
                place = above.isEmpty ? "Files" : above.map(\.name).joined(separator: " / ")
            }
    }

    private var subtitle: String? {
        guard let place else { return nil }
        let rest: [String?] = item.isFolder ? [item.itemCount.map(counted)]
            : [item.size.formatted(.byteCount(style: .file)), item.modified?.listText]
        return ([place] + rest.compactMap { $0 }).joined(separator: " · ")
    }
}
