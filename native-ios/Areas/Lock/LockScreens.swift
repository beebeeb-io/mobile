import DriveCore
import SwiftUI

public enum LockScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        switch route {
        case .lock: AnyView(LockView())
        case .appLock: AnyView(AppLockSettingsView().toolbar(.hidden, for: .tabBar))
        default: nil
        }
    }
}

/// The screen over an app that is closed to the person.
private struct LockView: View {
    @Environment(\.services) private var services

    var body: some View {
        switch services.session.state {
        case .locked: AppLockView()
        case .needsWords: UnlockWordsView()
        case .wordsNotConfirmed: NotConfirmedView()
        default: EmptyView()
        }
    }
}
