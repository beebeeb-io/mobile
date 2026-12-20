import Foundation

/// Encrypt a plaintext thumbnail blob and upload it to the server.
///
/// Encryption follows the same pattern as `NativeBackupEngine`:
///   1. Load master key from Secure Enclave-backed keychain
///   2. Derive the per-file AES-256-GCM key via `MasterKeyHandle.deriveFileKey`
///   3. Seal with `FileKeyHandle.encryptThumbnailFor` and the file's recorded pin
///
/// Credentials (baseURL + sessionToken) come from `ThumbnailServiceModule.credentials()`,
/// which is set by the JS layer via `setApiCredentials`.
public enum ThumbnailEncryptUpload {

    /// Seal plaintext thumbnail data for a file under the rule of its recorded pin
    /// (`recordedPin` = the `chunk_format` core read from the file's sealed name:
    /// 2 for new uploads, 0 unrecorded). Core seals a v2 file's thumbnail under the
    /// thumbnail subkey and refuses the raw file key for it. Returns the wire bytes.
    public static func encryptThumbnail(fileId: String, plaintext: Data, recordedPin: UInt8) async throws -> Data {
        let masterKey = try BeebeebCryptoBridge.requireMasterKey()
        let fileKey = try masterKey.deriveFileKey(fileId: Data(fileId.utf8))
        return try fileKey.encryptThumbnailFor(plaintext: plaintext, recordedPin: recordedPin)
    }

    /// The pin the file's sealed name records: opens `name_encrypted` with the file
    /// key (core refuses a plaintext name) and returns its `chunk_format`.
    public static func recordedPin(fileId: String, nameEncrypted: String) throws -> UInt8 {
        let masterKey = try BeebeebCryptoBridge.requireMasterKey()
        let fileKey = try masterKey.deriveFileKey(fileId: Data(fileId.utf8))
        return try fileKey.decryptFileMetadata(nameEncrypted: nameEncrypted).chunkFormat
    }

    /// GET `/api/v1/files/:id` and read the pin from its sealed name.
    public static func fetchRecordedPin(fileId: String) async throws -> UInt8 {
        guard let creds = ThumbnailServiceModule.credentials() else {
            throw NSError(
                domain: "BeebeebThumbnailGen", code: 401,
                userInfo: [NSLocalizedDescriptionKey: "no API credentials — call setApiCredentials first"]
            )
        }
        let (baseURL, token) = creds
        var req = URLRequest(url: baseURL.appendingPathComponent("api/v1/files/\(fileId)"))
        ProvenanceHeaders.apply(to: &req)
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        req.timeoutInterval = 30
        let (data, resp) = try await URLSession.shared.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200..<300).contains(http.statusCode),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let name = obj["name_encrypted"] as? String
        else {
            throw NSError(
                domain: "BeebeebThumbnailGen", code: (resp as? HTTPURLResponse)?.statusCode ?? 502,
                userInfo: [NSLocalizedDescriptionKey: "could not read the file's sealed name"]
            )
        }
        return try recordedPin(fileId: fileId, nameEncrypted: name)
    }

    /// PUT the encrypted thumbnail to `/api/v1/files/:id/thumbnail`.
    public static func put(fileId: String, ciphertext: Data) async throws {
        guard let creds = ThumbnailServiceModule.credentials() else {
            throw NSError(
                domain: "BeebeebThumbnailGen", code: 401,
                userInfo: [NSLocalizedDescriptionKey: "no API credentials — call setApiCredentials first"]
            )
        }
        let (baseURL, token) = creds

        let thumbnailURL = baseURL.appendingPathComponent("api/v1/files/\(fileId)/thumbnail")
        var req = URLRequest(url: thumbnailURL)
        ProvenanceHeaders.apply(to: &req)
        req.httpMethod = "PUT"
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        req.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        req.httpBody = ciphertext
        req.timeoutInterval = 30

        let (_, resp) = try await URLSession.shared.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw NSError(domain: NSURLErrorDomain, code: NSURLErrorBadServerResponse)
        }
        if http.statusCode == 429 {
            throw NSError(
                domain: "BeebeebThumbnailGen", code: 429,
                userInfo: [NSLocalizedDescriptionKey: "rate limited"]
            )
        }
        if http.statusCode == 413 {
            throw NSError(
                domain: "BeebeebThumbnailGen", code: 413,
                userInfo: [NSLocalizedDescriptionKey: "too large"]
            )
        }
        if http.statusCode >= 500 {
            throw NSError(
                domain: "BeebeebThumbnailGen", code: http.statusCode,
                userInfo: [NSLocalizedDescriptionKey: "server hiccup"]
            )
        }
        if http.statusCode >= 400 {
            throw NSError(
                domain: "BeebeebThumbnailGen", code: http.statusCode,
                userInfo: [NSLocalizedDescriptionKey: "client error"]
            )
        }
    }
}
