import AVFoundation
import ImageIO
import SDWebImageWebPCoder
import UIKit

/// Moves core's staged chunks. A background session, so a chunk under way finishes while the app is suspended.
/// `uploadFile` blocks: core calls it from the queue's own thread.
final class UploadTransport: NSObject, ChunkTransport, URLSessionTaskDelegate, @unchecked Sendable {
    static let sessionID = "io.beebeeb.app.uploads"
    private static weak var current: UploadTransport?
    private let base: URL
    private let lock = NSLock()
    private var waiting: [Int: DispatchSemaphore] = [:]
    private lazy var session: URLSession = {
        let configuration = URLSessionConfiguration.background(withIdentifier: Self.sessionID)
        configuration.timeoutIntervalForResource = 600
        return URLSession(configuration: configuration, delegate: self, delegateQueue: nil)
    }()

    init(base: URL) {
        self.base = base
        super.init()
        Self.current = self
    }

    /// Makes the session, so that iOS delivers what finished while the app was away.
    static func reattach() {
        if let current { _ = current.lock.withLock { current.session } }
    }

    func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) { LiveAppDelegate.uploadEventsFinished() }

    func uploadFile(location: String, headers: [String], bodyPath: String) -> UInt16 {
        guard let url = URL(string: location, relativeTo: base), FileManager.default.fileExists(atPath: bodyPath) else { return 0 }
        var request = URLRequest(url: url.absoluteURL)
        request.httpMethod = "PUT"
        for header in headers {
            guard let split = header.range(of: ": ") else { continue }
            request.addValue(String(header[split.upperBound...]), forHTTPHeaderField: String(header[..<split.lowerBound]))
        }
        let done = DispatchSemaphore(value: 0)
        let task = lock.withLock {
            let task = session.uploadTask(with: request, fromFile: URL(filePath: bodyPath))
            waiting[task.taskIdentifier] = done
            return task
        }
        task.resume()
        done.wait()
        return UInt16(clamping: (task.response as? HTTPURLResponse)?.statusCode ?? 0)
    }

    func downloadRange(location: String, start: UInt64?, end: UInt64?, maxBytes: UInt64) -> Data? { nil }
    func cancelBackground(tickets: [String]) -> Bool { true }
    func cancelAll() { lock.withLock { session }.getAllTasks { $0.forEach { $0.cancel() } } }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.withLock { waiting.removeValue(forKey: task.taskIdentifier) }?.signal()
    }
}

/// Core sizes, seals and sends thumbnails; this only draws them, as WebP like today's app and backup.
final class ThumbnailCodec: ImageCodecCallback, @unchecked Sendable {
    func encode(sourcePath: String, maxDimension: UInt32, quality: Float, format: String) -> Data? {
        guard let image = Self.picture(sourcePath, maxDimension) else { return nil }
        return SDImageWebPCoder.shared.encodedData(with: image, format: .webP,
                                                   options: [.encodeCompressionQuality: quality, .encodeFirstFrameOnly: true])
    }

    static func picture(_ sourcePath: String, _ maxDimension: UInt32) -> UIImage? {
        let url = URL(filePath: sourcePath)
        let options = [kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
                       kCGImageSourceThumbnailMaxPixelSize: maxDimension] as [CFString: Any] as CFDictionary
        var image = CGImageSourceCreateWithURL(url as CFURL, nil).flatMap { CGImageSourceCreateThumbnailAtIndex($0, 0, options) }
        if image == nil {
            let video = AVAssetImageGenerator(asset: AVURLAsset(url: url))
            video.appliesPreferredTrackTransform = true
            video.maximumSize = CGSize(width: Int(maxDimension), height: Int(maxDimension))
            image = try? video.copyCGImage(at: .zero, actualTime: nil)
        }
        return image.map { UIImage(cgImage: $0) }
    }
}
