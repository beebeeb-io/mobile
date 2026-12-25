import DriveCore
import DriveKit
import SwiftUI

public enum ToolsScreens {
    @MainActor public static func view(_ route: Route) -> AnyView? {
        switch route {
        case .storage: AnyView(StorageView())
        case .availableOffline: AnyView(OfflineView())
        // One page (0744): previews, how photos load and the running thumbnail job.
        case .thumbnails, .photoPreviews: AnyView(ThumbnailsView())
        case .speedTest: AnyView(SpeedTestView())
        // The same compare for the setup, which pushes it. Done hands the choice back; the setup step applies it.
        case .photoCompare: AnyView(PushedCompare())
        default: nil
        }
    }
}

func size(_ bytes: Int64) -> String { bytes.formatted(.byteCount(style: .file)) }

private struct PushedCompare: View {
    @Environment(\.services) private var services
    @Environment(Router.self) private var router
    var body: some View {
        LoadView({ try await services.photos.previewSettings() }) {
            CompareView(start: router.comparedPreviews ?? $0) { router.comparedPreviews = $0 }
                .toolbar(.hidden, for: .navigationBar)
        }
    }
}
