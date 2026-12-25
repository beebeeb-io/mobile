import DriveCore
import SwiftUI

public enum PreviewDocsScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        if case .document(let item, let edit) = route { AnyView(DocumentScreen(item: item, edit: edit).id(item.id)) } else { nil }
    }
}
