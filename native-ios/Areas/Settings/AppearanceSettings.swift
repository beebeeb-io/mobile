import BeebeebUIKit
import DriveCore
import SwiftUI

struct AppearanceSettings: View {
    @Environment(\.services) private var services

    var body: some View {
        List {
            Section {
                Picker("Theme", selection: Binding(get: { services.settings.theme }, set: { services.settings.theme = $0 })) {
                    Text("Light").tag(AppTheme.light)
                    Text("Dark").tag(AppTheme.dark)
                    Text("System").tag(AppTheme.system)
                }
                .pickerStyle(.inline)
                .labelsHidden()
            }
        }
        .sensoryFeedback(.selection, trigger: services.settings.theme)
    }
}
