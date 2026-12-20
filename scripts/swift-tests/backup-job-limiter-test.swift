import Foundation

// fix-all 2026-12-14 — standalone swiftc test for `BackupJobLimiter`, compiled
// with the REAL shipped source (modules/beebeeb-crypto/ios/BackupJobLimiter.swift)
// by scripts/swift-ci/run-swift-tests.sh.
//
// The backup makes thumbnails for every uploaded photo, each job holding a
// decoded source image. Unbounded, 1,023 of them were alive at once (7.3 GB)
// in the real test. The limiter keeps that at its limit.
//
//   l1  never more than `limit` jobs at once, however many are started
//   l2  every job runs exactly once
//   l3  waiting jobs run in arrival order
//   l4  a limit below 1 still lets work through, one at a time
//   l5  the slot of a finished job is reusable (no slot is lost)

var failures: [String] = []
var total = 0
let failuresLock = NSLock()

func expect(_ condition: Bool, _ label: String) {
  failuresLock.lock()
  total += 1
  if !condition { failures.append(label) }
  failuresLock.unlock()
}

/// Counts what is running right now and the most that ever was.
final class Gauge: @unchecked Sendable {
  private let lock = NSLock()
  private var now = 0
  private var most = 0
  private var done = 0
  private var order: [Int] = []
  func enter(_ id: Int) {
    lock.lock(); now += 1; most = max(most, now); order.append(id); lock.unlock()
  }
  func leave() {
    lock.lock(); now -= 1; done += 1; lock.unlock()
  }
  var peak: Int { lock.lock(); defer { lock.unlock() }; return most }
  var finished: Int { lock.lock(); defer { lock.unlock() }; return done }
  var started: [Int] { lock.lock(); defer { lock.unlock() }; return order }
}

func runAll() async {
  // l1 + l2: 400 jobs through 3 slots.
  do {
    let limiter = BackupJobLimiter(limit: 3)
    let gauge = Gauge()
    await withTaskGroup(of: Void.self) { group in
      for id in 0..<400 {
        group.addTask {
          await limiter.acquire()
          gauge.enter(id)
          // Hold the slot across a suspension, as a thumbnail job does across its PUTs.
          try? await Task.sleep(nanoseconds: 200_000)
          gauge.leave()
          await limiter.release()
        }
      }
    }
    expect(gauge.peak <= 3, "l1: at most 3 jobs ran at once (saw \(gauge.peak))")
    expect(gauge.peak == 3, "l1: the 3 slots were all used (saw \(gauge.peak))")
    expect(gauge.finished == 400, "l2: every job ran once (\(gauge.finished) of 400)")
    expect(Set(gauge.started).count == 400, "l2: no job ran twice")
    let peakActive = await limiter.peakActive
    let active = await limiter.active
    let waiting = await limiter.waiting
    expect(peakActive == 3, "l1: the limiter's own peak is its limit (\(peakActive))")
    expect(active == 0, "l5: no slot is held when everything is done (\(active))")
    expect(waiting == 0, "l5: nothing is left waiting (\(waiting))")
  }

  // l3: with one slot, jobs that queue up run in the order they arrived.
  do {
    let limiter = BackupJobLimiter(limit: 1)
    let gauge = Gauge()
    await limiter.acquire() // hold the slot so the others queue up
    var tasks: [Task<Void, Never>] = []
    for id in 0..<20 {
      tasks.append(Task {
        await limiter.acquire()
        gauge.enter(id)
        gauge.leave()
        await limiter.release()
      })
      // Let this task reach the queue before the next one is started.
      while await limiter.waiting < id + 1 { await Task.yield() }
    }
    let queued = await limiter.waiting
    expect(queued == 20, "l3: 20 jobs wait behind the held slot (\(queued))")
    expect(gauge.finished == 0, "l3: nothing ran while the slot was held")
    await limiter.release()
    for task in tasks { await task.value }
    expect(gauge.started == Array(0..<20), "l3: waiting jobs ran in arrival order")
    expect(gauge.peak == 1, "l3: one at a time (\(gauge.peak))")
  }

  // l4: a nonsense limit is one slot, not zero (zero would stop every thumbnail).
  do {
    let limiter = BackupJobLimiter(limit: 0)
    let gauge = Gauge()
    await withTaskGroup(of: Void.self) { group in
      for id in 0..<25 {
        group.addTask {
          await limiter.run {
            gauge.enter(id)
            try? await Task.sleep(nanoseconds: 100_000)
            gauge.leave()
          }
        }
      }
    }
    expect(gauge.finished == 25, "l4: all 25 jobs ran with limit 0 (\(gauge.finished))")
    expect(gauge.peak == 1, "l4: limit 0 runs one job at a time (\(gauge.peak))")
  }

  // l5: `run` gives the slot back, and its result comes through.
  do {
    let limiter = BackupJobLimiter(limit: 2)
    var sum = 0
    for value in 1...50 {
      sum += await limiter.run { value }
    }
    expect(sum == 1275, "l5: run returns the job's result (\(sum))")
    let active = await limiter.active
    expect(active == 0, "l5: 50 sequential runs leave no slot held (\(active))")
  }
}

let finished = DispatchSemaphore(value: 0)
Task {
  await runAll()
  finished.signal()
}
finished.wait()

let failed = failures.count
if failed == 0 {
  print("backup-job-limiter: \(total) assertions, 0 failed")
} else {
  for failure in failures { print("FAIL: \(failure)") }
  print("backup-job-limiter: \(total - failed) pass, \(failed) fail")
  exit(1)
}
