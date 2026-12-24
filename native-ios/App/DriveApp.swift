import Account
import Add
import Backup
import DriveCore
import DriveLive
import Entry
import Files
import FirstRun
import Linking
import Lock
import PhotosArea
import PreviewDocs
import PreviewMedia
import Purchase
import Requests
import Settings
import Sharing
import Shell
import SwiftUI
import Tools

@main struct DriveApp: App {
    /// Links, quick actions, notification taps, the push token and background uploads come in through it. It makes the
    /// services at launch, also when iOS starts the app without a window.
    @UIApplicationDelegateAdaptor(LiveAppDelegate.self) private var delegate
    @State private var router: Router = {
        let router = Router()
        router.screen = screen
        return router
    }()

    var body: some Scene {
        WindowGroup {
            ShellScreens.root()
                .environment(\.appServices, DriveLive.services)
                .environment(\.purchaseAccess, DriveLive.purchase.map { PurchaseAccess(store: $0.store, billing: $0.billing) })
                .environment(router)
        }
    }

    /// The route table: the first area that says the route is its own.
    @MainActor private static func screen(_ route: Route) -> AnyView {
        let areas: [@MainActor (Route) -> AnyView?] = [
            ShellScreens.view, EntryScreens.view, LockScreens.view, FirstRunScreens.view, FilesScreens.view, AddScreens.view,
            PreviewMediaScreens.view, PreviewDocsScreens.view, PhotosScreens.view, BackupScreens.view, SharingScreens.view,
            RequestsScreens.view, SettingsScreens.view, ToolsScreens.view, AccountScreens.view, LinkingScreens.view,
            PurchaseScreens.view,
        ]
        for area in areas {
            if let view = area(route) { return view }
        }
        return AnyView(NoScreen())
    }
}

/// A route no area draws still has a way out, also as a cover.
private struct NoScreen: View {
    @Environment(Router.self) private var router

    var body: some View {
        ContentUnavailableView {
            Label("Nothing to show here", systemImage: "questionmark.folder")
        } actions: {
            Button("Close") { router.dismiss() }
        }
    }
}
