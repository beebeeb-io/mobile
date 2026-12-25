package io.beebeeb.drive.live.backup

import android.content.SharedPreferences
import io.beebeeb.drive.BuildConfig
import io.beebeeb.drive.live.LiveContext
import io.beebeeb.drive.live.files.SyncDevice
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Registers this device and its backup session on the server the way the iPhone does: `POST /api/v1/clients/devices`
 * with platform `android`, then a `backup` session named "Android Camera Roll Backup" with `POST
 * /api/v1/clients/sessions` (or the first matching open session). Best effort: backup runs without it.
 */
internal object BackupRegister {
    const val KEY_DEVICE = "registered_device_id"
    const val KEY_SESSION = "backup_session_id"
    const val DEVICE_TITLE = "Android Camera Roll Backup"
    private const val CAMERA_ROLL = "Camera Roll"

    /** Returns the failure's words, or null when the device and session are known. */
    suspend fun register(c: LiveContext, p: SharedPreferences): String? {
        return try {
            val name = BackupFolder.deviceName(c.app)
            var registered = p.getString(KEY_DEVICE, null)
            if (registered.isNullOrBlank()) {
                val body = JSONObject()
                    .put("hostname", name)
                    .put("platform", "android")
                    .put("bb_version", BuildConfig.VERSION_NAME)
                val answer = c.http.json("POST", "/api/v1/clients/devices", body)
                val id = answer.optString("id").ifBlank {
                    answer.optJSONObject("device")?.optString("id").orEmpty()
                }
                if (id.isNotBlank()) {
                    registered = id
                    p.edit().putString(KEY_DEVICE, id).apply()
                }
            }
            val owner = registered?.takeIf { it.isNotBlank() } ?: SyncDevice.id(c)
            var session = p.getString(KEY_SESSION, null)
            if (session.isNullOrBlank()) {
                session = findSession(c, owner) ?: createSession(c, owner)
                if (!session.isNullOrBlank()) p.edit().putString(KEY_SESSION, session).apply()
            }
            if (session.isNullOrBlank()) "no backup session" else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e.message ?: e.javaClass.simpleName
        }
    }

    private suspend fun findSession(c: LiveContext, owner: String): String? {
        val answer = c.http.json("GET", "/api/v1/clients/sessions")
        val list = answer.optJSONArray("sessions") ?: JSONArray()
        for (i in 0 until list.length()) {
            val row = list.optJSONObject(i) ?: continue
            val device = row.optString("deviceId").ifBlank { row.optString("device_id") }
            val type = row.optString("sessionType").ifBlank { row.optString("session_type") }
            val status = row.optString("status")
            if (device == owner && type == "backup" && row.optString("name") == DEVICE_TITLE && status != "stopped") {
                val id = row.optString("id")
                if (id.isNotBlank()) return id
            }
        }
        return null
    }

    /** Tells the server that this phone's backup still works. */
    suspend fun beat(c: LiveContext, p: SharedPreferences) {
        val id = p.getString(KEY_SESSION, null)?.takeIf { it.isNotBlank() } ?: return
        try {
            c.http.json("POST", "/api/v1/clients/sessions/$id/heartbeat", JSONObject().put("status", "idle"))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // The next pass tells it again.
        }
    }

    /** Backup was turned off: nobody has to be warned that it stopped. */
    suspend fun stop(c: LiveContext, p: SharedPreferences) {
        val id = p.getString(KEY_SESSION, null)?.takeIf { it.isNotBlank() } ?: return
        p.edit().remove(KEY_SESSION).apply()
        try {
            c.http.json("PATCH", "/api/v1/clients/sessions/$id", JSONObject().put("status", "stopped"))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Turning it on again makes a new session.
        }
    }

    private suspend fun createSession(c: LiveContext, owner: String): String? {
        val body = JSONObject()
            .put("device_id", owner)
            .put("name", DEVICE_TITLE)
            .put("session_type", "backup")
            .put("local_path", CAMERA_ROLL)
            .put("remote_path", "/Backups/$CAMERA_ROLL")
            .put("heartbeat_interval_secs", 30)
            .put("alert_after_missed", 4)
        val answer = c.http.json("POST", "/api/v1/clients/sessions", body)
        return answer.optString("id").ifBlank {
            answer.optJSONObject("session")?.optString("id").orEmpty()
        }.ifBlank { null }
    }
}
