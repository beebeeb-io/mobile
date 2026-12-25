// Which part to use for what (frame). System first: tab bar, List/Section cards, menus, sheets, alerts.
//   Head: large navigationTitle, one ToolbarItem per round button with ToolbarSpacer(.fixed) between,
//     AddButton = the amber plus (0401), SelectionToolbar = Select all and Done while selecting (0403).
//   File list: List with .fileList(t); FileRow(item, in: context, open:) = tile, name, subtitle, more button,
//     menu and swipes (0401, 0402); FileRow(item) while selecting; FileTile = grid cell (0421, 0119).
//   PlaceRow = Backups, Trash (0401)
//   .fileActions(item, in:) menu on anything else · BatchBar (0403) · FolderPicker (0409) · NameCard (0410, 0417)
//   FileDetailsSheet (0411, 0413) · .protectedFolderMessage (0425)
//   BannerStack (0101-0106) is placed by Shell · router.toast(text, undo:) / router.fail(error, what, retry:) (0107-0109)
//   StatePage = empty or blocked (0114, 0117, 0120, 0121) · LoadView = loading, error, content
//   SettingsRow (0701) · SectionHead above a Section · ProgressCard, WordsField, NameField
//   .inkSwitch() on every switch · PillBar (0601, 0802) · ChoiceCard (radio card) · ServiceFolderNotice (0424)
//   GreenPill · BrandTile (amber "b") · NumberedSteps · QRCode · MoreRow (next page of a list)
//   Sheets.swift: ExportSheet, ShareSheet, TwoVersions (0429, 1526), .signOutQuestion(_:)
//   VersionHistorySheet (0413) · route: Route.opening(item, among:)
import BeebeebUIKit
import CoreImage.CIFilterBuiltins
import DriveCore
import SwiftUI

/// Something running: name, bar (nil = no measure yet), what is happening, and what can be done. Sits in a list row.
public struct ProgressCard<Actions: View>: View {
    @Environment(\.theme) private var t
    let title: String
    let value: Double?
    let state: String
    let actions: Actions
    public init(_ title: String, value: Double?, state: String, @ViewBuilder actions: () -> Actions) {
        self.title = title; self.value = value; self.state = state; self.actions = actions()
    }
    public var body: some View {
        VStack(alignment: .leading, spacing: Space.sm) {
            VStack(alignment: .leading, spacing: Space.sm) {
                Text(title).font(.body.weight(.medium)).lineLimit(2)
                Group {
                    // iOS does not animate a bar without a value: that would look stuck at nothing.
                    if let value { ProgressView(value: min(max(value, 0), 1)) } else { ProgressView() }
                }
                .tint(t.text)
                Text(state).font(.footnote).foregroundStyle(t.textSecondary)
            }
            .accessibilityElement(children: .combine)
            HStack(spacing: Space.md) { actions }
        }
        .padding(.vertical, Space.xs)
    }
}

/// The 12 words. `words` is indexed by position (0 to 11) in every mode; 
public struct WordsField: View {
    public enum Mode: Hashable, Sendable { case show, enter }
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    @FocusState private var focus: Int?
    @Binding var words: [String]
    let mode: Mode
    public init(_ words: Binding<[String]>, mode: Mode) { _words = words; self.mode = mode }

    private var columns: Int { typeSize.isAccessibilitySize ? 1 : 3 }

    /// Shown words stay out of screenshots and recordings.
    public var body: some View {
        if mode == .show { grid.screenshotProtected() } else { grid }
    }

