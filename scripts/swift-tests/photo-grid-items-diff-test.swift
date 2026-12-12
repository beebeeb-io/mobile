import Foundation

// ir-14 — the native Photos grid's "did the items prop change?" check.
// The REAL shipped source (PhotoGridItemsDiff.swift) is compiled with this
// driver; NativePhotosGridView.swift itself needs ExpoModulesCore/UIKit, so
// its setItems flow is mirrored by GridHarness below and its source is
// checked for the signature builders this task removed.

var assertions = 0
var failures: [String] = []

func check(_ condition: @autoclosure () -> Bool, _ name: String) {
  assertions += 1
  if condition() {
    print("PASS: \(name)")
  } else {
    failures.append(name)
    print("FAIL: \(name)")
  }
}

struct Item: PhotoGridDiffItem {
  let id: String
  let monthKey: String
  let monthLabel: String
  let thumbnailUri: String?
  let isLocked: Bool
}

func parse(_ raw: [String: Any]) -> Item? {
  guard let id = raw["id"] as? String,
        let monthKey = raw["monthKey"] as? String,
        let monthLabel = raw["monthLabel"] as? String else { return nil }
  return Item(
    id: id,
    monthKey: monthKey,
    monthLabel: monthLabel,
    thumbnailUri: raw["thumbnailUri"] as? String,
    isLocked: raw["isLocked"] as? Bool ?? false
  )
}

/// Mirrors NativePhotosGridView.setItems / applyItems.
final class GridHarness {
  var currentItems: [Item] = []
  var applyCount = 0
  var reloadCount = 0
  var reconfigureCount = 0
  var fullParseCount = 0
  var scrolling = false
  var pending: [Item]?

  func setItems(_ raw: [[String: Any]]) {
    if PhotoGridItemsDiff.rawMatches(raw, stored: currentItems, parse: parse) {
      pending = nil
      return
    }
    fullParseCount += 1
    let next = raw.compactMap(parse)
    if PhotoGridItemsDiff.sameItems(next, currentItems) {
      pending = nil
      return
    }
    if scrolling, !PhotoGridItemsDiff.sameLayout(next, currentItems) {
      pending = next
      return
    }
    apply(next)
  }

  func apply(_ next: [Item]) {
    applyCount += 1
    if PhotoGridItemsDiff.sameLayout(next, currentItems) {
      reconfigureCount += 1
    } else {
      reloadCount += 1
    }
    currentItems = next
  }
}

func rawItems(_ count: Int, thumbnailFor: (Int) -> String? = { _ in nil }, idPrefix: String = "f") -> [[String: Any]] {
  (0..<count).map { index in
    var raw: [String: Any] = [
      "id": "\(idPrefix)\(index)",
      "monthKey": "2026-\(String(format: "%02d", 12 - index / 5000))",
      "monthLabel": "Month \(12 - index / 5000)",
      "isLocked": false,
    ]
    if let uri = thumbnailFor(index) { raw["thumbnailUri"] = uri }
    return raw
  }
}

let n = 50_000
let payload = rawItems(n)

// 1. 50,000 identical items twice: the second returns before apply.
let grid = GridHarness()
grid.setItems(payload)
check(grid.applyCount == 1 && grid.reloadCount == 1, "first 50k payload applies once with a reload")
check(grid.currentItems.count == n, "all 50k items stored")
let started = Date()
grid.setItems(payload)
let elapsed = Date().timeIntervalSince(started)
check(grid.applyCount == 1, "identical 50k payload returns before apply")
check(grid.fullParseCount == 1, "identical 50k payload builds no new item array")
print("INFO: identical 50k compare took \(Int(elapsed * 1000)) ms")
grid.setItems(payload)
check(grid.applyCount == 1, "third identical payload also returns before apply")

// 2. Cheap pre-checks catch count and first/last id changes.
check(!PhotoGridItemsDiff.rawMatches(Array(payload.dropLast()), stored: grid.currentItems, parse: parse), "count change is a change")
var lastChanged = payload
lastChanged[n - 1]["id"] = "other"
check(!PhotoGridItemsDiff.rawMatches(lastChanged, stored: grid.currentItems, parse: parse), "last id change is a change")
var parseCalls = 0
var firstChanged = payload
firstChanged[0]["id"] = "other"
let firstMatch = PhotoGridItemsDiff.rawMatches(firstChanged, stored: grid.currentItems) { raw -> Item? in
  parseCalls += 1
  return parse(raw)
}
check(!firstMatch && parseCalls == 0, "first id change is caught before any item is parsed")

// 3. A thumbnail change keeps the layout: reconfigure, no reload.
let withThumb = rawItems(n, thumbnailFor: { $0 == 25_000 ? "file:///t/25000.jpg" : nil })
grid.setItems(withThumb)
check(grid.applyCount == 2 && grid.reconfigureCount == 1 && grid.reloadCount == 1, "thumbnail change reconfigures without reload")
var lockChanged = withThumb
lockChanged[30_000]["isLocked"] = true
grid.setItems(lockChanged)
check(grid.applyCount == 3 && grid.reloadCount == 1, "lock flag change applies (not swallowed)")

// 4. A month label change is a layout change.
var relabeled = lockChanged
relabeled[10]["monthLabel"] = "Renamed"
grid.setItems(relabeled)
check(grid.reloadCount == 2, "month label change reloads")

// 5. An unparsable raw item counts as a change, never a silent match.
var broken = relabeled
broken[100].removeValue(forKey: "monthKey")
check(!PhotoGridItemsDiff.rawMatches(broken, stored: grid.currentItems, parse: parse), "unparsable item is not a match")

// 6. Layout change during scroll is queued; prop back to current drops it.
grid.scrolling = true
grid.setItems(rawItems(n, idPrefix: "g"))
check(grid.pending != nil && grid.applyCount == 4, "layout change while scrolling is queued")
grid.setItems(relabeled)
check(grid.pending == nil, "prop back to the shown items drops the queued payload")

// 7. Empty vs empty matches (first mount with no photos does nothing).
check(PhotoGridItemsDiff.rawMatches([], stored: [Item](), parse: parse), "empty matches empty")
check(PhotoGridItemsDiff.sameLayout([Item](), [Item]()), "empty layout matches empty")

// 8. The shipped grid no longer builds signature strings.
let gridSourcePath = "modules/beebeeb-crypto/ios/NativePhotosGridView.swift"
if let source = try? String(contentsOfFile: gridSourcePath, encoding: .utf8) {
  check(!source.contains("signature(for"), "NativePhotosGridView builds no signature String")
  check(!source.contains("joined(separator: \"\\u{1e}\")"), "NativePhotosGridView joins no item strings")
  check(source.contains("PhotoGridItemsDiff.rawMatches(rawItems, stored: currentItems"), "setItems compares raw items against stored items first")
} else {
  check(false, "read \(gridSourcePath) from the mobile repo root")
}

if failures.isEmpty {
  print("photo-grid-items-diff: \(assertions) assertions, 0 failed")
  exit(0)
}

print("photo-grid-items-diff: \(failures.count) of \(assertions) assertions FAILED")
exit(1)
