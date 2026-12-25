import BeebeebUIKit
import DriveCore
import DriveKit
import SwiftUI

public enum SettingsScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        switch route {
        case .settingsTab: AnyView(SettingsRoot())
        case .settingsPage(.notifications): AnyView(NotificationsSettings().pushedPage("Notifications"))
        case .settingsPage(.appearance): AnyView(AppearanceSettings().pushedPage("Appearance"))
        case .filesApp: AnyView(FilesAppSettings().pushedPage("Files app"))
        case .about: AnyView(AboutSettings().pushedPage("About Beebeeb Drive"))
        default: nil
        }
    }
}

extension View {
    /// The head of a page pushed from Settings: small title, no tab bar.
    func pushedPage(_ title: String) -> some View {
        navigationTitle(title).navigationBarTitleDisplayMode(.inline).toolbar(.hidden, for: .tabBar)
    }
}

extension Router {
    /// Runs the service call of a tap. While it runs `busy` is true and a second tap does nothing, so two writes never
    /// start from the same old values.
    func attempt(_ busy: Binding<Bool>, _ work: @escaping @MainActor () async throws -> Void) {
        guard !busy.wrappedValue else { return }
        busy.wrappedValue = true
        Task {
            do { try await work() } catch { fail(error) }
            busy.wrappedValue = false
        }
    }
}
