import Foundation

/// ir-14 — the native Photos grid used to decide "did the items change?" by
/// joining every field of every item into one signature String (and a second
/// one for the layout). At 50,000 photos that built two multi-MB strings on
/// the main thread for every `items` prop, even when nothing had changed.
/// These checks compare the items themselves and stop at the first
/// difference. Pure Foundation so scripts/swift-tests can compile it.
protocol PhotoGridDiffItem: Equatable {
  var id: String { get }
  var monthKey: String { get }
  var monthLabel: String { get }
}

enum PhotoGridItemsDiff {
  /// Same items in the same order (field-for-field, via `==`).
  static func sameItems<Item: PhotoGridDiffItem>(_ lhs: [Item], _ rhs: [Item]) -> Bool {
    guard lhs.count == rhs.count else { return false }
    guard lhs.first?.id == rhs.first?.id, lhs.last?.id == rhs.last?.id else { return false }
    return lhs == rhs
  }

  /// Same cells in the same sections: only (id, monthKey, monthLabel)
  /// count. A difference here needs reloadData; anything else only a
  /// reconfigure of the visible cells.
  static func sameLayout<Item: PhotoGridDiffItem>(_ lhs: [Item], _ rhs: [Item]) -> Bool {
    guard lhs.count == rhs.count else { return false }
    guard lhs.first?.id == rhs.first?.id, lhs.last?.id == rhs.last?.id else { return false }
    for index in lhs.indices {
      let a = lhs[index]
      let b = rhs[index]
      if a.id != b.id || a.monthKey != b.monthKey || a.monthLabel != b.monthLabel {
        return false
      }
    }
    return true
  }

  /// True when the raw prop payload describes exactly `stored`, without
  /// building a new array: a cheap count plus first/last id check first,
  /// then one item at a time, stopping at the first difference. Any raw
  /// item that does not parse counts as a change (the caller then parses
  /// the whole payload and applies it).
  static func rawMatches<Item: PhotoGridDiffItem>(
    _ raw: [[String: Any]],
    stored: [Item],
    parse: ([String: Any]) -> Item?
  ) -> Bool {
    guard raw.count == stored.count else { return false }
    guard let firstRaw = raw.first, let lastRaw = raw.last,
          let firstStored = stored.first, let lastStored = stored.last else {
      // Both empty.
      return true
    }
    guard firstRaw["id"] as? String == firstStored.id,
          lastRaw["id"] as? String == lastStored.id else {
      return false
    }
    for index in raw.indices {
      guard let item = parse(raw[index]), item == stored[index] else { return false }
    }
    return true
  }
}
