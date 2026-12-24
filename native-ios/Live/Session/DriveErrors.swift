import DriveCore
import Foundation

/// The one mapping from anything that fails to what a screen says.
extension DriveError {
    static let offline = DriveError(kind: .offline, code: "network", text: "Couldn't reach Beebeeb. Check your connection and try again.")
    static let silent = DriveError(kind: .other, code: "cancelled", text: "")
    static let sessionOver = DriveError(kind: .signedOut, code: "session_expired", text: "You've been signed out. Sign in again.")
    /// The owner ended the session from another device; the code is the server's.
    static let deviceRevoked = DriveError(kind: .signedOut, code: "device_revoked", text: sessionOver.text)
    /// The server's own words that the session is over; any other 401 says nothing about it.
    var endsSession: Bool { code == "account_deleted" || kind == .signedOut && ["unauthorized", "session_expired", "device_revoked"].contains(code) }
    private static let wentWrong = "Something went wrong. Try again."

    init(_ error: Error) {
        switch error {
        case let e as DriveError: self = e
        case is CancellationError: self = .silent
        case let e as URLError: self = e.code == .cancelled ? .silent : .offline
        case let e as ServiceError: self.init(service: e)
        case let e as UploadError:
            switch e {
            case .Network: self = .offline
            case let .ServerError(status, _), let .ClientError(status, _): self.init(status: Int(status))
            case let .RateLimited(seconds): self.init(wait: Int(seconds))
            default: self.init(kind: .other, code: "upload", text: "The upload didn't work. Try again.")
            }
        case let e as CryptoError:
            switch e {
            case .InvalidRecoveryPhrase: self.init(kind: .refused, code: "wrong_words", text: "Those 12 words aren't right. Check the spelling and the order.")
            case .Cancelled: self = .silent
            default: self.init(kind: .unreadable, code: "crypto", text: "This couldn't be decrypted on this iPhone.")
            }
        case let e as AuthFlowFfiError:
            switch e { case let .Flow(code, wait): self.init(flow: code, wait: wait) }
        case let e as SignupFlowFfiError:
            switch e { case let .Flow(code, wait): self.init(flow: code, wait: wait) }
        case let e as AccountFlowFfiError:
            switch e { case let .Failed(code, wait, store): self.init(flow: code, wait: wait, store: store) }
        case let e as KeyEntryFfiError:
            switch e { case let .KeyEntry(code): self.init(flow: code) }
        case let e as ShareFlowFfiError:
            switch e { case let .Flow(code): self.init(flow: code) }
        case let e as OffersFfiError:
            switch e { case let .Offers(code): self.init(flow: code) }
        default: self.init(kind: .other, text: Self.wentWrong)
        }
    }

    /// A server answer that is not a success.
    init(_ answer: AuthHttpResponse) {
        let body = (try? JSONSerialization.jsonObject(with: Data(answer.bodyJson.utf8))) as? [String: Any]
        self.init(status: Int(answer.status), code: body?["error"] as? String ?? "", message: body?["message"] as? String,
                  wait: answer.retryAfterSecs.map(Int.init))
    }

    private init(wait seconds: Int) {
        self.init(kind: .waitSeconds(seconds), code: "rate_limited", text: "Too many tries. Wait \(seconds) seconds and try again.")
    }

    private init(status: Int, code: String = "", message: String? = nil, wait: Int? = nil) {
        let kind: Kind, text: String
        switch status {
        case 401: kind = .signedOut; text = "You've been signed out. Sign in again."
        case 402: kind = .needsPlan; text = "You need a plan for this."
        case 403: kind = .refused; text = "That isn't allowed on this account."
        case 404: kind = .notFound; text = "It isn't there anymore."
        case 409: kind = .conflict; text = "It changed in the meantime. Try again."
        case 413: kind = .storageFull; text = "Your storage is full."
        case 426: kind = .updateNeeded; text = "Update Beebeeb Drive to go on."
        case 429:
            self.init(wait: wait ?? 30)
            return
        case 500...: kind = .unreachable; text = "Beebeeb isn't answering. Try again in a moment."
        default: kind = .refused; text = Self.wentWrong
        }
        self.init(kind: kind, code: code, text: message ?? text)
    }

