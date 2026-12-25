import DriveCore
import Foundation
import ImageIO
import Photos

// What today's engine used from the Expo module files, without Expo.

/// The existing server copy of a contacts or calendar backup (small: read whole, then opened chunk by chunk).
func downloadDecryptedFileToDisk(master: MasterKeyHandle, apiUrl: String, token: String, fileId: String,
                                 nameEncrypted: String, outputURL: URL) async throws -> Int {
    let base = apiUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    guard let url = URL(string: "\(base)/api/v1/files/\(fileId)/download") else { throw URLError(.badURL) }
    var request = URLRequest(url: url)
    ProvenanceHeaders.apply(to: &request)
    request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
    let (data, response) = try await URLSession.shared.data(for: request)
    guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode) else { throw URLError(.badServerResponse) }
    func header(_ name: String) -> Int? { Int(http.value(forHTTPHeaderField: name) ?? "") }
    let chunks = header("X-Chunk-Count") ?? 1
    let size = header("X-Original-Size") ?? max(0, data.count - PreviewChunkPlan.frameOverheadBytes)
    let plan = try PreviewChunkPlan(chunkCount: chunks, originalSize: size,
                                    plaintextChunkSize: chunks <= 1 ? size : header("X-Chunk-Size") ?? 4 << 20)
    let metadata = try SharedKeyOps.previewMetadata(master: master, fileId: fileId, nameEncrypted: nameEncrypted)
    let decryptor = try SharedKeyOps.chunkDecryptor(master: master, fileId: fileId, metadata: metadata)
    let pipeline = try PreviewChunkPipeline(
        plan: plan, outputURL: outputURL, decryptFrame: { try decryptor.pushFrame(frame: $0).data },
        finishDecryption: { _ = try decryptor.finish() }, onChunkDecrypted: { _, _ in })
    do {
        try pipeline.receive(data)
        return try pipeline.finish().plaintextSize
    } catch {
        pipeline.cleanup()
        throw error
    }
}

/// The original bytes of a library photo (iCloud allowed).
func photoPreviewImageSource(localIdentifier: String) async throws -> CGImageSource {
    let missing = DriveError(kind: .notFound, text: "The original of this photo is not on this iPhone.")
    guard let asset = PHAsset.fetchAssets(withLocalIdentifiers: [localIdentifier], options: nil).firstObject else { throw missing }
    let options = PHImageRequestOptions()
    options.version = .original
    options.isNetworkAccessAllowed = true
    options.deliveryMode = .highQualityFormat
    let data: Data? = await withCheckedContinuation { done in
        PHImageManager.default().requestImageDataAndOrientation(for: asset, options: options) { data, _, _, _ in
            done.resume(returning: data)
        }
    }
    guard let data, let source = CGImageSourceCreateWithData(data as CFData, nil) else { throw missing }
    return source
}

/// The server's cap on the wire is 8 MiB; nonce and tag take 28 bytes of it.
let photoPreviewMaxEncodedBytes = 8 * 1024 * 1024 - 28

enum PhotoPreviewRefusal: Error { case quota, refused(Int) }

/// Encrypts an encoded preview with the file key and sends it.
func photoPreviewEncryptAndPut(fileKey: FileKeyHandle, apiUrl: String, token: String, fileId: String, data: Data,
                               format: PhotoPreviewFormat, px: Int, expectedUser: String) async throws {
    let sealed = try fileKey.encryptChunk(plaintext: data)
    guard let url = URL(string: "\(apiUrl)/api/v1/files/\(fileId)/thumbnail/preview?format=\(format.rawValue)&px=\(px)") else {
        throw URLError(.badURL)
    }
    var request = URLRequest(url: url)
    ProvenanceHeaders.apply(to: &request)
    request.httpMethod = "PUT"
    request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
    request.setValue(expectedUser, forHTTPHeaderField: "X-Beebeeb-Expected-User")
    request.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
    let (body, response) = try await URLSession.shared.upload(for: request, from: sealed.nonce + sealed.ciphertext)
    let status = (response as? HTTPURLResponse)?.statusCode ?? 0
    guard (200..<300).contains(status) else {
        // A full account refuses every photo; any other 413 is this preview's size.
        if status == 413, String(decoding: body, as: UTF8.self).contains("quota_exceeded") { throw PhotoPreviewRefusal.quota }
        throw PhotoPreviewRefusal.refused(status)
    }
}

/// The engine calls this after an image upload. Best effort: the manifest is never touched.
enum PhotoPreviewAfterUpload {
    static func run(phAssetId: String, serverFileId: String, fileKey: FileKeyHandle, authToken: String, baseURL: String,
                    accountId: String) async {
        guard let setting = PhotoPreviewSettingStore.current(forAccount: accountId) else { return }
        do {
            let source = try await photoPreviewImageSource(localIdentifier: phAssetId)
            let encoded = try PhotoPreviewEncoder.encodeFittingCap(source: source, format: setting.format, longEdge: setting.px,
                                                                   maxBytes: photoPreviewMaxEncodedBytes)
            try await photoPreviewEncryptAndPut(fileKey: fileKey, apiUrl: baseURL, token: authToken, fileId: serverFileId,
                                                data: encoded.data, format: setting.format, px: setting.px, expectedUser: accountId)
        } catch {
            NSLog("[PhotoPreview] After-upload preview failed: \(error.localizedDescription)")
        }
    }
}

/// `ThumbnailEncryptUpload` asks here for the server and the session.
enum ThumbnailServiceModule {
    static func credentials() -> (URL, String)? {
        guard let base = BeebeebKeychainCore.loadString(key: BeebeebKeychainCore.apiBaseUrlKey).flatMap(URL.init(string:)),
              let token = BeebeebKeychainCore.loadString(key: BeebeebKeychainCore.sessionTokenKey), !token.isEmpty
        else { return nil }
        return (base, token)
    }
}
