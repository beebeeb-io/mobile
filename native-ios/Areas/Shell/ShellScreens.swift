import DriveCore
import SwiftUI

public enum ShellScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? { nil }

    /// The frame of the app. The app sets `\.services` and the `Router` (with its route table) around it.
    @MainActor public static func root() -> some View { ShellView() }
}
