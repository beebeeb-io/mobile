import BeebeebUIKit
import DriveCore
import QuickLook
import SwiftUI

/// Details of one file (0411), with its version history (0413) and how it is encrypted one step in, as a sheet.
public struct FileDetailsSheet: View {
    @Environment(\.services) private var services
    @Environment(\.dismiss) private var dismiss
    @Environment(\.theme) private var t
    let item: FileItem
    public init(_ item: FileItem) { self.item = item }

    public var body: some View {
        NavigationStack {
            LoadView({ try await services.files.unlocking(item.id) { try await services.files.details(item.id) } }) {
                DetailsList(details: $0)
            }
            .navigationTitle("Details")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        }
        .presentationDetents([.medium, .large]).presentationBackground(t.surface)
    }
}

private struct DetailsList: View {
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    let details: FileDetails
    private var item: FileItem { details.item }

    var body: some View {
        List {
            FileHead(item: item, line: item.kind.label)
            if !item.isFolder { row("Size", item.size.formatted(.byteCount(style: .file))) }
            row("Changed", item.modified?.detailText)
            row("Added", item.created?.detailText)
            // No chevron on the frame: the value is the folder it opens.
            SettingsRow("Where", value: place, leads: nil) { openPlace() }
            row("On this iPhone", item.offline == .ready ? "Yes" : "No")
            if item.shared { row("Shared", "Yes") }
            row("Encrypted", "Yes, end to end")
            if !item.isFolder {
                if !item.sharedWithMe {
                    NavigationLink { Versions(details: details) } label: {
                        SettingsRow("Version history", value: versionCount(details.versions.count), leads: nil)
                    }
                }
                // The old app had these; no frame draws them.
                NavigationLink("Encryption details") { Encryption(stored: details.proof) }
            }
        }
        .listStyle(.plain).scrollContentBackground(.hidden)
    }

    @ViewBuilder private func row(_ label: String, _ value: String?) -> some View {
        if let value, !value.isEmpty {
            LabeledContent(label) { Text(value).textSelection(.enabled) }
        }
    }

    private var above: [FileItem] { details.path.filter { $0.id != item.id } }
    private var place: String { above.isEmpty ? item.sharedWithMe ? "Shared" : "Files" : above.map(\.name).joined(separator: " / ") }

    /// Closes the sheets and shows the folder it is in, on the Files tab; on the Shared tab for what somebody else shares.
    private func openPlace() {
        let tab: AppTab = item.sharedWithMe ? .shared : .files
        router.presented = []
        router.paths[tab] = above.map { .folder($0.id) }
        router.tab = tab
    }
}

/// Version history (0413) on its own, as a sheet: a version opens to read, the others can be restored.
public struct VersionHistorySheet: View {
    @Environment(\.services) private var services
    @Environment(\.dismiss) private var dismiss
    @Environment(\.theme) private var t
    let item: FileItem
    public init(_ item: FileItem) { self.item = item }

    public var body: some View {
        NavigationStack {
            LoadView({ try await services.files.unlocking(item.id) { try await services.files.details(item.id) } }) {
                Versions(details: $0)
            }
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        }
        .presentationDetents([.medium, .large]).presentationBackground(t.surface)
    }
}

private func versionCount(_ count: Int) -> String { count == 1 ? "1 version" : "\(count) versions" }

/// The file a sheet is about: tile, name and one line under it.
private struct FileHead: View {
    @Environment(\.theme) private var t
    let item: FileItem
    let line: String
    var body: some View {
        HStack(spacing: Space.md) {
            FileThumbnail(item)
            VStack(alignment: .leading, spacing: 2) {
                Text(item.name).textSelection(.enabled)
                Text(line).font(.footnote).foregroundStyle(t.textSecondary)
            }
        }
        .accessibilityElement(children: .combine)
        .listRowSeparator(.hidden)
    }
}

private struct Versions: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    @Environment(\.theme) private var t
    let details: FileDetails
    @State private var versions: [FileVersion]?
    @State private var busy = false
    /// The readable copy of the version being looked at.
    @State private var copy: URL?

    var body: some View {
        let shown = versions ?? details.versions
        List {
            FileHead(item: details.item, line: versionCount(shown.count))
            if shown.isEmpty { Text("No earlier versions.").foregroundStyle(t.textSecondary) }
            ForEach(shown) { version in
                HStack(spacing: Space.md) {
                    // A tap opens that version to read.
                    Button { open(version) } label: {
                        HStack(spacing: Space.md) {
                            FileIcon(details.item.kind)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(when(version.date))
                                Text(line(version)).font(.footnote).foregroundStyle(t.textSecondary)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .contentShape(Rectangle())
                        .accessibilityElement(children: .combine)
                    }
                    .buttonStyle(.plain)
                    if !version.current {
                        Button("Restore") { restore(version) }.buttonStyle(.glass).disabled(busy)
                            .accessibilityLabel("Restore version \(version.number)")
                    }
                }
                .listRowInsets(EdgeInsets(top: 10, leading: 30, bottom: 10, trailing: 30))
            }
            Text("Earlier versions are kept for at least 30 days and count toward your storage.")
                .font(.footnote).foregroundStyle(t.textSecondary)
                .listRowSeparator(.hidden)
        }
        .listStyle(.plain).scrollContentBackground(.hidden)
        .navigationTitle("Version history")
        .quickLookPreview($copy)
        .onChange(of: copy) { old, _ in if let old { services.files.discardCopies([old]) } }
    }

    private func when(_ date: Date) -> String {
        let calendar = Calendar.current
        return calendar.isDateInToday(date) || calendar.isDateInYesterday(date) ? date.detailText : "\(date.dayText), \(date.clockTime)"
    }

    private func line(_ version: FileVersion) -> String {
        [version.size.formatted(.byteCount(style: .file)), version.device, version.current ? "Current version" : nil]
            .compactMap { $0 }.joined(separator: " · ")
    }

    private func open(_ version: FileVersion) {
        guard !busy else { return }
        busy = true
        Task {
            do { copy = try await services.files.exportVersion(details.item.id, version.id) } catch { router.fail(error, "Couldn't open it.") }
            busy = false
        }
    }

    private func restore(_ version: FileVersion) {
        busy = true
        Task {
            do {
                try await services.files.restoreVersion(details.item.id, version.id)
                versions = (try? await services.files.details(details.item.id))?.versions
                router.toast("Restored")
            } catch { router.fail(error, "Couldn't restore.") }
            busy = false
        }
    }
}

private struct Encryption: View {
    @Environment(\.theme) private var t
    /// How and where the file is stored.
    let stored: ProofInfo

    var body: some View {
        List {
            Section {
                Label {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Encrypted on your device").font(.subheadline.weight(.semibold))
                        Text("Only your devices hold the key. We store it in Europe and cannot read it.")
                            .font(.footnote).foregroundStyle(t.textSecondary)
                    }
                } icon: {
                    Image(systemName: "lock.fill").foregroundStyle(t.accentDeep)
                }
            }
            Section {
                row("Stored in", stored.place)
                row("Algorithm", stored.cipher)
                row("Chunks", stored.chunks > 0 ? String(stored.chunks) : nil)
            }
        }
        .navigationTitle("Encryption")
    }

    @ViewBuilder private func row(_ label: String, _ value: String?) -> some View {
        if let value, !value.isEmpty {
            LabeledContent(label) { Text(value).textSelection(.enabled) }
        }
    }
}
