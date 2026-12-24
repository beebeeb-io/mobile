import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Details of a photo or video (0609, 1502): what the file itself says. A row with no value is left out.
struct MediaDetails: View {
    @Environment(\.services) private var services
    @Environment(\.dismiss) private var dismiss
    let item: FileItem
    @State private var history = false

    var body: some View {
        NavigationStack {
            LoadView({
                let details = try await services.files.unlocking(item.id) { try await services.files.details(item.id) }
                return (details, try? await services.preview.mediaInfo(item.id))
            }) { details, info in
                List {
                    row("Taken", info?.taken.map(when))
                    row("From", info?.from)
                    row("Camera", info?.camera)
                    row("Lens", info?.lens)
                    row("Exposure", info?.exposure)
                    row("Focal length", info?.focalLength)
                    row("Size", size(info))
                    row("Preview", info?.preview.map { [$0, info?.previewBytes.map { $0.formatted(.byteCount(style: .file)) }].compactMap { $0 }.joined(separator: ", ") })
                    row("Where", place(details))
                    if !item.sharedWithMe {
                        Button { history = true } label: {
                            LabeledContent("Version history") {
                                Text(details.versions.count == 1 ? "1 version" : "\(details.versions.count) versions")
                                Image(systemName: "chevron.forward").font(.footnote.weight(.semibold)).accessibilityHidden(true)
                            }
                        }
                        .tint(.primary)
                    }
                }
                .listStyle(.plain)
            }
            .navigationTitle("Details")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        }
        .presentationDetents([.medium, .large])
        .sheet(isPresented: $history) { Themed { VersionHistorySheet(item) } }
    }

    @ViewBuilder private func row(_ label: String, _ value: String?) -> some View {
        if let value, !value.isEmpty {
            LabeledContent(label) { Text(value).textSelection(.enabled) }
        }
    }

    private func when(_ date: Date) -> String {
        Calendar.current.isDateInToday(date) ? date.listText : "\(date.listText), \(date.clockTime)"
    }

    private func size(_ info: MediaInfo?) -> String {
        let pixels = info.flatMap { info in info.width.flatMap { w in info.height.map { "\(w) × \($0)" } } }
        return [pixels, item.size.formatted(.byteCount(style: .file))].compactMap { $0 }.joined(separator: ", ")
    }

    private func place(_ details: FileDetails) -> String {
        let above = details.path.filter { $0.id != item.id }
        return above.isEmpty ? item.sharedWithMe ? "Shared" : "Files" : above.map(\.name).joined(separator: " / ")
    }
}