    private var grid: some View {
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: columns), spacing: 8) {
            ForEach(0..<12, id: \.self) { cell($0) }
        }
        .privacySensitive()
    }

    @ViewBuilder private func cell(_ i: Int) -> some View {
        let box = HStack(spacing: Space.sm) {
            Text(verbatim: "\(i + 1)").font(.caption2.monospaced()).foregroundStyle(t.textTertiary).frame(minWidth: 18, alignment: .trailing)
            if mode == .show {
                Text(verbatim: word(i)).font(.callout.monospaced()).lineLimit(1).minimumScaleFactor(0.7)
                Spacer(minLength: 0)
            } else {
                TextField("", text: Binding(get: { word(i) }, set: { type($0, at: i) }))
                    .font(.subheadline.monospaced()).textInputAutocapitalization(.never).autocorrectionDisabled()
                    .focused($focus, equals: i)
                    .submitLabel(i == 11 ? .done : .next)
                    .onSubmit { focus = i < 11 ? i + 1 : nil }
                    .accessibilityLabel("Word \(i + 1)")
            }
        }
        .padding(.horizontal, 10).frame(maxWidth: .infinity, minHeight: 40)
        .background(t.field, in: RoundedRectangle(cornerRadius: Radius.xl))
        if mode == .show {
            box.accessibilityElement(children: .ignore).accessibilityLabel("Word \(i + 1): \(word(i))")
        } else {
            box
        }
    }

    private func word(_ i: Int) -> String { words.indices.contains(i) ? words[i] : "" }

    /// A pasted phrase spreads over the boxes; a space goes to the next one.
    private func type(_ text: String, at i: Int) {
        var all = words + Array(repeating: "", count: max(0, 12 - words.count))
        let parts = text.lowercased().split(whereSeparator: \.isWhitespace).map(String.init)
        if parts.count > 1, mode == .enter {
            let start = parts.count >= 12 ? 0 : i
            for (k, part) in parts.enumerated() where start + k < 12 { all[start + k] = part }
            focus = min(start + parts.count, 11)
        } else {
            all[i] = parts.first ?? ""
            if !all[i].isEmpty, text.last?.isWhitespace == true { focus = i < 11 ? i + 1 : nil }
        }
        words = all
    }
}

/// The name of a new or renamed item, in a Form section.
public struct NameField: View {
    @FocusState private var focused: Bool
    @Binding var name: String
    let check: (String) -> String?
    /// `check` gives the error text for a name, or nil.
    public init(_ name: Binding<String>, check: @escaping (String) -> String?) { _name = name; self.check = check }
    public var body: some View {
        TextField("Name", text: $name).autocorrectionDisabled().focused($focused).onAppear { focused = true }
        ErrorLine(text: check(name))
    }
}

/// The amber plus of a screen head: the one amber up there.
public struct AddButton: View {
    @Environment(\.theme) private var t
    let label: String
    let action: @MainActor () -> Void
    public init(_ label: String = "Add", action: @escaping @MainActor () -> Void) { self.label = label; self.action = action }
    public var body: some View {
        Button(label, systemImage: "plus", action: action)
            .buttonStyle(.glassProminent).tint(t.accent).foregroundStyle(t.accentTextOn)
    }
}

/// The head while selecting. The screen sets its title to "2 selected".
public struct SelectionToolbar: ToolbarContent {
    let allSelected: Bool
    let selectAll: @MainActor () -> Void
    let done: @MainActor () -> Void
    public init(allSelected: Bool, selectAll: @escaping @MainActor () -> Void, done: @escaping @MainActor () -> Void) {
        self.allSelected = allSelected; self.selectAll = selectAll; self.done = done
    }
    public var body: some ToolbarContent {
        ToolbarItem(placement: .topBarTrailing) { Button(allSelected ? "Deselect all" : "Select all", action: selectAll) }
        ToolbarSpacer(.fixed, placement: .topBarTrailing)
        ToolbarItem(placement: .topBarTrailing) {
            Button(action: done) { Text("Done").fontWeight(.semibold).foregroundStyle(Color(.systemBackground)) }
                .buttonStyle(.glassProminent).tint(Color(.label))
        }
    }
}

public extension View {
    /// A list of files: rows on the plain screen, no cards.
    func fileList(_ t: Theme) -> some View {
        listStyle(.plain).scrollContentBackground(.hidden).background(t.surface)
    }
}

/// The grey head above a card or a group of rows.
public struct SectionHead: View {
    @Environment(\.theme) private var t
    let text: String
    public init(_ text: String) { self.text = text }
    public var body: some View {
        Text(text).font(.footnote.weight(.semibold)).foregroundStyle(t.textSecondary).textCase(nil)
    }
}

