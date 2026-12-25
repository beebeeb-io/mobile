import BeebeebUIKit
import DriveCore
import DriveKit
import StoreKit
import SwiftUI
import UIKit

/// About Beebeeb (0751).
struct AboutSettings: View {
    @Environment(\.services) private var services
    @Environment(\.openURL) private var openURL
    @Environment(\.requestReview) private var requestReview
    @Environment(\.theme) private var t
    @ScaledMetric(relativeTo: .title) private var iconSide: CGFloat = 72

    var body: some View {
        let info = Bundle.main.infoDictionary
        List {
            Section {
                VStack(spacing: Space.sm) {
                    BrandTile(side: iconSide)
                    Text("Beebeeb Drive").font(.title2.bold()).accessibilityAddTraits(.isHeader)
                    Text("End-to-end encrypted storage").foregroundStyle(t.textSecondary)
                }
                .frame(maxWidth: .infinity)
                .listRowBackground(Color.clear)
            }
            Section {
                version("Version", "\(info?["CFBundleShortVersionString"] as? String ?? "") (\(info?["CFBundleVersion"] as? String ?? ""))")
                if let core = services.system.coreVersion { version("Encryption core", core, mono: true) }
            } footer: {
                Text("Press and hold to copy these for a problem report.").sectionText()
            }
            Section {
                web("Encryption core on GitHub", "https://github.com/beebeeb-io/core")
                web("Open-source licences", "https://beebeeb.io/open-source")
                web("This app on GitHub", "https://github.com/beebeeb-io/mobile")
            } header: {
                SectionHead("Open source")
            }
            Section {
                web("About audits", "https://beebeeb.io/security")
                web("beebeeb.io", "https://beebeeb.io")
                web("Acceptable use policy", "https://beebeeb.io/aup")
                SettingsRow("Rate Beebeeb Drive", leads: nil) { requestReview() }
                SettingsRow("Beebeeb Drive in iOS Settings", leads: nil) { services.system.openSettings() }
            } header: {
                SectionHead("More")
            } footer: {
                Text("Initlabs B.V.").frame(maxWidth: .infinity).sectionText()
            }
        }
    }

    private func version(_ title: String, _ value: String, mono: Bool = false) -> some View {
        LabeledContent(title) { Text(value).monospaced(mono) }
            .contentShape(Rectangle())
            .contextMenu { Button("Copy", systemImage: "doc.on.doc") { UIPasteboard.general.string = value } }
    }

    private func web(_ title: String, _ url: String) -> some View {
        SettingsRow(title, leads: .out) { openURL(URL(string: url)!) }.accessibilityHint("Opens in Safari")
    }
}
