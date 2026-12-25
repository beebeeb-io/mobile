import BeebeebAccountKit
import DriveCore
import Foundation

/// The one public door of the live half. `LiveAppDelegate` makes it at launch; the app reads it.
@MainActor public enum DriveLive {
    public typealias Purchase = (store: StoreClient, billing: @MainActor () async throws -> (source: String, productID: String?, held: HeldPlan?))

    public static var services: Services { made.services }
    /// For the app's `\.purchaseAccess` environment value.
    public static var purchase: Purchase? { made.purchase }

    /// Once per run of the app.
    private static let made: (services: Services, purchase: Purchase) = {
        let c = LiveContext()
        // First, so that reading the file list begins before anything else does at an unlock.
        _ = FileCore.of(c)
        let session = LiveSession(c)
        // Before everything that asks the server at an unlock: Files may be waiting for the key.
        let system = LiveSystem(c)
        let takeover = LiveTakeover(c)
        let plan = LivePlan(c)
        let auth = LiveAuth(c)
        auth.session = session
        session.takeover = takeover
        let store = LivePurchase.start(c) { try? await plan.refresh() }
        session.readPlan = {
            // Someone who paid while the server was away: the purchase first, before the answer is "no plan".
            let waiting = plan.info?.needsPlan == true
            if waiting { await store.deliverUnfinished() }
            try await plan.refresh()
            if waiting, plan.info?.needsPlan == true, store.undelivered {
                throw DriveError(kind: .other, text: "Your purchase went through, but it isn't on your account yet. Check again in a moment.")
            }
        }
        let transfers = LiveTransfers(c)
        let services = Services(session: session, files: LiveFiles(c, transfers: transfers), transfers: transfers, preview: LivePreview(c),
                                photos: LivePhotos(c), backup: LiveBackup(c), sharing: LiveSharing(c), requests: LiveRequests(c),
                                account: LiveAccount(c), settings: LiveSettings(c), system: system,
                                takeover: takeover, auth: auth, plan: { plan.info })
        return (services, (store, { try await LivePurchase.billing(c) }))
    }()
}
