import DriveCore
import SwiftUI

/// The routes the Kit draws. Each brings its own NavigationStack, so Shell presents them bare; present them, never push.
public enum KitScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        switch route {
        case .details(let item): AnyView(FileDetailsSheet(item))
        case .folderPicker(let title, let id): AnyView(PickerRoute(title: title, id: id))
        default: nil
        }
    }
}

private struct PickerRoute: View {
    @Environment(Router.self) private var router
    let title: String
    let id: UUID

    var body: some View {
        FolderPicker(title) { router.finishPick(id, $0) }
    }
}
