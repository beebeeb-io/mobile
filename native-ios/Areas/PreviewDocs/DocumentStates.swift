import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

/// Where an Office file can be edited instead (G11: view only on iPhone).
struct OfficeSheet: View {
    let openElsewhere: () -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        ScrollView {
            VStack(spacing: 0) {
                StatePage(symbol: "pencil", title: "Edit on your Mac or on the web",
                          text: "On the iPhone, Word, Excel and PowerPoint files open to read. Open this one in Beebeeb Drive on your Mac or on the web to edit it; your changes come back here, encrypted.",
                          large: true)
                VStack(spacing: 16) {
                    PrimaryButton(title: "OK") { dismiss() }
                    GlassButton(title: "Open in another app", action: openElsewhere)
                }
                .padding()
            }
        }
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
    }
}