    private init(service error: ServiceError) {
        switch error {
        case .Network: self = .offline
        case let .RetryAfter(seconds): self.init(wait: Int(seconds))
        case .SessionExpired, .SessionRequired: self.init(status: 401, code: "session_expired")
        case .Authentication: self.init(kind: .refused, code: "wrong_password", text: "Incorrect password.")
        case .ScreenLocked: self.init(kind: .locked, code: "locked", text: "Unlock Beebeeb Drive first.")
        // Not an expired session: core stopped the work and keeps the stored session (ServiceError.VaultClosed).
        case .VaultClosed: self.init(kind: .locked, code: "vault_closed", text: "Unlock Beebeeb Drive first.")
        case .Quota: self.init(kind: .storageFull, code: "quota", text: "Your storage is full.")
        case let .Protected(detail): self.init(kind: .refused, code: "protected", text: detail)
        case .ConfirmationRequired: self.init(kind: .needsPassword, code: "confirmation_required", text: "Confirm with your password.")
        case .SecondFactorRequired: self.init(kind: .refused, code: "second_factor_required", text: "Enter your two-step code.")
        case .SecondFactorRejected: self.init(kind: .refused, code: "invalid_code", text: "That code isn't right.")
        case .DeletionAlreadyScheduled: self.init(kind: .conflict, code: "deletion_scheduled", text: "Deletion is already planned.")
        case .SubscriptionActive: self.init(kind: .refused, code: "subscription_active", text: "Cancel your subscription first.")
        case .StoreRenewalUnconfirmed:
            self.init(kind: .refused, code: "store_renewal_unconfirmed",
                      text: "Your plan is still being paid. Only you can stop it in the App Store or Google Play. Nothing was deleted.")
        case .EmailNotSent: self.init(kind: .other, code: "email_not_sent", text: "The email couldn't be sent. Try again.")
        case let .ShareRefused(code): self.init(flow: code)
        case .Crypto: self.init(kind: .unreadable, code: "crypto", text: "This couldn't be decrypted on this iPhone.")
        case .KeyUnavailable:
            self.init(kind: .unreadable, code: "key_unavailable", text: "Someone else added this file, and its key can't be read on this account.")
        case .StaleBaseVersion: self.init(kind: .conflict, code: "stale_base_version", text: "A newer version of this file was saved.")
        case .Storage: self.init(kind: .other, code: "storage", text: "Couldn't read or write on this iPhone.")
        case .Cancelled: self = .silent
        default: self.init(kind: .other, text: Self.wentWrong)
        }
    }

    private init(flow code: String, wait: UInt64? = nil, store: String? = nil) {
        if code == "rate_limited" || (wait != nil && ["rate_limited", "password_locked"].contains(code)) {
            self.init(wait: Int(wait ?? 30))
            return
        }
        let kind: Kind, text: String
        switch code {
        case "invalid_credentials": kind = .refused; text = "That email and password do not match an account."
        case "account_deleted": kind = .signedOut; text = "This account was deleted."
        case "invalid_email": kind = .refused; text = "That email address isn't right."
        case "wrong_code": kind = .refused; text = "That code is wrong or expired."
        case "password_too_short": kind = .refused; text = "Make the password longer."
        case "password_breached": kind = .refused; text = "That password is in a known data leak. Choose another one."
        case "password_mismatch": kind = .refused; text = "The passwords are not the same."
        case "phrase_word_mismatch": kind = .refused; text = "That word isn't right."
        case "invalid_phrase", "phrase_not_accepted": kind = .refused; text = "Those 12 words aren't right for this account."
        case "network": self = .offline; return
        case "server", "server_error": kind = .unreachable; text = "Beebeeb isn't answering. Try again in a moment."
        case "expired", "ticket_expired", "recovery_expired", "partial_token_expired": kind = .refused; text = "That took too long. Start again."
        case "pilot_key_required": kind = .refused; text = "Sign-up is by invitation for now."
        case "signup_web_only": kind = .refused; text = "Create your account at beebeeb.io, then sign in here."
        case "account_exists": kind = .refused; text = "Nothing was changed. Sign in with the password of that account."
        case "terms_version_stale": kind = .refused; text = "Nothing was stored. Stop here and start again, so you can read the new terms before you accept them."
        case "registration_failed": kind = .refused; text = "Nothing was stored. You can try again."
        case "store_renewal_unconfirmed", "managed_by_apple", "managed_by_google", "managed_by_store":
            kind = .refused; text = "Your plan is still being paid. Only you can stop it in the App Store or Google Play. Nothing was deleted."
        case "delete_subscription_active": kind = .refused; text = "Cancel your plan first. Nothing was deleted."
        case "delete_already_scheduled": kind = .conflict; text = "Deletion is already planned."
        case "delete_email_failed": kind = .other; text = "The email couldn't be sent. Try again."
        case "delete_not_scheduled": kind = .refused; text = "Nothing is scheduled to delete."
        case "link_invalid": kind = .refused; text = "That link isn't right or has expired."
        case "nothing_to_cancel": kind = .refused; text = "There is nothing to cancel."
        case "current_device": kind = .refused; text = "That is this device."
        case "device_not_found": kind = .notFound; text = "That device isn't on this account any more."
        case "no_email_change": kind = .refused; text = "There is no email change waiting."
        case "password_locked": kind = .refused; text = "Too many tries. Wait a moment and try again."
        case "unauthorized": kind = .signedOut; text = "You've been signed out. Sign in again."
        case "opaque_unavailable": kind = .other; text = "This can't be done right now. Try again in a moment."
        case "protocol", "out_of_order": kind = .other; text = Self.wentWrong
        default:
            // A store refusal that arrives with its own name: the store is in `store`.
            if ["managed_by_apple", "managed_by_google", "managed_by_store"].contains(store ?? "") || ["apple", "google_play"].contains(store ?? "") {
                kind = .refused; text = "Your plan is still being paid. Only you can stop it in the App Store or Google Play. Nothing was deleted."
            } else {
                kind = .refused; text = Self.wentWrong
            }
        }
        self.init(kind: kind, code: code, text: text)
    }
}