/// A row in a card: tile, label, value, and a chevron (another screen) or an out arrow (a web page).
/// Without `action` it only says something (or sits inside your own Button or NavigationLink).
public struct SettingsRow: View {
    public enum Lead: Sendable { case inside, out }
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    @ScaledMetric(relativeTo: .body) private var side: CGFloat = 28
    let title: String
    let symbol: String?
    let detail: String?
    let value: String?
    let leads: Lead?
    let action: (@MainActor () -> Void)?
    public init(_ title: String, symbol: String? = nil, detail: String? = nil, value: String? = nil, leads: Lead? = .inside,
                action: (@MainActor () -> Void)? = nil) {
        self.title = title; self.symbol = symbol; self.detail = detail; self.value = value; self.leads = leads; self.action = action
    }
    public var body: some View {
        if let action { Button(action: action) { row }.tint(.primary) } else { row }
    }
    private var row: some View {
        HStack(spacing: Space.md) {
            if let symbol {
                Image(systemName: symbol).font(.footnote.weight(.semibold)).foregroundStyle(t.textTertiary)
                    .frame(width: side, height: side)
                    .background(t.tile, in: RoundedRectangle(cornerRadius: side / 4, style: .continuous))
                    .accessibilityHidden(true)
            }
            let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: 2)) : AnyLayout(HStackLayout(spacing: Space.sm))
            layout {
                VStack(alignment: .leading, spacing: 2) {
                    Text(title)
                    if let detail { Text(detail).font(.footnote).foregroundStyle(t.textSecondary) }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                if let value { Text(value).foregroundStyle(t.textSecondary) }
            }
            if let leads {
                Image(systemName: leads == .inside ? "chevron.forward" : "arrow.up.forward.square")
                    .font(.footnote.weight(.semibold)).foregroundStyle(Color(.tertiaryLabel)).accessibilityHidden(true)
            }
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }
}

public extension View {
    /// The app's one switch: black, and grey in dark so the white knob shows.
    func inkSwitch() -> some View { tint(Color.solid(light: 0x000000, dark: 0x8E8E93)) }
}

/// The filter pills over a list (0601, 0802): one is on, in ink.
public struct PillBar<ID: Hashable>: View {
    @Environment(\.theme) private var t
    let pills: [(id: ID, title: String)]
    let selected: ID
    let pick: @MainActor (ID) -> Void
    public init(_ pills: [(id: ID, title: String)], selected: ID, pick: @escaping @MainActor (ID) -> Void) {
        self.pills = pills; self.selected = selected; self.pick = pick
    }
    public var body: some View {
        ScrollView(.horizontal) {
            HStack(spacing: 6) {
                ForEach(pills, id: \.id) { pill in
                    let on = pill.id == selected
                    let button = Button { pick(pill.id) } label: {
                        Text(pill.title).font(.subheadline.weight(on ? .medium : .regular))
                    }
                    if on {
                        button.buttonStyle(.glassProminent).tint(Color(.label)).foregroundStyle(Color(.systemBackground))
                            .accessibilityAddTraits(.isSelected)
                    } else {
                        button.buttonStyle(.glass).foregroundStyle(t.textSecondary)
                    }
                }
            }
        }
        .scrollIndicators(.hidden)
        .scrollClipDisabled()
        .contentMargins(.horizontal, 16, for: .scrollContent)
    }
}

/// One of a few, as a card with a radio mark. In a list it brings its own row.
public struct ChoiceCard: View {
    @Environment(\.theme) private var t
    let title: String
    let detail: String
    let selected: Bool
    let action: @MainActor () -> Void
    public init(_ title: String, detail: String, selected: Bool, action: @escaping @MainActor () -> Void) {
        self.title = title; self.detail = detail; self.selected = selected; self.action = action
    }
    public var body: some View {
        let card = RoundedRectangle(cornerRadius: Radius.xl, style: .continuous)
        Button(action: action) {
            HStack(alignment: .top, spacing: Space.md) {
                Image(systemName: selected ? "largecircle.fill.circle" : "circle").font(.title3)
                    .foregroundStyle(selected ? t.text : Color(.tertiaryLabel)).accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).fontWeight(.semibold)
                    Text(detail).font(.footnote).foregroundStyle(t.textSecondary)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(14)
            .background(t.card, in: card)
            .overlay { card.strokeBorder(selected ? t.text : t.cardBorder, lineWidth: selected ? 2 : 1) }
            .contentShape(card)
        }
        .buttonStyle(.plain)
        // In from the row's own corners, which would cut the border.
        .listRowInsets(EdgeInsets(top: Space.xs, leading: Space.xs, bottom: Space.xs, trailing: Space.xs))
        .listRowSeparator(.hidden)
        .listRowBackground(Color.clear)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}

/// The line over a service's folder (0424, 0425), as a row of a list. `managedBy` is `FileItem.managedBy`.
public struct ServiceFolderNotice: View {
    @Environment(\.theme) private var t
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(Router.self) private var router
    let managedBy: String?
    let settings: (@MainActor () -> Void)?
    /// `settings` replaces the jump to the service's page in Settings.
    public init(_ managedBy: String?, settings: (@MainActor () -> Void)? = nil) {
        self.managedBy = managedBy; self.settings = settings
    }
    public var body: some View {
        let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: Space.sm))
            : AnyLayout(HStackLayout(spacing: Space.md))
        layout {
            Text("\(managedBy == "mail_backup" ? "Mail Backup" : "A Beebeeb service") manages this folder. You can open and download its files.")
                .font(.footnote).foregroundStyle(t.textSecondary)
                .frame(maxWidth: .infinity, alignment: .leading)
            Button {
                if let settings { settings() } else { router.openService(managedBy) }
            } label: {
                Text("Settings").font(.subheadline.weight(.medium))
            }
            .buttonStyle(.glass)
        }
        .padding(Space.md)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
        .listRowInsets(EdgeInsets(top: 2, leading: 16, bottom: 10, trailing: 16))
        .listRowSeparator(.hidden)
        .listRowBackground(Color.clear)
    }
}

