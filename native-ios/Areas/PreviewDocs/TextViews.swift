import BeebeebUIKit
import DriveKit
import SwiftUI
import UIKit
import WebKit

private func lines(_ text: String) -> [Substring] { text.split(omittingEmptySubsequences: false, whereSeparator: \.isNewline) }

/// The system text view with everything that rewrites typing switched off: a curly quote would break code.
struct PlainTextEditor: UIViewRepresentable {
    @Binding var text: String
    /// Dims the Markdown marks.
    let markdown: Bool
    let caret: Color

    /// The keyboard comes up with the editor.
    private final class Focused: UITextView {
        private var asked = false
        override func didMoveToWindow() {
            super.didMoveToWindow()
            if window != nil && !asked {
                asked = true
                becomeFirstResponder()
            }
        }
    }

    final class Coordinator: NSObject, UITextViewDelegate, NSTextStorageDelegate {
        var text: Binding<String>
        init(_ text: Binding<String>) { self.text = text }
        func textViewDidChange(_ view: UITextView) { text.wrappedValue = view.text }

        private static let marks = try? NSRegularExpression(pattern: #"^[ \t]*(#{1,6}|[-*+>]|\d+\.)(?= )"#, options: .anchorsMatchLines)

        /// Only the paragraphs that changed, so a long file stays quick to type in.
        func textStorage(_ storage: NSTextStorage, didProcessEditing actions: NSTextStorage.EditActions, range: NSRange, changeInLength: Int) {
            guard actions.contains(.editedCharacters) else { return }
            let lines = (storage.string as NSString).paragraphRange(for: range)
            storage.addAttribute(.foregroundColor, value: UIColor.label, range: lines)
            Self.marks?.enumerateMatches(in: storage.string, range: lines) { match, _, _ in
                if let mark = match?.range(at: 1) { storage.addAttribute(.foregroundColor, value: UIColor.secondaryLabel, range: mark) }
            }
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator($text) }

    func makeUIView(context: Context) -> UITextView {
        let view = Focused()
        view.tintColor = UIColor(caret)
        view.delegate = context.coordinator
        if markdown { view.textStorage.delegate = context.coordinator }
        view.font = UIFontMetrics(forTextStyle: .callout).scaledFont(for: .monospacedSystemFont(ofSize: 16, weight: .regular))
        view.adjustsFontForContentSizeCategory = true
        view.textColor = .label
        view.backgroundColor = .clear
        view.autocorrectionType = .no
        view.autocapitalizationType = .none
        view.spellCheckingType = .no
        view.smartQuotesType = .no
        view.smartDashesType = .no
        view.smartInsertDeleteType = .no
        view.keyboardDismissMode = .interactive
        // With the text view's own 5 points this lines the text up with the line above it.
        view.textContainerInset = UIEdgeInsets(top: 8, left: 11, bottom: 8, right: 11)
        view.accessibilityLabel = "File contents editor"
        view.text = text
        return view
    }

    func updateUIView(_ view: UITextView, context: Context) {
        context.coordinator.text = $text
        if view.text != text { view.text = text }
    }
}

/// Numbered, coloured lines; long ones wrap or scroll sideways. The first 500 only (the web's rule).
struct SourceView: View {
    let text: String
    let ext: String
    let numbered: Bool
    let wrap: Bool
    /// Set when `text` is only the start of the file.
    let total: Int?
    @Environment(\.theme) private var t
    @State private var pieces: [Piece] = []
    @State private var more: Int?
    @State private var longest = 0
    /// What VoiceOver reads: the text shown, as one.
    @State private var spoken = ""
    @ScaledMetric(relativeTo: .footnote) private var digit: CGFloat = 8.2

    private nonisolated static let limit = 500

    /// A line, or a part of a very long one (minified JSON): one huge `Text` stalls or stays blank.
    private struct Piece: Identifiable, Sendable {
        let id: Int
        let line: Int
        let first: Bool
        let text: AttributedString
    }

    private struct Split: Sendable {
        let pieces: [Piece]
        let longest: Int
        let more: Int?
        let spoken: String
    }

    /// Colouring a minified file can take seconds: never on the main thread.
    private nonisolated static func split(_ text: String, _ ext: String, total: Int?) -> Split {
        let all = lines(text.hasSuffix("\n") ? String(text.dropLast()) : text)
        var syntax = Syntax(ext)
        var result: [Piece] = []
        var long = 0
        for (index, line) in all.prefix(limit).enumerated() {
            var rest = line
            var first = true
            repeat {
                let part = rest.prefix(4000)
                long = max(long, part.count)
                result.append(Piece(id: result.count, line: index + 1, first: first, text: syntax.colour(part)))
                rest = rest[part.endIndex...]
                first = false
            } while !rest.isEmpty
        }
        let count = total ?? all.count
        let more = count > min(all.count, limit) ? count : nil
        return Split(pieces: result, longest: long, more: more, spoken: all.prefix(limit).joined(separator: "\n")
            + (more.map { "\nShowing the first \(min(all.count, limit)) of \($0) lines" } ?? ""))
    }

