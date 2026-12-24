import Foundation

@MainActor public protocol SessionService: AnyObject {
    var state: SessionState { get }
    /// The reason of an open password question (`stepUp`), nil when there is none.
    var passwordQuestion: String? { get }
    /// Why the person was signed out without asking for it (account deleted), ready to show; nil otherwise.
    var signedOutNotice: String? { get }
    /// nil = cancelled.
    func answerPassword(_ password: String?) async throws
    func start() async throws
    func retry() async throws
    /// A cancelled Face ID prompt throws a `DriveError` with empty text, so nothing is shown.
    /// Every unlock ends by itself: the service bounds its own waiting.
    func unlock(_ reason: String) async throws
    func unlock(password: String) async throws
    func unlock(words: [String]) async throws
    func lock()
    /// What stayed behind.
    func signOut() async throws -> [String]
    /// Going on takes another account's key off this iPhone: asked first (`.replaceKeyQuestion()`).
    var replacesKey: Bool { get }
    func answerReplace(_ yes: Bool)
    /// The words of the sign-up that just happened. Throws once they are gone; it never makes new words or a key.
    func newWords() async throws -> [String]
    /// Keys are positions 0 to 11.
    func confirmWords(_ words: [Int: String]) async throws
    func stepUp(_ reason: String) async throws -> Bool
    func continueAs() async throws -> AccountSummary?
    func acceptContinueAs() async throws
    func finishStep(_ step: AccountStep) async throws
    /// Confirms the account's e-mail with the mailed code and leaves the step.
    func confirmEmail(_ code: String) async throws
    /// Reads the plan again without restarting the session.
    func refreshPlan() async throws
    func canSignUp() async throws -> Bool
    func diagnostics() async throws -> String
    /// The server ended the session but this iPhone keeps its files: the "Backup and sync have stopped" banner.
    var sessionEnded: Bool { get }
    func signInAgain(password: String) async throws
    /// The e-mail of the account this iPhone holds, also while the app is locked.
    var accountEmail: String? { get }
    /// This run of the app made the account: "Your account is ready" (DI-A44) comes before the setup.
    var justSignedUp: Bool { get }
    /// false = "Sign in with another device" is not offered.
    var canSignInWithDevice: Bool { get }
    /// Asks another device to sign this iPhone in. Ending the reading task forgets the code; reading again asks anew.
    func signInWithDevice() -> AsyncStream<DeviceSignInState>
    /// "Open Drive" after `.approved`: keeps the session and key, and `state` moves on.
    func finishDeviceSignIn() async throws
}

public extension SessionService {
    // The server and core have no such sign-in for an app yet: not offered.
    var canSignInWithDevice: Bool { false }
    func signInWithDevice() -> AsyncStream<DeviceSignInState> {
        AsyncStream { $0.yield(.failed(.notAvailable)); $0.finish() }
    }
    func finishDeviceSignIn() async throws { throw DriveError.notAvailable }
}

/// What this iPhone shows while it asks another device to sign it in (DI-A07).
public struct DeviceSignInCode: Hashable, Sendable {
    /// "K7QM-4WTD", typed on the approving device.
    public var code: String
    /// What the QR code holds; it carries no code.
    public var link: URL
    public var expires: Date
    /// The name the approver is shown.
    public var deviceName: String
    public init(code: String, link: URL, expires: Date, deviceName: String) {
        self.code = code; self.link = link; self.expires = expires; self.deviceName = deviceName
    }
}

public enum DeviceSignInState: Hashable, Sendable {
    case waiting(DeviceSignInCode, reconnecting: Bool = false)
    /// `by` is the approving device, nil = not said.
    case approved(by: String?)
    case denied(by: String?)
    case expired
    /// Also "approved, but the keys did not arrive", in its text.
    case failed(DriveError)
}

@MainActor public protocol TakeoverService: AnyObject {
    /// Names of items that could not be read; once, and only with the app open.
    func run() async throws -> [String]
}