extension Router {
    /// Settings, on the page of the service that manages a folder.
    func openService(_ managedBy: String?) {
        presented = []
        tab = .settings
        paths[.settings] = managedBy == "mail_backup" ? [.settingsPage(.backups), .mailBackup] : [.settingsPage(.backups)]
    }
}

/// A green state on a row: "On", "This iPhone".
public struct GreenPill: View {
    @Environment(\.theme) private var t
    let text: String
    public init(_ text: String) { self.text = text }
    public var body: some View {
        HStack(spacing: Space.xs) {
            Circle().fill(t.greenText).frame(width: 6, height: 6).accessibilityHidden(true)
            Text(text)
        }
        .font(.caption.weight(.semibold)).foregroundStyle(t.greenText)
        .padding(.horizontal, Space.sm).padding(.vertical, Space.xs)
        .background(t.greenTint, in: Capsule())
        .fixedSize()
    }
}

/// The amber "b", `side` points square.
public struct BrandTile: View {
    @Environment(\.theme) private var t
    let side: CGFloat
    public init(side: CGFloat) { self.side = side }
    public var body: some View {
        Text(verbatim: "b").font(.system(size: side * 2 / 3, weight: .heavy)).foregroundStyle(t.accentTextOn)
            .frame(width: side, height: side)
            .background(t.accent, in: RoundedRectangle(cornerRadius: side / 4, style: .continuous))
            .accessibilityHidden(true)
    }
}

/// Numbered steps, one list row each.
public struct NumberedSteps: View {
    @Environment(\.theme) private var t
    @ScaledMetric(relativeTo: .footnote) private var side: CGFloat = 24
    let texts: [String]
    public init(_ texts: [String]) { self.texts = texts }
    public var body: some View {
        ForEach(Array(texts.enumerated()), id: \.offset) { index, text in
            HStack(spacing: Space.md) {
                Text(verbatim: "\(index + 1)").font(.footnote.weight(.semibold))
                    .frame(minWidth: side, minHeight: side)
                    .background(t.tile, in: Circle())
                Text(text).font(.subheadline)
                Spacer(minLength: 0)
            }
            .accessibilityElement(children: .combine)
            .listRowSeparator(.hidden)
        }
    }
}

/// A QR code, dark on white also in dark mode so a scanner reads it. At most `side` points wide with its margin.
public struct QRCode: View {
    let data: Data
    let side: CGFloat
    let label: String
    @State private var image: CGImage?
    public init(_ data: Data, side: CGFloat = 280, label: String = "QR code") {
        self.data = data; self.side = side; self.label = label
    }
    public var body: some View {
        ZStack {
            if let image {
                Image(decorative: image, scale: 1).interpolation(.none).resizable().scaledToFit()
            } else {
                Color.clear.aspectRatio(1, contentMode: .fit)
            }
        }
        .padding(Space.md)
        .background(.white, in: RoundedRectangle(cornerRadius: Radius.xl))
        .frame(maxWidth: side)
        .privacySensitive()
        .accessibilityElement()
        .accessibilityLabel(label)
        .task(id: data) {
            let filter = CIFilter.qrCodeGenerator()
            filter.message = data
            image = filter.outputImage.flatMap { CIContext().createCGImage($0, from: $0.extent) }
        }
    }
}

/// The row under a list that reads the next page, and says why when it could not.
public struct MoreRow: View {
    let cursor: String
    let failed: String?
    let more: @MainActor () async -> Void
    public init(cursor: String, failed: String?, more: @escaping @MainActor () async -> Void) {
        self.cursor = cursor; self.failed = failed; self.more = more
    }
    public var body: some View {
        if let failed {
            VStack(alignment: .leading) {
                Text(failed).font(.footnote).foregroundStyle(.secondary)
                Button("Try again") { Task { await more() } }.buttonStyle(.borderless)
            }
        } else {
            ProgressView().frame(maxWidth: .infinity).task(id: cursor) { await more() }
        }
    }
}