    var body: some View {
        let gutter = numbered ? digit * CGFloat(String(pieces.last?.line ?? 1).count) : 0
        GeometryReader { space in
            ScrollView(wrap ? [.vertical] : [.horizontal, .vertical]) {
                LazyVStack(alignment: .leading, spacing: 2) {
                    ForEach(pieces) { piece in
                        HStack(alignment: .firstTextBaseline, spacing: 10) {
                            if numbered {
                                Text(verbatim: piece.first ? "\(piece.line)" : "")
                                    .foregroundStyle(.tertiary)
                                    .frame(width: gutter, alignment: .trailing)
                                    .accessibilityHidden(true)
                            }
                            Text(piece.text)
                                .textSelection(.enabled)
                                .fixedSize(horizontal: !wrap, vertical: true)
                        }
                    }
                }
                .font(.footnote.monospaced())
                .padding()
                // A lazy stack only knows the rows on screen: a fixed-width font gives the width of all of them.
                .frame(width: wrap ? space.size.width : max(space.size.width, CGFloat(longest) * digit + gutter + 44), alignment: .leading)
            }
            .defaultScrollAnchor(.topLeading)
            // Under the lines, not after line 500 where nobody sees it.
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if let more {
                    Text("Showing the first \(min(Self.limit, pieces.last?.line ?? 0)) of \(more) lines")
                        .font(.footnote)
                        .foregroundStyle(t.textSecondary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 8)
                        .background(.bar)
                }
            }
        }
        .accessibilityRepresentation { Text(verbatim: spoken) }
        .task(id: text) {
            let (text, ext, total) = (text, ext, total)
            let split = await Task.detached(priority: .userInitiated) { Self.split(text, ext, total: total) }.value
            if Task.isCancelled { return }
            (pieces, longest, more, spoken) = (split.pieces, split.longest, split.more, split.spoken)
        }
    }
}

/// A CSV or TSV file as a table, the first 2,000 rows.
struct CSVTable {
    static let limit = 2000
    let header: [String]
    let rows: [[String]]
    let widths: [Int]
    let numeric: [Bool]
    let total: Int
    /// "Comma-separated · 6 columns"
    let shape: String

    /// Comma, semicolon or tab: whichever the first line has most of.
    static func delimiter(_ text: String, tabs: Bool) -> Character {
        if tabs { return "\t" }
        let first = text.prefix { !$0.isNewline }
        return [",", ";", "\t"].max { a, b in first.filter { $0 == a }.count < first.filter { $0 == b }.count } ?? ","
    }

    /// Quoted fields may hold the delimiter, quotes doubled, and line breaks. Keeps at most `keep` rows but counts all.
    static func read(_ text: String, _ delimiter: Character, keep: Int) -> (rows: [[String]], total: Int) {
        var rows: [[String]] = []
        var row: [String] = []
        var field = ""
        var quoted = false
        var total = 0
        var index = text.startIndex
        func endRow() {
            row.append(field)
            field = ""
            if row != [""] {
                total += 1
                if rows.count < keep { rows.append(row) }
            }
            row = []
        }
        while index < text.endIndex {
            let c = text[index]
            index = text.index(after: index)
            if quoted {
                if c != "\"" {
                    field.append(c)
                } else if index < text.endIndex, text[index] == "\"" {
                    field.append(c)
                    index = text.index(after: index)
                } else {
                    quoted = false
                }
            } else if c == "\"" && field.isEmpty {
                quoted = true
            } else if c == delimiter {
                row.append(field)
                field = ""
            } else if c.isNewline {
                endRow()
            } else {
                field.append(c)
            }
        }
        if !field.isEmpty || !row.isEmpty { endRow() }
        return (rows, total)
    }

    private static func isNumber(_ text: String) -> Bool {
        let digits = text.trimmingCharacters(in: .whitespaces).filter { !",. %€$".contains($0) }
        return !digits.isEmpty && Double(digits) != nil
    }

