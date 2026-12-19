// Account sign-in for Drive iOS (epic account-signin, I1, I3, I6, I7).
//
// A thin driver over core's `account_signin` flow (UniFFI: AccountSignInFlow, AccountApprovalFlow).
// No protocol or key rule lives here: this file does the HTTP, the ASWebAuthenticationSession for
// "Sign in", the QR picture, and turns core's steps into plain dictionaries for the JS screens.
//
//  - Never log a code, QR text, token, key or callback address (I6.6). Nothing here calls
//    RuntimeTrace or print with such a value, and errors carry only core's error code.
//  - A 401 `device_revoked` surfaces as an error whose description is exactly "device_revoked"
//    (core raises it from the answer it is given). It is the only error the app wipes on (I6.5).
//  - The QR text stays in this file: JS gets a PNG of it, never the text.
//  - App lock, Face ID unlock and the shared keychain copy Pass reads are not touched here.
import AuthenticationServices
import CoreImage
import Foundation
import UIKit

/// An error whose `localizedDescription` is core's short code (`device_revoked`, `rate_limited`, …).
struct AccountSignInDriverError: LocalizedError {
  let code: String
  var errorDescription: String? { code }
}

final class AccountSignInDriver: NSObject, ASWebAuthenticationPresentationContextProviding {
  static let shared = AccountSignInDriver()

  /// The registry's id and the redirect only it may use (I5).
  static let clientId = "drive-ios"
  static let redirectUri = "beebeeb-drive://signin"
  static let callbackScheme = "beebeeb-drive"

  private let lock = NSLock()
  private var flow: AccountSignInFlow?
  private var approval: AccountApprovalFlow?
  private var base: URL?
  private var token: String?
  private var webSession: ASWebAuthenticationSession?
  private let session: URLSession = {
    let config = URLSessionConfiguration.ephemeral
    config.httpCookieStorage = nil
    config.httpShouldSetCookies = false
    config.urlCache = nil
    config.requestCachePolicy = .reloadIgnoringLocalCacheData
    return URLSession(configuration: config)
  }()

  // MARK: Transport

  private func send(_ request: AccountSigninRequest, base: URL, token: String?) async throws -> AuthHttpResponse {
    guard let url = URL(string: base.absoluteString.trimmingCharacters(in: CharacterSet(charactersIn: "/")) + request.path) else {
      throw AccountSignInDriverError(code: "bad_request")
    }
    var http = URLRequest(url: url, timeoutInterval: 30)
    http.httpMethod = request.method
    http.setValue("application/json", forHTTPHeaderField: "Accept")
    if let form = request.formBody {
      http.httpBody = Data(form.utf8)
      http.setValue(request.contentType, forHTTPHeaderField: "Content-Type")
    } else if let json = request.bodyJson {
      http.httpBody = Data(json.utf8)
      http.setValue("application/json", forHTTPHeaderField: "Content-Type")
    }
    if request.needsSession {
      guard let token else { throw AccountSignInDriverError(code: "no_session") }
      http.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
    }
    if let confirm = request.confirmToken {
      http.setValue(confirm, forHTTPHeaderField: "X-Confirm-Token")
    }
    let (data, response) = try await session.data(for: http)
    guard let status = response as? HTTPURLResponse else { throw AccountSignInDriverError(code: "no_response") }
    let retry = status.value(forHTTPHeaderField: "Retry-After").flatMap { UInt64($0) }
    return AuthHttpResponse(
      status: UInt16(clamping: status.statusCode),
      bodyJson: String(data: data, encoding: .utf8) ?? "",
      retryAfterSecs: retry
    )
  }

  /// Core's flow errors keep only their code; `device_revoked` keeps its own name.
  private func mapped(_ error: Error) -> Error {
    if let e = error as? AccountSigninFfiError {
      switch e {
      case .DeviceRevoked: return AccountSignInDriverError(code: "device_revoked")
      case .Flow(let code, _): return AccountSignInDriverError(code: code)
      }
    }
    return error
  }

  // MARK: The new device

  private func signedInDictionary(_ done: AccountSignedIn) throws -> [String: Any] {
    // The vault adopts the key through the same path as a new account. Needs core to export
    // MasterKeyHandle.exportForKeychain() in the shipped bindings (task 24 left it test-only).
    let key = try done.masterKey.exportForKeychain()
    return [
      "state": "done",
      "sessionToken": done.sessionToken ?? "",
      "sessionId": done.sessionId,
      "accountId": done.accountId,
      "email": done.email,
      "masterKey": Data(key),
    ]
  }

