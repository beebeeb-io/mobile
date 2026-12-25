import Foundation

@MainActor public protocol AccountService: AnyObject {
    var summary: AccountSummary? { get }
    var twoStep: any TwoStepService { get }
    var export: any ExportService { get }
    var deletion: any DeletionService { get }
    var words: any WordsService { get }
    func setName(_ name: String) async throws
    func changeEmail(_ email: String, password: String) async throws
    func changePassword(_ old: String, _ new: String) async throws
    func sessions() async throws -> [DeviceSession]
    func endSession(_ id: String) async throws
    func tracking() async throws -> Bool
    func setTracking(_ on: Bool) async throws
    func freeze() async throws
    func unfreeze() async throws
    /// The new address a code was sent to, until that code is confirmed; nothing has changed yet.
    var pendingEmail: String? { get }
    /// The second step of `changeEmail`: the code sent to the new address.
    func confirmEmailChange(_ code: String) async throws
    func resendEmailChangeCode() async throws
    func security() async throws -> SecurityOverview
    func checkup() async throws -> [CheckupFactor]
    /// Empty while `tracking()` is off.
    func activity(after: String?) async throws -> Page<AccountEvent>
    /// Signs out every session but this one.
    func endOtherSessions() async throws
    /// Throws `.notFound` for a wrong, used or expired code.
    func approvalRequest(_ code: String) async throws -> ApprovalRequest
    /// Hands the keys to the device that shows the request's code.
    func approve(_ request: ApprovalRequest, password: String) async throws
    func deny(_ request: ApprovalRequest) async throws
    /// The line under New password (DI-A67): core's strength rule and the leak check.
    func checkPassword(_ password: String) async throws -> PasswordVerdict
}

@MainActor public protocol TwoStepService: AnyObject {
    func isOn() async throws -> Bool
    func start() async throws -> (secret: String, url: URL)
    /// The backup codes.
    func confirm(_ code: String) async throws -> [String]
    func turnOff(_ code: String) async throws
    func status() async throws -> TwoStepStatus
    /// New backup codes; the old ones stop working.
    func newBackupCodes(_ code: String) async throws -> [String]
}

@MainActor public protocol ExportService: AnyObject {
    func state() async throws -> ExportState
    func request() async throws
    func open() async throws -> URL
}

@MainActor public protocol DeletionService: AnyObject {
    func overview() async throws -> DeletionOverview
    /// `code` is the two-step or backup code, when `overview` says one is needed. Throws `AppleRenewal` when a store (Apple
    /// or Google Play) goes on charging for the plan; `storeRenewalKnown`: the person was told so and goes on.
    func request(_ password: String, code: String?, storeRenewalKnown: Bool) async throws
    /// Asks the password itself (the session's password question) when the server wants it again.
    func resend(code: String?) async throws
    func cancel() async throws
}

public extension DeletionService {
    func request(_ password: String) async throws { try await request(password, code: nil, storeRenewalKnown: false) }
    func resend() async throws { try await resend(code: nil) }
}

@MainActor public protocol WordsService: AnyObject {
    func status() async throws -> WordsStatus
    func reveal() async throws -> [String]
    func add(_ words: [String]) async throws
}
