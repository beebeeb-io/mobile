import Foundation

// ir-16: the guard every size-dependent String-returning AsyncFunction runs
// before resolving. Compiled with the shipped StringResolveGuard.swift.

var assertions = 0
func check(_ condition: @autoclosure () -> Bool, _ name: String) {
  guard condition() else {
    print("FAIL: \(name)")
    exit(1)
  }
  assertions += 1
  print("PASS: \(name)")
}

let limit = StringResolveGuard.maxUtf8Bytes
check(limit == 64 * 1024 * 1024, "the cap is 64 MB")

let atLimit = String(repeating: "a", count: limit)
let passed = try? StringResolveGuard.checked(atLimit, function: "decryptMetadata")
check(passed?.utf8.count == limit, "a 64 MB string passes unchanged")

let overLimit = atLimit + "b"
var rejected: Error?
do {
  _ = try StringResolveGuard.checked(overLimit, function: "decryptMetadata")
} catch {
  rejected = error
}
check(rejected is StringResolveGuard.TooLargeError, "a 64 MB + 1 string is rejected with a normal error")
check((rejected as? StringResolveGuard.TooLargeError)?.utf8Bytes == limit + 1, "the error carries the byte count")
check(rejected?.localizedDescription.contains("decryptMetadata") == true, "the error names the function")

// Multi-byte text is measured in UTF-8 bytes, not characters.
let euro = String(repeating: "\u{20AC}", count: limit / 3 + 1) // 3 bytes each
check(euro.count <= limit, "the multi-byte string has fewer characters than the cap")
check((try? StringResolveGuard.checked(euro, function: "x")) == nil, "multi-byte text over 64 MB of UTF-8 is rejected")

let short = try? StringResolveGuard.checked("short", function: "x")
check(short == "short", "a short fixed-size string passes")

print("string-resolve-guard: \(assertions) assertions, 0 failed")
