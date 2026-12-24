import DriveCore
import SwiftUI

public enum AccountScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        let page: AnyView? = switch route {
        case .account: AnyView(AccountView())
        case .security: AnyView(SecurityView())
        case .checkup: AnyView(CheckupView())
        case .activity: AnyView(ActivityView())
        case .twoStepSetup: AnyView(TwoStepView())
        case .devices: AnyView(DevicesView())
        case .words: AnyView(WordsView())
        case .privacy: AnyView(PrivacyView())
        case .export: AnyView(ExportView())
        case .deleteAccount: AnyView(DeleteAccountView())
        default: nil
        }
        // No tab bar on the pages pushed from Settings.
        return page.map { AnyView($0.toolbar(.hidden, for: .tabBar)) }
    }
}
