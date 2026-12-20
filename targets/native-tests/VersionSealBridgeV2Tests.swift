import CryptoKit
import XCTest

/// client-version-commitment task 35. The iOS bridge (`VersionSealBridge.open`) opens its upload encryptor with
/// `ChunkEncryptorHandle.fromFileWithFileKey` (file path) or `forPushWithFileKey` (JS push path), then seals the name with
/// `FileKeyHandle.encryptNameForNextVersion(versionId:versionCounter:)` from `versionCommitment`. VersionSealBridge.swift
/// imports ExpoModulesCore and cannot compile into this host-less bundle, so this file drives the SAME production UniFFI
/// calls in the SAME order and pins what they must produce on core aceab719: frame 0 is a v2 frame (the decryptor pinned
/// to v2 opens it, a legacy replay is refused), the encryptor reports format 2, and the sealed name carries
/// chunkFormat 2 plus the commitment's version id and counter. A writer that emitted v1 frames, or a name without the
/// sealed version, fails here. `testBridgeSourceStillUsesTheKeyBasedWriters` guards that the bridge keeps calling them.
final class VersionSealBridgeV2Tests: XCTestCase {
    private let fileId = "file-35-v2"
    private let plaintext = Data((0..<4096).map { UInt8($0 & 0xff) })

    private func makeKey() throws -> FileKeyHandle {
        try FileKeyHandle.fromKeyBytes(key: Data(repeating: 0x35, count: 32))
    }

    private func plan() throws -> ChunkPlanResult {
        try planChunks(fileSizeBytes: UInt64(plaintext.count), profile: "mobile")
    }

    /// Drain a file-path encryptor the way the bridge + NativeManualUploader do: frame 0 at open, then the rest.
    private func fileFrames(_ key: FileKeyHandle) throws -> (ChunkEncryptorHandle, [Data]) {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("vseal35-\(UUID().uuidString).bin")
        try plaintext.write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        let enc = try ChunkEncryptorHandle.fromFileWithFileKey(
            fileKey: key, fileId: fileId, inputPath: url.path, chunkSizeBytes: try plan().chunkSizeBytes)
        var frames: [Data] = []
        while let c = try enc.nextChunk() { frames.append(c.data) }
        return (enc, frames)
    }

    private func pushFrames(_ key: FileKeyHandle) throws -> (ChunkEncryptorHandle, [Data]) {
        let enc = try ChunkEncryptorHandle.forPushWithFileKey(
            fileKey: key, fileId: fileId, fileSize: UInt64(plaintext.count), chunkSizeBytes: try plan().chunkSizeBytes)
        var frames: [Data] = []
        let size = Int(try plan().chunkSizeBytes)
        var offset = 0
        while offset < plaintext.count {
            let end = min(offset + size, plaintext.count)
            frames.append(try enc.pushChunk(plaintext: plaintext.subdata(in: offset..<end)).data)
            offset = end
        }
        return (enc, frames)
    }

    private func assertV2(_ label: String, key: FileKeyHandle, enc: ChunkEncryptorHandle, frames: [Data]) throws {
        XCTAssertFalse(frames.isEmpty, "\(label): no frames")
        XCTAssertEqual(try enc.chunkFormat(), 2, "\(label): encryptor must write chunk format 2, not v1")

        // The sealed name, built exactly like VersionEncryptorEntry.sealName.
        let commitment = try enc.versionCommitment(previousCounter: nil)
        XCTAssertEqual(commitment.versionCounter, 1, "\(label): a new item starts at counter 1")
        let sealedName = try key.encryptNameForNextVersion(
            filename: "35.bin", mimeType: nil, currentNameEncrypted: nil,
            versionId: commitment.versionId, versionCounter: commitment.versionCounter, extrasJson: nil)
        let meta = try key.decryptFileMetadata(nameEncrypted: sealedName)
        XCTAssertEqual(meta.chunkFormat, 2, "\(label): sealed name must record chunk format 2")
        XCTAssertEqual(meta.versionId, commitment.versionId, "\(label): sealed name must carry the version id of frame 0")
        XCTAssertEqual(meta.versionCounter, commitment.versionCounter, "\(label): sealed name must carry the counter")
        XCTAssertEqual(meta.name, "35.bin")

        // Frames must open under a v2-pinned decryptor built from that sealed record, and round-trip.
        let decryptor = try ChunkDecryptorHandle.forPushWithFileKeyHandle(fileKey: key, fileId: fileId, metadata: meta)
        var out = Data()
        for f in frames { out.append(try decryptor.pushFrame(frame: f).data) }
        _ = try decryptor.finish()
        XCTAssertEqual(out, plaintext, "\(label): v2 frames must round-trip")

        // A v1 frame (what a v1 writer emits) must be refused by that v2 pin.
        let legacy = SharedKeyBytes.wire(try key.encryptChunk(plaintext: Data("v1".utf8)))
        let pinned = try ChunkDecryptorHandle.forPushWithFileKeyHandle(fileKey: key, fileId: fileId, metadata: meta)
        XCTAssertThrowsError(try pinned.pushFrame(frame: legacy), "\(label): v1 frame must not open under the sealed v2 record")
    }

    func testFromFileWritesV2FramesAndSealedV2Name() throws {
        let key = try makeKey()
        let (enc, frames) = try fileFrames(key)
        try assertV2("fromFile", key: key, enc: enc, frames: frames)
    }

    func testForPushWritesV2FramesAndSealedV2Name() throws {
        let key = try makeKey()
        let (enc, frames) = try pushFrames(key)
        try assertV2("forPush", key: key, enc: enc, frames: frames)
    }

    func testFromFileAndForPushAgreeOnTheFrameFormat() throws {
        let key = try makeKey()
        let a = try fileFrames(key), b = try pushFrames(key)
        XCTAssertEqual(try a.0.chunkFormat(), try b.0.chunkFormat())
        XCTAssertEqual(a.1.count, b.1.count)
        XCTAssertEqual(a.1.first?.count, b.1.first?.count, "frame 0 layout must match across both paths")
    }

    func testBridgeSourceStillUsesTheKeyBasedWriters() throws {
        let src = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("modules/beebeeb-crypto/ios/VersionSealBridge.swift")
        let text = try String(contentsOf: src, encoding: .utf8)
        XCTAssertTrue(text.contains("ChunkEncryptorHandle.fromFileWithFileKey("), "bridge file path must use fromFileWithFileKey")
        XCTAssertTrue(text.contains("ChunkEncryptorHandle.forPushWithFileKey("), "bridge push path must use forPushWithFileKey")
        XCTAssertTrue(text.contains("encryptNameForNextVersion("), "bridge must seal the name with the commitment")
        XCTAssertFalse(text.contains("ChunkEncryptorHandle.forPush(masterKey"), "bridge must not use the master-key (legacy) writer")
        XCTAssertFalse(text.contains("ChunkEncryptorHandle.fromFile("), "bridge must not use the master-key (legacy) file writer")
    }
}

private enum SharedKeyBytes {
    /// Same wire shape as `SharedKeyOps.wire`: nonce || ciphertext.
    static func wire(_ e: EncryptedData) -> Data { e.nonce + e.ciphertext }
}
