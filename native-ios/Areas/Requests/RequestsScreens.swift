import DriveCore
import SwiftUI

public enum RequestsScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        switch route {
        case .requests: AnyView(RequestsScreen())
        case .newRequest: AnyView(NewRequestScreen())
        case .receivedLink(let token, let secret): AnyView(ReceivedLinkScreen(token: token, secret: secret).id(route))
        case .folderActivity(let folder): AnyView(FolderActivityScreen(folder: folder))
        default: nil
        }
    }
}
