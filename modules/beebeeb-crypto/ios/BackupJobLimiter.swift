import Foundation

/// fix-all 2026-12-14 — at most `limit` jobs run at a time; the rest wait in
/// arrival order and hold nothing but their arguments.
///
/// Why: the backup started one detached task per uploaded photo to make its
/// thumbnails, and every task fetched its 1600 px source image (about 7 MB
/// decoded) straight away. On a fast link uploads finish faster than
/// thumbnails are made, so the tasks piled up with their images. In the real
/// test (3,026 photos into a 46,000-photo library) the app held 1,023 decoded
/// images, 7.3 GB, and peaked at 17 GB. A phone kills the app long before.
public actor BackupJobLimiter {
  private let limit: Int
  private var running = 0
  private var peak = 0
  private var waiters: [CheckedContinuation<Void, Never>] = []

  public init(limit: Int) {
    self.limit = max(1, limit)
  }

  /// Returns when the caller may run. Every `acquire` is paired with one `release`.
  public func acquire() async {
    if running < limit {
      running += 1
      peak = max(peak, running)
      return
    }
    await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
      waiters.append(continuation)
    }
  }

  /// The caller is done: the job that has waited longest runs in its place.
  public func release() {
    if waiters.isEmpty {
      running = max(0, running - 1)
    } else {
      // The slot passes straight on, so `running` does not change.
      waiters.removeFirst().resume()
    }
  }

  /// Run `job` in a slot.
  public func run<T: Sendable>(_ job: @Sendable () async -> T) async -> T {
    await acquire()
    let result = await job()
    release()
    return result
  }

  public var active: Int { running }
  public var waiting: Int { waiters.count }
  /// The most jobs that ever ran at once.
  public var peakActive: Int { peak }
}
