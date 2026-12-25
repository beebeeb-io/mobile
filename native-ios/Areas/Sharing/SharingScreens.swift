import DriveCore
import SwiftUI

public enum SharingScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        switch route {
        case .sharedTab: AnyView(SharedScreen())
        case .share(let item): AnyView(ShareCard(item: item))
        default: nil
        }
    }
}
