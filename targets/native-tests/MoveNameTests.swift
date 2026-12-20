import XCTest

/// client-version-commitment 41: a move must send the name read now, never the cached one.
final class MoveNameTests: XCTestCase {
    private struct ReadFailed: Error {}

    func testMoveSendsTheFreshNameNotTheCachedCommitment() async throws {
        let sent = try await MoveName.nameEncryptedForMove(
            isFolder: false, cachedNameEncrypted: "{\"old\":1}", readCurrent: { "{\"new\":2}" })
        XCTAssertEqual(sent, "{\"new\":2}")
    }

    func testMoveStopsWhenTheCurrentNameCannotBeRead() async {
        do {
            _ = try await MoveName.nameEncryptedForMove(
                isFolder: false, cachedNameEncrypted: "{\"old\":1}", readCurrent: { throw ReadFailed() })
            XCTFail("a move must not fall back to the cached name")
        } catch is ReadFailed {
        } catch { XCTFail("unexpected \(error)") }
    }

    func testFolderMoveKeepsItsName() async throws {
        let sent = try await MoveName.nameEncryptedForMove(
            isFolder: true, cachedNameEncrypted: "folder-name", readCurrent: { XCTFail("no read for a folder"); return "x" })
        XCTAssertEqual(sent, "folder-name")
    }
}
