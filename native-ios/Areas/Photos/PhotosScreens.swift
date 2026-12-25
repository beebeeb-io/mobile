import DriveCore
import SwiftUI

public enum PhotosScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        switch route {
        case .photosTab: AnyView(PhotosView())
        case .photoSources: AnyView(PhotoSourcesView())
        default: nil
        }
    }
}
