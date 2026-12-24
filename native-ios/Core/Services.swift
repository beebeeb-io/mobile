import BeebeebAccountKit
import SwiftUI

@MainActor public struct Services {
    public let session: any SessionService
    public let files: any FilesService
    public let transfers: any TransfersService
    public let preview: any PreviewService
    public let photos: any PhotosService
    public let backup: any BackupService
    public let sharing: any SharingService
    public let requests: any RequestsService
    public let account: any AccountService
    public let settings: any SettingsService
    public let system: any SystemService
    public let takeover: any TakeoverService
    public let auth: any AuthBackend
    private let planNow: @MainActor () -> PlanInfo?
    public var plan: PlanInfo? { planNow() }

    public init(session: any SessionService, files: any FilesService, transfers: any TransfersService, preview: any PreviewService,
                photos: any PhotosService, backup: any BackupService, sharing: any SharingService, requests: any RequestsService,
                account: any AccountService, settings: any SettingsService, system: any SystemService,
                takeover: any TakeoverService, auth: any AuthBackend, plan: @escaping @MainActor () -> PlanInfo?) {
        self.session = session; self.files = files; self.transfers = transfers; self.preview = preview; self.photos = photos
        self.backup = backup; self.sharing = sharing; self.requests = requests; self.account = account; self.settings = settings
        self.system = system; self.takeover = takeover; self.auth = auth; planNow = plan
    }
}

private struct ServicesKey: EnvironmentKey {
    static var defaultValue: Services? { nil }
}

public extension EnvironmentValues {
    /// What a screen reads. It has no setter on purpose: SwiftUI reads a value before it sets it, and on the first
    /// screen there is none yet.
    var services: Services {
        guard let services = appServices else { fatalError("\\.appServices is not set") }
        return services
    }

    /// What the root of the app, and of a window of its own, sets.
    var appServices: Services? {
        get { self[ServicesKey.self] }
        set { self[ServicesKey.self] = newValue }
    }
}

/// What buying needs from the running app; the app sets it on its root view. In DriveCore so that every area can
/// read it: the paywall, and the account screens that say where a plan still being paid is billed.
public struct PurchaseAccess {
    /// The one StoreClient of the app.
    public let store: StoreClient
    /// Who bills the account: "web", "apple" (with the product), "google_play" or "none", and the plan it bills.
    public let billing: @MainActor () async throws -> (source: String, productID: String?, held: HeldPlan?)

    public init(store: StoreClient, billing: @escaping @MainActor () async throws -> (source: String, productID: String?, held: HeldPlan?)) {
        self.store = store; self.billing = billing
    }
}

public extension EnvironmentValues {
    @Entry var purchaseAccess: PurchaseAccess? = nil
}
