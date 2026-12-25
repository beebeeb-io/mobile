import DriveCore
import Foundation
import Observation

/// What the account may do (core reads the server's answer) and how much it uses.
@MainActor @Observable final class LivePlan {
    private(set) var info: PlanInfo?
    private let c: LiveContext

    init(_ c: LiveContext) {
        self.c = c
        c.onClose { [weak self] in self?.info = nil }
    }

    private func read(_ path: String) async throws -> AuthHttpResponse {
        try await c.send(AuthHttpRequest(method: "GET", path: path, bodyJson: nil, needsSession: true, confirmToken: nil))
    }

    func refresh() async throws {
        let user = c.userID
        // The onboarding document says what is allowed (the subscription alone calls a working allowance vault "needs a
        // plan"); only the subscription names the plan and its renewal.
        let document = try await read("/api/v1/onboarding")
        let subscription = try await read("/api/v1/billing/subscription")
        guard (200..<300).contains(subscription.status) else { throw DriveError(subscription) }
        let usage = try await c.core { try $0.files().storageUsage() }
        guard c.userID == user else { return }
        let billed = planAnswer(document: nil, subscription: subscription.bodyJson)
        // A document that could not be read this time leaves the last answer standing, so it locks nobody out. The
        // subscription decides only for a server that has no document, or nothing usable in it.
        let rights: PlanAnswer? = switch document.status {
        case 200: planAnswer(document: document.bodyJson, subscription: subscription.bodyJson)
        case 404, 405: billed
        default: nil
        }
        let names = ["none": "No plan", "personal": "Basic", "data_hoarder": "Business"]
        let body = (try? JSONSerialization.jsonObject(with: Data(subscription.bodyJson.utf8))) as? [String: Any]
        // Only a plan that will be charged again has a renewal date.
        let renewing = ["active", "trialing"].contains(body?["status"] as? String ?? "") && !(body?["canceled_at"] is String)
        let end = (body?["current_period_end"] as? String).flatMap {
            (try? Date($0, strategy: Date.ISO8601FormatStyle(includingFractionalSeconds: true))) ?? (try? Date($0, strategy: .iso8601))
        }
        let cycle: PlanInfo.Billing? = switch body?["billing_cycle"] as? String {
        case "monthly": .monthly
        case "yearly", "annual": .yearly
        default: nil
        }
        var next = PlanInfo(name: billed?.planName ?? names[usage.planName] ?? usage.planName.capitalized,
                            used: usage.usedBytes, limit: usage.limitBytes, mayUpload: info?.mayUpload ?? true,
                            readOnly: info?.readOnly ?? false, needsPlan: info?.needsPlan ?? false, notice: info?.notice,
                            renews: renewing ? end : nil, billing: renewing ? cycle : nil)
        if let rights {
            (next.mayUpload, next.readOnly, next.needsPlan, next.notice) = (rights.mayUpload, rights.readOnly, rights.needsPlan, rights.reason)
        }
        info = next
    }
}