  private func step(_ step: AccountSignInStepFfi) throws -> [String: Any] {
    switch step {
    case .waiting(let secs): return ["state": "waiting", "secs": Int(secs)]
    case .done(let signedIn): return try signedInDictionary(signedIn)
    case .ended(let reason): return ["state": "ended", "reason": reason]
    }
  }

  /// "Sign in": the account page in ASWebAuthenticationSession. The callback address returns to
  /// the registered redirect; core checks it and collects the session and key.
  func browserSignIn(baseUrl: String, deviceName: String, version: String) async throws -> [String: Any] {
    guard let base = URL(string: baseUrl) else { throw AccountSignInDriverError(code: "bad_request") }
    do {
      let flow = try AccountSignInFlow(
        clientId: Self.clientId, deviceName: deviceName, deviceKind: "phone",
        version: version, redirectUri: Self.redirectUri)
      let shown = try flow.onStarted(response: try await send(try flow.start(), base: base, token: nil))
      guard let authorize = shown.authorizeUrl, let url = URL(string: authorize) else {
        throw AccountSignInDriverError(code: "protocol")
      }
      let callback: URL
      do {
        callback = try await openSession(url)
      } catch let e as ASWebAuthenticationSessionError where e.code == .canceledLogin {
        return ["state": "cancelled"]
      }
      let answer = try await send(try flow.finishRedirect(callbackUrl: callback.absoluteString), base: base, token: nil)
      return try step(try flow.onToken(response: answer))
    } catch {
      throw mapped(error)
    }
  }

  /// The sheet shows the account page only: no sign-up, plan or price link is added here, and the
  /// page itself omits them because the client id ends in `-ios` (I8). Not ephemeral, so a
  /// passkey or an earlier account-page sign-in in Safari still works.
  @MainActor
  private func openSession(_ url: URL) async throws -> URL {
    try await withCheckedThrowingContinuation { continuation in
      let web = ASWebAuthenticationSession(url: url, callbackURLScheme: Self.callbackScheme) { callback, error in
        if let callback {
          continuation.resume(returning: callback)
        } else {
          continuation.resume(throwing: error ?? AccountSignInDriverError(code: "failed"))
        }
      }
      web.presentationContextProvider = self
      web.prefersEphemeralWebBrowserSession = false
      self.lock.lock()
      self.webSession = web
      self.lock.unlock()
      if !web.start() { continuation.resume(throwing: AccountSignInDriverError(code: "failed")) }
    }
  }

