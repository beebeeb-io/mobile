import AVFoundation
import UniformTypeIdentifiers

/// Feeds a player from core's range reading; nothing decrypted is written to disk.
final class StreamLoader: NSObject, AVAssetResourceLoaderDelegate, Sendable {
    /// One reader for the whole playback: it opens what the parts share once.
    private let reader: RangeReaderHandle
    private let file: DownloadData
    private let type: String
    private let queue = DispatchQueue(label: "io.beebeeb.stream")

    init(_ reader: RangeReaderHandle, _ file: DownloadData, name: String) {
        self.reader = reader
        self.file = file
        type = UTType(filenameExtension: (name as NSString).pathExtension)?.identifier ?? UTType.mpeg4Movie.identifier
    }

    /// The asset keeps its delegate weakly: the caller holds this object.
    func asset(name: String) -> AVURLAsset {
        let ext = (name as NSString).pathExtension
        let asset = AVURLAsset(url: URL(string: "beebeeb-stream://\(file.fileId)/media.\(ext.isEmpty ? "mp4" : ext)")!)
        asset.resourceLoader.setDelegate(self, queue: queue)
        return asset
    }

    func resourceLoader(_ loader: AVAssetResourceLoader, shouldWaitForLoadingOfRequestedResource request: AVAssetResourceLoadingRequest) -> Bool {
        if let info = request.contentInformationRequest {
            info.contentType = type
            info.contentLength = Int64(clamping: file.sizeBytes)
            info.isByteRangeAccessSupported = true
        }
        guard let wanted = request.dataRequest else {
            request.finishLoading()
            return true
        }
        var offset = UInt64(wanted.requestedOffset)
        let end = wanted.requestsAllDataToEndOfResource ? file.sizeBytes : min(file.sizeBytes, offset + UInt64(wanted.requestedLength))
        let pending = request
        DispatchQueue.global(qos: .userInitiated).async { [reader, file] in
            do {
                // A chunk at a time, so that a seek does not wait behind a long read.
                let span = max(file.chunkSizeBytes, 1)
                while offset < end, !pending.isCancelled {
                    let next = min(end, (offset / span + 1) * span)
                    pending.dataRequest?.respond(with: try reader.read(start: offset, end: next))
                    offset = next
                }
                if !pending.isCancelled { pending.finishLoading() }
            } catch {
                if !pending.isCancelled { pending.finishLoading(with: error) }
            }
        }
        return true
    }
}
