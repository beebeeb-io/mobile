import BeebeebAccountKit
import DriveCore
import Foundation
import Network

private func builtInCatalog() -> String { defaultCatalog() }

/// The package paywall's view of core and the server.
// TODO(missing): core binds no call for the account token, the signed transaction or `/api/v1/account/plan`
// (`beebeeb_account::plan_state` is not bound), so these three go through core's request door with their paths here.
struct LivePlanBackend: PlanBackend {
    let context: LiveContext

    func catalog() async throws -> String {
        try parseCatalog(response: try await context.send(catalogRequest()))
    }

    func defaultCatalog() -> String { builtInCatalog() }

    func merge(catalogJSON: String, source: String, app: String, products: [StoreProductInfo]) throws -> Offers {
        let store = String(decoding: try JSONEncoder().encode(products), as: UTF8.self)
        let json = try offersMerge(catalogJson: catalogJSON, source: source, app: app, provider: "apple", storeProductsJson: store)
        return try JSONDecoder().decode(Offers.self, from: Data(json.utf8))
    }

    func accountToken() async throws -> String {
        let answer = try await ask("GET", "/api/v1/billing/apple/account-token")
        guard let token = answer["account_token"] as? String else { throw AccountKitError(code: "bad_answer") }
        return token
    }

    func submit(jws: String) async throws {
        let body = try JSONSerialization.data(withJSONObject: ["signedTransaction": jws])
        _ = try await ask("POST", "/api/v1/billing/apple/transactions", String(decoding: body, as: UTF8.self))
    }

    /// `GET /api/v1/account/plan`. Never guessed: an answer that does not say who bills the account is a failure.
    /// `canBuy`: the server said so itself. Without that word nothing is sold, also when nobody bills the account.
    func accountPlan() async throws -> (plan: String, source: String, canBuy: Bool, apple: [String: Any]) {
        let answer = try await ask("GET", "/api/v1/account/plan")
        guard let plan = answer["plan"] as? String, let source = answer["billing_source"] as? String,
              ["web", "apple", "google_play", "none"].contains(source) else { throw AccountKitError(code: "bad_answer") }
        return (plan, source, source == "none" && !FirstBuild.on && answer["can_buy"] as? Bool == true, answer["apple"] as? [String: Any] ?? [:])
    }

    /// nil: nobody bills a plan and the server lets this account buy one.
    func heldPlan() async throws -> HeldPlan? {
        let answer = try await accountPlan()
        guard answer.source != "none" || answer.canBuy else { throw AccountKitError(code: "cannot_buy") }
        return Self.held(answer.plan, answer.source, answer.apple)
    }

    static func held(_ plan: String, _ source: String, _ apple: [String: Any]) -> HeldPlan? {
        let paid = !["", "none", "free"].contains(plan)
        func name(_ id: String) -> String { id == "none" ? "No plan" : id.capitalized }
        switch source {
        case "web":
            let note = "Managed on the web. Sign in on the web to change it."
            return HeldPlan(planID: plan, name: plan.isEmpty ? "No plan" : name(plan),
                            note: paid ? note : "This plan has no sync, sharing or Send. It is managed on the web. Sign in on the web to change it.",
                            manageURL: nil, hasSync: paid)
        case "google_play":
            // Google Play bills it: the app opens no page of Google's (the account package does the same).
            return HeldPlan(planID: plan, name: plan.isEmpty ? "No plan" : name(plan),
                            note: paid ? "Managed by Google Play. Change or cancel it in your Google Play subscriptions on an Android device."
                                : "This plan has no sync, sharing or Send. It is managed by Google Play. Change or cancel it in your Google Play subscriptions on an Android device.",
                            manageURL: nil, hasSync: paid)
        case "apple":
            let product = apple["product_id"] as? String ?? ""
            let failed = apple["status"] as? String == "billing_retry" || !paid
            var id = plan
            if failed {
                // What Apple still tries to collect for names the plan: io.beebeeb.drive.basic.yearly.
                let parts = (apple["billing_retry_product_id"] as? String ?? product).split(separator: ".")
                id = parts.count > 3 ? String(parts[3]) : ""
            }
            let note = if failed {
                "The payment for this plan failed. Fix it in the App Store subscriptions of the Apple Account that bought it."
            } else if product.hasPrefix("io.beebeeb.drive.") {
                "This plan was bought with another Apple Account. Sign in to the App Store with that account to change or cancel it."
            } else if product.hasPrefix("io.beebeeb.pass.") {
                "This plan was bought in the Beebeeb Pass app. Change or cancel it in your App Store subscriptions."
            } else {
                "Managed by Apple. Change or cancel it in your App Store subscriptions."
            }
            return HeldPlan(planID: id, name: name(id), note: note,
                            manageURL: URL(string: "https://apps.apple.com/account/subscriptions"), hasSync: !failed,
                            boughtInApp: product.hasPrefix("io.beebeeb.drive."), paymentFailed: failed)
        default:
            return nil
        }
    }