    /// The first row names the columns when it holds no numbers.
    init(_ text: String, tabs: Bool) {
        let delimiter = Self.delimiter(text, tabs: tabs)
        var (all, total) = Self.read(text, delimiter, keep: Self.limit + 1)
        let count = min(all.map(\.count).max() ?? 0, 100)
        if let first = all.first, !first.contains(where: Self.isNumber) {
            header = first
            all.removeFirst()
            total -= 1
        } else {
            header = (0..<count).map { String(UnicodeScalar(UInt8(65 + $0 % 26))) }
            all = Array(all.prefix(Self.limit))
        }
        rows = all
        self.total = total
        let kind = delimiter == "\t" ? "Tab-separated" : delimiter == ";" ? "Semicolon-separated" : "Comma-separated"
        shape = "\(kind) · \(count) \(count == 1 ? "column" : "columns")"
        let columns = header
        widths = (0..<count).map { column in
            min(18, max(3, all.reduce(column < columns.count ? columns[column].count : 0) { max($0, column < $1.count ? $1[column].count : 0) }))
        }
        numeric = (0..<count).map { column in
            let values = all.prefix(50).compactMap { column < $0.count && !$0[column].isEmpty ? $0[column] : nil }
            return !values.isEmpty && values.allSatisfy(Self.isNumber)
        }
    }
}

struct TableView: View {
    let text: String
    let tabs: Bool
    /// `text` is only the start of the file: the count of rows is not known and the last one may be cut.
    let partial: Bool
    @Environment(\.theme) private var t
    @State private var table: CSVTable?
    @ScaledMetric(relativeTo: .footnote) private var letter: CGFloat = 8
    @ScaledMetric(relativeTo: .footnote) private var number: CGFloat = 44

    var body: some View {
        VStack(spacing: 0) {
            if let table {
                Text(partial ? table.shape : "\(table.shape) · \(table.total) \(table.total == 1 ? "row" : "rows")")
                    .font(.footnote)
                    .foregroundStyle(t.textSecondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal)
                    .padding(.vertical, 6)
            }
            grid
        }
        .task(id: text) { table = CSVTable(text, tabs: tabs) }
    }

    private var grid: some View {
        ScrollView([.horizontal, .vertical]) {
            if let table {
                let shown = partial ? max(table.rows.count - 1, 0) : table.rows.count
                LazyVStack(alignment: .leading, spacing: 0, pinnedViews: .sectionHeaders) {
                    Section {
                        ForEach(0..<shown, id: \.self) { index in
                            row(table, table.rows[index], number: "\(index + 1)")
                                .accessibilityElement(children: .ignore)
                                .accessibilityLabel("Row \(index + 1): " + zip(table.header, table.rows[index]).map { "\($0) \($1)" }.joined(separator: ", "))
                        }
                        if partial || table.total > table.rows.count {
                            Text(partial ? "Showing the first \(shown) rows" : "Showing the first \(shown) of \(table.total) rows")
                                .font(.footnote).foregroundStyle(t.textSecondary).padding()
                        }
                    } header: {
                        row(table, table.header, number: "", centred: true)
                            .fontWeight(.semibold)
                            .foregroundStyle(t.textSecondary)
                            .background(Color(.systemBackground))
                    }
                }
                .frame(width: table.widths.reduce(number) { $0 + CGFloat($1) * letter + 20 }, alignment: .leading)
            }
        }
        .defaultScrollAnchor(.topLeading)
    }

    private func row(_ table: CSVTable, _ cells: [String], number text: String, centred: Bool = false) -> some View {
        HStack(spacing: 0) {
            cell(text, width: number, .center).foregroundStyle(t.textTertiary)
            ForEach(table.widths.indices, id: \.self) { column in
                cell(column < cells.count ? cells[column] : "", width: CGFloat(table.widths[column]) * letter + 20,
                     centred ? .center : table.numeric[column] ? .trailing : .leading)
            }
        }
        .font(.footnote.monospacedDigit())
    }

    private func cell(_ text: String, width: CGFloat, _ alignment: Alignment) -> some View {
        Text(verbatim: text)
            .lineLimit(1)
            .padding(.horizontal, 8)
            .padding(.vertical, 7)
            .frame(width: width, alignment: alignment)
            .border(t.separator, width: 0.5)
    }
}

/// Headings, lists, quotes, code blocks and rules line by line; inline marks by Foundation.
struct MarkdownView: View {
    let text: String
    @Environment(\.openURL) private var openURL
    @Environment(\.theme) private var t
    @State private var rows: [Row] = []
    @State private var link: URL?

