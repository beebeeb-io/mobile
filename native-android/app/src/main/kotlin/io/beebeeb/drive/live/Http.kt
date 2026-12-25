package io.beebeeb.drive.live

import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.DriveError.Kind
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uniffi.beebeeb_uniffi.AuthHttpRequest
import uniffi.beebeeb_uniffi.AuthHttpResponse
import uniffi.beebeeb_uniffi.ServiceException

/**
 * Core's request door, with the session refusal rule around it: when the server refuses the session, the account
 * package is asked once more. A new token goes into core and the request goes once more; without one the account
 * package is told the session was refused.
 */
class Http internal constructor(private val c: LiveContext) {
    suspend fun send(request: AuthHttpRequest): AuthHttpResponse {
        return try {
            val answer = c.rawCore { c.client.send(request) }
            if (!checksRefusal(request) || !isRefused(answer)) {
                answer
            } else {
                val adopted = c.refused(answer)
                if (!adopted) throw DriveErrors.of(answer)
                retryOnce(request)
            }
        } catch (e: ServiceException) {
            if (!checksRefusal(request) || !isSessionError(e)) throw DriveErrors.of(e)
            if (!c.refused(null)) throw DriveErrors.of(e)
            retryOnce(request)
        }
    }

    private suspend fun retryOnce(request: AuthHttpRequest): AuthHttpResponse {
        return try {
            val answer = c.rawCore { c.client.send(request) }
            if (checksRefusal(request) && isRefused(answer)) c.notifyRefused(answer)
            answer
        } catch (e: ServiceException) {
            if (checksRefusal(request) && isSessionError(e)) c.notifyRefused(null)
            throw DriveErrors.of(e)
        }
    }

    /** Sends a JSON request and returns the answer's object. A status outside 2xx becomes a [DriveError]. */
    suspend fun json(
        method: String,
        path: String,
        body: JSONObject? = null,
        needsSession: Boolean = true,
        confirmToken: String? = null,
    ): JSONObject {
        val answer = send(request(method, path, body?.toString(), needsSession, confirmToken))
        requireOk(answer)
        if (answer.bodyJson.isBlank()) return JSONObject()
        return try {
            JSONObject(answer.bodyJson)
        } catch (_: JSONException) {
            throw DriveError(Kind.Other, DriveErrors.wentWrong, "protocol")
        }
    }

    /** Sends a JSON request and returns the answer's array. A status outside 2xx becomes a [DriveError]. */
    suspend fun jsonArray(
        method: String,
        path: String,
        body: JSONObject? = null,
        needsSession: Boolean = true,
        confirmToken: String? = null,
    ): JSONArray {
        val answer = send(request(method, path, body?.toString(), needsSession, confirmToken))
        requireOk(answer)
        if (answer.bodyJson.isBlank()) return JSONArray()
        return try {
            JSONArray(answer.bodyJson)
        } catch (_: JSONException) {
            throw DriveError(Kind.Other, DriveErrors.wentWrong, "protocol")
        }
    }

    /** Sends a request and returns the answer's text as it came. A status outside 2xx becomes a [DriveError]. */
    suspend fun text(
        method: String,
        path: String,
        body: JSONObject? = null,
        needsSession: Boolean = true,
        confirmToken: String? = null,
    ): String {
        val answer = send(request(method, path, body?.toString(), needsSession, confirmToken))
        requireOk(answer)
        return answer.bodyJson
    }

    private fun request(
        method: String,
        path: String,
        bodyJson: String?,
        needsSession: Boolean,
        confirmToken: String?,
    ): AuthHttpRequest = AuthHttpRequest(
        method = method,
        path = path,
        bodyJson = bodyJson,
        needsSession = needsSession,
        confirmToken = confirmToken,
    )

    private fun requireOk(answer: AuthHttpResponse) {
        val status = answer.status.toInt()
        if (status !in 200..299) throw DriveErrors.of(answer)
    }

    private fun checksRefusal(request: AuthHttpRequest): Boolean {
        if (!request.needsSession) return false
        val path = request.path
        return !path.startsWith("/api/v1/auth/confirm") && !path.startsWith("/api/v1/auth/password-proof")
    }

    private fun isSessionError(error: ServiceException): Boolean =
        error is ServiceException.SessionExpired || error is ServiceException.SessionRequired

    private fun isRefused(answer: AuthHttpResponse): Boolean {
        return when (answer.status.toInt()) {
            401 -> true
            403 -> errorCode(answer) == "account_deleted"
            409 -> errorCode(answer) == "account_mismatch"
            else -> false
        }
    }

    private fun errorCode(answer: AuthHttpResponse): String = try {
        (JSONObject(answer.bodyJson).opt("error") as? String).orEmpty()
    } catch (_: JSONException) {
        ""
    }
}
