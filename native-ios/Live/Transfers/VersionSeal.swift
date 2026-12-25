/// Today's `NativeManualUploader` compiles against these. The native app uploads through core's queue and never opens
/// an upload encryptor, so there is no entry to have.
enum VersionSealError: Error { case unknownEncryptor, wrongState(String) }

enum VersionEncryptorEntry {
    var readsFile: Bool { switch self {} }
    var chunkSizeBytes: UInt64 { switch self {} }
    var chunkCount: UInt64 { switch self {} }
    func expectedTotalCiphertext() throws -> UInt64 { switch self {} }
    func takeFrameZero() throws -> EncryptedChunkDto { switch self {} }
    func nextChunk() throws -> EncryptedChunkDto? { switch self {} }
    func finish() throws { switch self {} }
}

struct VersionEncryptorRegistry {
    static let shared = VersionEncryptorRegistry()
    func entry(_ id: String) throws -> VersionEncryptorEntry { throw VersionSealError.unknownEncryptor }
}
