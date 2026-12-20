package expo.modules.beebeebcrypto

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.beebeeb_uniffi.CryptoException
import uniffi.beebeeb_uniffi.MasterKeyHandle

/**
 * Version-commitment bridge round trip (cvc 28): a rename seal keeps the version id and counter;
 * a replace seal counts +1 and takes a new id.
 */
@RunWith(AndroidJUnit4::class)
class VersionSealRoundTripTest {

  private val master = MasterKeyHandle.fromKeychainBytes(ByteArray(32) { (it + 7).toByte() })

  /** New file or replacement: open, push frame 0, seal the successor name, finish, release. */
  private fun write(registry: VersionEncryptorRegistry, fileId: String, current: String?, name: String,
                    extrasJson: String? = null): String {
    val plain = ByteArray(1024) { it.toByte() }
    val opened = VersionSealBridge.open(
      master,
      mapOf("fileId" to fileId, "fileSize" to plain.size.toDouble(), "currentNameEncrypted" to current),
      registry,
    )
    val id = opened["encryptorId"] as String
    VersionSealBridge.pushChunk(id, plain, registry)
    try {
      val sealed = VersionSealBridge.sealName(id, name, "text/plain", extrasJson, registry)
      VersionSealBridge.finish(id, registry)
      return sealed
    } finally {
      VersionSealBridge.release(id, registry)
    }
  }

  @Test
  fun renameKeepsIdAndCounter_replaceCountsUp() {
    val registry = VersionEncryptorRegistry()
    val fileId = UUID.randomUUID().toString()
    val key = SharedKeyOps.fileKey(master, fileId)

    val first = write(registry, fileId, null, "a.txt")
    val m1 = key.decryptFileMetadata(first)
    assertEquals("a.txt", m1.name)
    assertNotNull(m1.versionId)
    val c1 = m1.versionCounter!!

    val renamed = VersionSealBridge.sealRenameName(master, fileId, first, "b.txt", "text/plain")
    val m2 = key.decryptFileMetadata(renamed)
    assertEquals("b.txt", m2.name)
    assertArrayEquals(m1.versionId, m2.versionId)
    assertEquals(c1, m2.versionCounter)

    val replaced = write(registry, fileId, renamed, "b.txt")
    val m3 = key.decryptFileMetadata(replaced)
    assertEquals(c1 + 1u, m3.versionCounter)
    assertTrue(!m1.versionId!!.contentEquals(m3.versionId!!))
    assertEquals(0, registry.count)
  }

  /** cvc 46: the scanner's OCR extras reach core's seal; core refuses a key it owns, so a reserved key proves the path. */
  @Test
  fun ocrExtrasAreSealedWithTheName() {
    val registry = VersionEncryptorRegistry()
    val fileId = UUID.randomUUID().toString()
    val key = SharedKeyOps.fileKey(master, fileId)

    val sealed = write(registry, fileId, null, "scan.pdf", """{"note":"Invoice 42"}""")
    assertEquals("scan.pdf", key.decryptFileMetadata(sealed).name)

    assertThrows(CryptoException::class.java) {
      write(registry, UUID.randomUUID().toString(), null, "scan.pdf", """{"name":"clobber"}""")
    }
    assertEquals(0, registry.count)
  }

  @Test
  fun unreadableCurrentNameRejects_andUnknownEncryptorFails() {
    val registry = VersionEncryptorRegistry()
    val fileId = UUID.randomUUID().toString()
    assertThrows(VersionUnreadableException::class.java) {
      VersionSealBridge.sealRenameName(master, fileId, "not-a-sealed-name", "x.txt", null)
    }
    assertThrows(VersionSealException::class.java) { VersionSealBridge.finish("missing", registry) }
  }
}
