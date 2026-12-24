package io.beebeeb.drive.live.preview

import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.TextDocument
import io.beebeeb.drive.live.LiveContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.beebeeb_uniffi.FileKeyHandle
import java.io.File

/**
 * The open editor's drafts, kept sealed on the phone under the account's vault key: nothing readable is written, and
 * signing out deletes them. [TextDocument.baseVersion] rides with the text so a draft can be sent to the right version.
 */
internal class Drafts(private val c: LiveContext) {
    fun keep(draft: TextDocument?, of: FileID) {
        try {
            val file = fileFor(of)
            if (draft == null) {
                runBlocking { withContext(Dispatchers.IO) { file.delete() } }
                return
            }
            val json = JSONObject()
            json.put("text", draft.text)
            if (draft.baseVersion != null) json.put("base", draft.baseVersion)
            val plain = json.toString().toByteArray(Charsets.UTF_8)
            runBlocking(Dispatchers.IO) {
                withKey(of) { key ->
                    val sealed = key.encryptChunk(plain)
                    val bytes = sealed.nonce + sealed.ciphertext
                    withContext(Dispatchers.IO) { writeAtomically(file, bytes) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }

    fun read(of: FileID): TextDocument? {
        return try {
            val file = fileFor(of)
            val raw = runBlocking { withContext(Dispatchers.IO) { if (file.isFile) file.readBytes() else null } } ?: return null
            if (raw.size <= NONCE_BYTES) return null
            val nonce = raw.copyOfRange(0, NONCE_BYTES)
            val cipher = raw.copyOfRange(NONCE_BYTES, raw.size)
            val plain = runBlocking(Dispatchers.IO) { withKey(of) { key -> key.decryptChunk(nonce, cipher) } }
            val obj = JSONObject(String(plain, Charsets.UTF_8))
            val text = obj.optString("text", "")
            val base = if (obj.has("base") && !obj.isNull("base")) obj.getString("base") else null
            TextDocument(id = of, text = text, baseVersion = base, kind = FileKind.Text, editable = true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    fun clear() {
        try {
            runBlocking {
                withContext(Dispatchers.IO) {
                    runCatching { c.dir("drafts").deleteRecursively() }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }

    /** Only key work, no server and no store: it does not wait for the one core thread, which a long upload can hold. */
    private suspend fun <T> withKey(of: FileID, work: suspend (FileKeyHandle) -> T): T {
        val master = c.account.session()?.masterKey ?: throw IllegalStateException("not signed in")
        try {
            val key = master.deriveFileKey("draft $of".toByteArray(Charsets.UTF_8))
            try {
                return work(key)
            } finally {
                runCatching { key.close() }
            }
        } finally {
            runCatching { master.close() }
        }
    }

    private fun fileFor(of: FileID): File {
        val dir = c.dir("drafts")
        val name = of.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(dir, "$name.draft")
    }

    private fun writeAtomically(file: File, bytes: ByteArray) {
        val dir = file.parentFile ?: return
        dir.mkdirs()
        val tmp = File.createTempFile("draft", ".tmp", dir)
        try {
            tmp.writeBytes(bytes)
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                file.writeBytes(bytes)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private companion object {
        const val NONCE_BYTES = 12
    }
}
