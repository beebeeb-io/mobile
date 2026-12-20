import Foundation

/// client-version-commitment 41. A File Provider move patches the item's `name_encrypted` together with
/// its `parent_id`. The cached row's sealed name can be older than the server's (the name or version was
/// changed elsewhere after the row was cached), and the server only checks the header of the name it is
/// given, so a cached copy would write an old version id and counter back. A file's name is therefore read
/// fresh before a move; a failed read throws before anything is sent. Folders carry no version.
enum MoveName {
  static func nameEncryptedForMove(
    isFolder: Bool,
    cachedNameEncrypted: String?,
    readCurrent: () async throws -> String
  ) async throws -> String? {
    if isFolder { return cachedNameEncrypted }
    return try await readCurrent()
  }
}
