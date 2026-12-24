import DriveCore
import SwiftUI

public enum FirstRunScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? { route == .firstRun ? AnyView(FirstRunView()) : nil }
}
