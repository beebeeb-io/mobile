import DriveCore
import SwiftUI

public enum LinkingScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        switch route {
        case .approveSignIn: AnyView(ApproveSignInView())
        default: nil
        }
    }
}