    private struct Row: Identifiable {
        let id: Int
        let line: Substring
        let code: Bool
    }

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 6) {
                ForEach(rows) { view($0) }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .textSelection(.enabled)
            .padding()
        }
        .environment(\.openURL, OpenURLAction { url in
            link = url
            return .handled
        })
        .alert("Open this link?", isPresented: Binding(get: { link != nil }, set: { if !$0 { link = nil } }), presenting: link) { url in
            Button("Open in Safari") { openURL(url) }
            Button("Cancel", role: .cancel) {}
        } message: { url in
            Text(url.absoluteString)
        }
        .task(id: text) {
            var fenced = false
            rows = lines(text).enumerated().compactMap { index, line in
                if line.drop(while: \.isWhitespace).hasPrefix("```") {
                    fenced.toggle()
                    return nil
                }
                return Row(id: index, line: line, code: fenced)
            }
        }
    }

    @ViewBuilder private func view(_ row: Row) -> some View {
        let text = row.line.drop(while: \.isWhitespace)
        let hashes = text.prefix(while: { $0 == "#" }).count
        if row.code || text.hasPrefix("|") {
            Text(verbatim: row.line.isEmpty ? " " : String(row.line)).font(.footnote.monospaced())
        } else if (1...6).contains(hashes), text.dropFirst(hashes).first == " " {
            Text(inline(text.dropFirst(hashes + 1)))
                .font(hashes == 1 ? .title.bold() : hashes == 2 ? .title2.bold() : .headline)
                .accessibilityAddTraits(.isHeader)
        } else if text == "---" || text == "***" {
            Divider()
        } else if text.hasPrefix("- ") || text.hasPrefix("* ") || text.hasPrefix("+ ") {
            Text("•  \(Text(inline(text.dropFirst(2))))").padding(.leading, CGFloat(row.line.count - text.count) * 6)
        } else if text.hasPrefix(">") {
            Text(inline(text.dropFirst())).foregroundStyle(.secondary).padding(.leading, 12)
        } else {
            Text(inline(text))
        }
    }

    /// Only web links stay links: a file must not be able to start this or another app.
    private func inline(_ text: Substring) -> AttributedString {
        guard var out = try? AttributedString(markdown: String(text), options: .init(interpretedSyntax: .inlineOnlyPreservingWhitespace))
        else { return AttributedString(String(text)) }
        for run in out.runs {
            if run.inlinePresentationIntent?.contains(.code) == true { out[run.range].backgroundColor = t.tile }
            if run.link != nil { out[run.range].underlineStyle = .single }
            if let link = run.link, !["http", "https"].contains(link.scheme?.lowercased() ?? "") { out[run.range].link = nil }
        }
        return out
    }
}

/// HTML without scripts and without network.
struct HTMLView: View {
    let html: String
    @State private var page: WebPage?
    @State private var failed = false

    private struct Stay: WebPage.NavigationDeciding {
        func decidePolicy(for action: WebPage.NavigationAction, preferences: inout WebPage.NavigationPreferences) async -> WKNavigationActionPolicy {
            action.request.url?.scheme == "about" ? .allow : .cancel
        }
    }

    /// WebKit's block lists have no "or", so one rule for each.
    private static let block = #"[{"trigger":{"url-filter":"^https?:"},"action":{"type":"block"}},{"trigger":{"url-filter":"^wss?:"},"action":{"type":"block"}},{"trigger":{"url-filter":"^ftps?:"},"action":{"type":"block"}}]"#
    private static let policy = "default-src 'none'; img-src data: blob:; style-src 'unsafe-inline'; font-src data:; media-src data: blob:; base-uri 'none'; form-action 'none'"

    var body: some View {
        ZStack {
            if let page {
                WebView(page)
            } else if failed {
                StatePage(symbol: "exclamationmark.triangle", title: "Could not load", text: "This page cannot be shown. Choose Source to read the file.")
            } else {
                ProgressView()
            }
        }
        .task(id: html) {
            // No page at all if the block list cannot be built.
            guard let block = try? await WKContentRuleListStore.default().compileContentRuleList(forIdentifier: "no-network", encodedContentRuleList: Self.block)
            else {
                failed = true
                return
            }
            var configuration = WebPage.Configuration()
            configuration.websiteDataStore = .nonPersistent()
            configuration.defaultNavigationPreferences.allowsContentJavaScript = false
            configuration.userContentController.add(block)
            let new = WebPage(configuration: configuration, navigationDecider: Stay())
            // The policy goes before any of the file's own markup; white paper, or a bare page is black on black in the dark.
            new.load(html: "<!doctype html><html><head><meta http-equiv=\"Content-Security-Policy\" content=\"\(Self.policy)\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><style>:root{color-scheme:light;background:#fff}</style></head><body>\(html)</body></html>",
                     baseURL: URL(string: "about:blank")!)
            page = new
        }
    }
}