  func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
    let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
    return scene?.windows.first(where: \.isKeyWindow) ?? scene?.windows.first ?? ASPresentationAnchor()
  }

  /// "Sign in with another device": no redirect, the QR and the 12 characters.
  func qrStart(baseUrl: String, deviceName: String, version: String) async throws -> [String: Any] {
    guard let base = URL(string: baseUrl) else { throw AccountSignInDriverError(code: "bad_request") }
    do {
      let flow = try AccountSignInFlow(
        clientId: Self.clientId, deviceName: deviceName, deviceKind: "phone",
        version: version, redirectUri: nil)
      let shown = try flow.onStarted(response: try await send(try flow.start(), base: base, token: nil))
      lock.lock()
      self.flow = flow
      self.base = base
      lock.unlock()
      return [
        "qrImage": try Self.qrImage(shown.qrText),
        "typedCode": shown.typedCode,
        "expiresIn": Int(shown.expiresIn),
      ]
    } catch {
      throw mapped(error)
    }
  }

  func qrPoll() async throws -> [String: Any] {
    lock.lock()
    let flow = self.flow
    let base = self.base
    lock.unlock()
    guard let flow, let base else { throw AccountSignInDriverError(code: "wrong_state") }
    do {
      let answer = try await send(try flow.poll(), base: base, token: nil)
      let result = try step(try flow.onToken(response: answer))
      if let state = result["state"] as? String, state != "waiting" { qrCancel() }
      return result
    } catch {
      throw mapped(error)
    }
  }

  func qrCancel() {
    lock.lock()
    flow = nil
    base = nil
    lock.unlock()
  }

  /// The QR text as a PNG data URI. The text itself is never handed to JavaScript.
  static func qrImage(_ text: String) throws -> String {
    guard let filter = CIFilter(name: "CIQRCodeGenerator") else { throw AccountSignInDriverError(code: "failed") }
    filter.setValue(Data(text.utf8), forKey: "inputMessage")
    filter.setValue("M", forKey: "inputCorrectionLevel")
    guard let output = filter.outputImage?.transformed(by: CGAffineTransform(scaleX: 10, y: 10)),
      let cg = CIContext().createCGImage(output, from: output.extent),
      let png = UIImage(cgImage: cg).pngData()
    else { throw AccountSignInDriverError(code: "failed") }
    return "data:image/png;base64," + png.base64EncodedString()
  }

  // MARK: The approver

  private func approvalDictionary(_ step: AccountApprovalStepFfi) -> [String: Any] {
    switch step {
    case .review(let f):
      return [
        "step": "review",
        "facts": [
          "requestId": f.requestId,
          "clientLabel": f.clientLabel,
          "via": f.via,
          "deviceName": f.deviceName,
          "deviceKind": f.deviceKind,
          "version": f.version,
          "expiresIn": Int(f.expiresIn),
          "measured": [
            "at": f.measured.at as Any,
            "country": f.measured.country as Any,
            "address": f.measured.address as Any,
            "sameNetwork": f.measured.sameNetwork as Any,
          ],
        ] as [String: Any],
      ]
    case .waitForDevice(let secs): return ["step": "wait", "secs": Int(secs)]
    case .approved: return ["step": "approved"]
    case .ended(let reason): return ["step": "ended", "reason": reason]
    case .send: return ["step": "ended", "reason": "failed"]
    }
  }

  /// Sends what core asks for until it has something to show.
  private func run(_ first: AccountApprovalStepFfi, approval: AccountApprovalFlow, base: URL, token: String) async throws -> [String: Any] {
    var current = first
    while case .send(let request) = current {
      current = try approval.onResponse(response: try await send(request, base: base, token: token))
    }
    return approvalDictionary(current)
  }

  private func current() throws -> (AccountApprovalFlow, URL, String) {
    lock.lock()
    defer { lock.unlock() }
    guard let approval, let base, let token else { throw AccountSignInDriverError(code: "wrong_state") }
    return (approval, base, token)
  }

  /// `via`: `scan` (the QR text) or `typed` (the 12 characters; only the first 4 reach the server).
  func approvalBegin(baseUrl: String, token: String, via: String, text: String) async throws -> [String: Any] {
    guard let base = URL(string: baseUrl) else { throw AccountSignInDriverError(code: "bad_request") }
    do {
      let approval = via == "scan" ? try AccountApprovalFlow.fromScan(scanned: text) : try AccountApprovalFlow.fromTyped(typed: text)
      lock.lock()
      self.approval = approval
      self.base = base
      self.token = token
      lock.unlock()
      return try await run(.send(request: try approval.start()), approval: approval, base: base, token: token)
    } catch {
      throw mapped(error)
    }
  }

  func approvalPoll() async throws -> [String: Any] {
    let (approval, base, token) = try current()
    do {
      let answer = try await send(try approval.poll(), base: base, token: token)
      return approvalDictionary(try approval.onResponse(response: answer))
    } catch {
      throw mapped(error)
    }
  }

  /// After Review and the iPhone's own user check (the JS screen asks Face ID first).
  func approvalApprove(master: MasterKeyHandle, accountId: String) async throws -> [String: Any] {
    let (approval, base, token) = try current()
    do {
      let result = try await run(.send(request: try approval.approve(masterKey: master, accountId: accountId)), approval: approval, base: base, token: token)
      if result["step"] as? String == "approved" { approvalClose() }
      return result
    } catch {
      throw mapped(error)
    }
  }

  func approvalDeny(reason: String) async throws -> [String: Any] {
    let (approval, base, token) = try current()
    do {
      let denied = try await run(
        .send(request: try approval.deny(reason: reason == "wrong_code" ? .wrongCode : .refused)),
        approval: approval, base: base, token: token)
      approvalClose()
      return denied
    } catch {
      throw mapped(error)
    }
  }

  func approvalClose() {
    lock.lock()
    approval = nil
    token = nil
    base = nil
    lock.unlock()
  }
}
