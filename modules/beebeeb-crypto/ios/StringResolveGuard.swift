import Foundation

// ir-16 (build 259 crash class): Expo converts a resolved Swift String into a
// JS string on the JS scheduler with no try/catch. Hermes throws RangeError
// "String length exceeds limit" above 268,435,456 characters, jsi turns that
// into a C++ exception and Swift traps, so the app dies instead of the promise
// rejecting. Every AsyncFunction whose returned String grows with its input or
// file size passes it through here first: above the cap it throws a normal
// error, which Expo rejects the promise with.
enum StringResolveGuard {
  /// 64 MB of UTF-8, far below the Hermes limit (a JS string is never longer
  /// in UTF-16 code units than its UTF-8 byte count).
  static let maxUtf8Bytes = 64 * 1024 * 1024

  struct TooLargeError: LocalizedError {
    let function: String
    let utf8Bytes: Int
    var errorDescription: String? {
      "\(function) result is too large to return (\(utf8Bytes) bytes, limit \(StringResolveGuard.maxUtf8Bytes))."
    }
  }

  /// Returns `value` unchanged when its UTF-8 byte count is at or under the cap; throws otherwise.
  static func checked(_ value: String, function: String) throws -> String {
    let bytes = value.utf8.count
    guard bytes <= maxUtf8Bytes else { throw TooLargeError(function: function, utf8Bytes: bytes) }
    return value
  }
}
