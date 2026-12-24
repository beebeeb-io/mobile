import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// The New request card (0504).
struct NewRequestScreen: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    @State private var title = ""
    @State private var note = ""
    @State private var folder: FileID?
    @State private var folderName = "Files"
    @State private var seconds: Int? = 30 * 86_400
    /// A request always has a most: 1,000 is the highest there is.
    @State private var maxFiles = 1000
    @State private var maxBytes: Int64?
    @State private var busy = false
    @State private var picking = false
    @State private var error: String?
    /// The link of the request just made, while the share sheet shows it.
    @State private var made: MadeLink?

    private var name: String { title.trimmingCharacters(in: .whitespacesAndNewlines) }

    private static let expiries: [(String, Int?)] = [("In 1 day", 86_400), ("In 7 days", 7 * 86_400), ("In 30 days", 30 * 86_400), ("Never", nil)]
    private static let fileLimits: [(String, Int)] = [("1", 1), ("10", 10), ("50", 50), ("100", 100), ("1,000", 1000)]
    private static let sizeLimits: [(String, Int64?)] = [("No limit", nil), ("100 MB", 100_000_000), ("500 MB", 500_000_000),
                                                         ("1 GB", 1_000_000_000), ("5 GB", 5_000_000_000)]

    var body: some View {
        Form {
            field("Title") {
                TextField("e.g. Send me your signed contract", text: $title)
                    .accessibilityLabel("Title")
                    .onChange(of: title) { if title.count > 200 { title = String(title.prefix(200)) } }
            }
            field("Note (optional)") {
                TextField("Shown on the upload page", text: $note, axis: .vertical)
                    .lineLimit(2...6)
                    .accessibilityLabel("Note, optional")
                    .onChange(of: note) { if note.count > 2000 { note = String(note.prefix(2000)) } }
            }
            Section {
                SettingsRow("Files go to", value: folderName, action: pickFolder)
                choice("Expires", $seconds, Self.expiries)
                choice("Most files", $maxFiles, Self.fileLimits)
                choice("Total size", $maxBytes, Self.sizeLimits)
            } footer: {
                Text("Anyone with the link can upload. They can't see other people's files or anything else in this folder.").sectionText()
            }
        }
        .bbList(t)
        .listSectionSpacing(Space.md)
        // What is typed after the tap on Create would be dropped.
        .disabled(busy)
        .scrollDismissesKeyboard(.interactively)
        .safeAreaInset(edge: .bottom) {
            VStack(spacing: Space.sm) {
                ErrorLine(text: error)
                PrimaryButton(title: "Create link", busy: busy, action: create)
                    .disabled(name.isEmpty || picking || busy || made != nil)
            }
            .padding(Space.lg)
        }
        .navigationTitle("New request").navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) {
                Button("Cancel") { router.dismiss() }.disabled(busy)
            }
        }
        .presentationDragIndicator(.visible)
        .interactiveDismissDisabled(busy)
        // The request exists by now, so the card goes with the share sheet.
        .sheet(item: $made, onDismiss: { router.dismiss() }) { link in
            ShareSheet([link.url]) { made = nil }.ignoresSafeArea().presentationDetents([.medium, .large])
        }
    }

    /// A label over a boxed field, both on the edge of the card below (a section header would be indented).
    private func field(_ label: String, @ViewBuilder input: () -> some View) -> some View {
        Section {
            VStack(alignment: .leading, spacing: 6) {
                Text(label).font(.footnote.weight(.medium)).foregroundStyle(t.textSecondary).accessibilityHidden(true)
                input()
                    .padding(Space.md)
                    .background(t.card, in: RoundedRectangle(cornerRadius: Radius.xl))
                    .overlay(RoundedRectangle(cornerRadius: Radius.xl).strokeBorder(t.separator))
            }
            .listRowInsets(EdgeInsets()).listRowBackground(Color.clear)
        }
    }

    /// A row that opens a short choice list.
    private func choice<Value: Hashable>(_ label: String, _ value: Binding<Value>, _ options: [(String, Value)]) -> some View {
        Menu {
            Picker(label, selection: value) {
                ForEach(options, id: \.1) { Text($0.0).tag($0.1) }
            }
        } label: {
            SettingsRow(label, value: options.first { $0.1 == value.wrappedValue }?.0)
        }
        .tint(.primary)
    }

    private func pickFolder() {
        guard !picking else { return }
        picking = true
        Task {
            defer { picking = false }
            guard let pick = await router.pickFolder("Files go to") else { return }
            guard let id = pick.id else { (folder, folderName) = (nil, "Files"); return }
            do {
                folderName = try await services.files.item(id).name
                folder = id
                error = nil
            } catch {
                self.error = error.words
            }
        }
    }

    private func create() {
        guard !name.isEmpty, !busy else { return }
        let text = note.trimmingCharacters(in: .whitespacesAndNewlines)
        let options = RequestOptions(title: name, note: text.isEmpty ? nil : text, folder: folder,
                                     maxFiles: maxFiles, maxBytes: maxBytes, expiresInSeconds: seconds)
        busy = true
        error = nil
        Task {
            defer { busy = false }
            let request: FileRequest
            do {
                request = try await services.requests.create(options)
            } catch {
                self.error = error.words
                return
            }
            // Made: a link that can't be read now must not lead to a second request.
            if let url = try? await services.requests.link(request) {
                made = MadeLink(url: url)
            } else {
                router.dismiss()
                router.failed("The request was made, but its link couldn't be read. Copy it from the request's menu.")
            }
        }
    }
}

private struct MadeLink: Identifiable {
    let url: URL
    var id: URL { url }
}
