import DriveCore
import SwiftUI

public enum EntryScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        route == .entry ? AnyView(EntryView()) : nil
    }
}