    /// A signed-in call. A refusal carries the server's code (and the buyer's masked email) as the package reads them.
    func ask(_ method: String, _ path: String, _ body: String? = nil) async throws -> [String: Any] {
        let response = try await context.send(AuthHttpRequest(method: method, path: path, bodyJson: body,
                                                              needsSession: true, confirmToken: nil))
        let answer = (try? JSONSerialization.jsonObject(with: Data(response.bodyJson.utf8))) as? [String: Any] ?? [:]
        guard (200..<300).contains(response.status) else {
            throw AccountKitError(code: answer["error"] as? String ?? "http_\(response.status)",
                                  ownerEmailMasked: answer["owner_email_masked"] as? String)
        }
        return answer
    }
}

/// Buying in the running app: the one `StoreClient`, and who bills the account.
@MainActor enum LivePurchase {
    private static var client: StoreClient?
    private static let network = NWPathMonitor()
    private static var online = true
    /// Whose purchases `client` was about last.
    private static var user: String?

    /// For `DriveLive.services()`, so the transaction listener runs from the first start (renewals, Ask to Buy
    /// approvals, purchases made elsewhere). `planChanged` reads the plan again after the server took a purchase.
    static func start(_ c: LiveContext, planChanged: @escaping @MainActor () async -> Void) -> StoreClient {
        if let client { return client }
        // "mobile-ios" is the name of Drive on iPhone in core's offers and the server's product map.
        let store = StoreClient(backend: LivePlanBackend(context: c), app: "mobile-ios")
        client = store
        // Signed out or locked: nothing is sent and the transaction stays unfinished.
        store.canDeliver = { [weak c] in c?.userID != nil }
        store.onDelivered = { Task { await planChanged() } }
        store.start()
        // Not awaited: what waits for Apple and the server must not hold up the file list.
        c.onOpen { [weak c] in
            // What one account asked or paid for is not shown to the next.
            if user != c?.userID { store.clearOutcome(); store.held = nil; user = c?.userID }
            Task { await store.deliverUnfinished() }
        }
        // A purchase that met no network goes out when it is back.
        network.pathUpdateHandler = { update in
            let now = update.status == .satisfied
            Task { @MainActor in
                defer { online = now }
                if now, !online { await store.deliverUnfinished() }
            }
        }
        network.start(queue: .global(qos: .utility))
        return store
    }

    /// Who bills the account: "web", "apple" (with the product), "google_play" or "none", and the plan it bills.
    static func billing(_ c: LiveContext) async throws -> (source: String, productID: String?, held: HeldPlan?) {
        do {
            let answer = try await LivePlanBackend(context: c).accountPlan()
            return (answer.source, answer.apple["product_id"] as? String, LivePlanBackend.held(answer.plan, answer.source, answer.apple))
        } catch let refused as AccountKitError {
            // A plan is offered only when the server says who bills the account.
            throw DriveError(kind: .other, code: refused.code, text: "Your plan could not be checked. Try again.")
        }
    }
}
