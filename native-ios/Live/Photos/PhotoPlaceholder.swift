import DriveCore
import UIKit

/// The blurred placeholder of a photo or video: its BlurHash, sealed with the key of its thumbnail and sent and listed
/// next to it as `preview_sealed`. Made and opened only here.
enum PhotoPlaceholder {
    /// nil: the thumbnail goes without one.
    static func seal(_ picture: UIImage, fileKey: FileKeyHandle, fileId: String) -> String? {
        BlurHash.encode(picture).flatMap { try? fileKey.sealPhotoPreview(fileId: fileId, blurhash: $0) }
    }

    /// nil when it is not this file's.
    fileprivate static func open(_ sealed: String, _ key: MasterKeyHandle, _ id: FileID) -> CGImage? {
        guard let hash = try? key.deriveFileKey(fileId: Data(id.utf8)).openPhotoPreview(fileId: id, previewSealed: sealed) else { return nil }
        return BlurHash.decode(hash)
    }
}

/// The placeholders opened since the unlock.
@MainActor final class PhotoPlaceholders {
    private let c: LiveContext
    private let opened = NSCache<NSString, CGImage>()

    init(_ c: LiveContext) {
        self.c = c
        opened.countLimit = 1000
        // A lock and a sign-out both close.
        c.onClose { [opened] in opened.removeAllObjects() }
    }

    func picture(_ id: FileID, _ sealed: String) async -> CGImage? {
        guard let key = c.vaultKey else { return nil }
        let name = "\(id) \(sealed)" as NSString, closes = c.closes
        if let picture = opened.object(forKey: name) { return picture }
        let picture = await Task.detached(priority: .userInitiated) { PhotoPlaceholder.open(sealed, key, id) }.value
        guard let picture, closes == c.closes else { return nil }
        opened.setObject(picture, forKey: name)
        return picture
    }
}
