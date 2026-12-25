package io.beebeeb.drive.live

import io.beebeeb.account.backend.AccountKitError
import io.beebeeb.account.backend.Codes
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.DriveError.Kind
import kotlinx.coroutines.CancellationException
import org.json.JSONException
import org.json.JSONObject
import uniffi.beebeeb_uniffi.AccountFlowFfiException
import uniffi.beebeeb_uniffi.AuthFlowFfiException
import uniffi.beebeeb_uniffi.AuthHttpResponse
import uniffi.beebeeb_uniffi.CryptoException
import uniffi.beebeeb_uniffi.KeyEntryFfiException
import uniffi.beebeeb_uniffi.OffersFfiException
import uniffi.beebeeb_uniffi.ServiceException
import uniffi.beebeeb_uniffi.ShareFlowFfiException
import uniffi.beebeeb_uniffi.SignupFlowFfiException
import java.io.IOException

/** One mapping from everything that can go wrong to the [DriveError] a screen shows. */
object DriveErrors {
    val offline: DriveError = DriveError(
        Kind.Offline,
        "Couldn't reach Beebeeb. Check your connection and try again.",
        "network",
    )

    val silent: DriveError = DriveError(Kind.Other, "", "cancelled")

    val sessionOver: DriveError = DriveError(Kind.SignedOut, "You've been signed out. Sign in again.", "session_expired")

    const val wentWrong: String = "Something went wrong. Try again."

    private val unreadable: DriveError = DriveError(Kind.Unreadable, "This couldn't be decrypted on this phone.", "crypto")

    fun waitFor(seconds: Int): DriveError = DriveError(
        Kind.WaitSeconds(seconds),
        "Too many tries. Wait $seconds seconds and try again.",
        "rate_limited",
    )

    fun fromStatus(status: Int, code: String = "", message: String? = null, retryAfterSeconds: Int? = null): DriveError {
        if (status == 429) return waitFor(retryAfterSeconds ?: 30)
        fun error(kind: Kind, fallback: String, fallbackCode: String = ""): DriveError =
            DriveError(kind, message ?: fallback, code.ifEmpty { fallbackCode })
        return when (status) {
            401 -> error(Kind.SignedOut, "You've been signed out. Sign in again.", "session_expired")
            402 -> error(Kind.NeedsPlan, "You need a plan for this.")
            403 -> error(Kind.Refused, "That isn't allowed on this account.")
            404 -> error(Kind.NotFound, "It isn't there anymore.")
            409 -> error(Kind.Conflict, "It changed in the meantime. Try again.")
            413 -> error(Kind.StorageFull, "Your storage is full.")
            426 -> error(Kind.UpdateNeeded, "Update Beebeeb to go on.")
            in 500..599 -> error(Kind.Unreachable, "Beebeeb isn't answering. Try again in a moment.")
            else -> error(Kind.Refused, wentWrong)
        }
    }

    fun of(answer: AuthHttpResponse): DriveError {
        var code = ""
        var message: String? = null
        if (answer.bodyJson.isNotBlank()) {
            try {
                val json = JSONObject(answer.bodyJson)
                (json.opt("error") as? String)?.takeIf { it.isNotBlank() }?.let { code = it }
                (json.opt("message") as? String)?.takeIf { it.isNotBlank() }?.let { message = it }
            } catch (_: JSONException) {
            }
        }
        return fromStatus(answer.status.toInt(), code, message, answer.retryAfterSecs?.toInt())
    }

    fun flow(code: String, waitSeconds: Long? = null): DriveError {
        if (code == "rate_limited" || waitSeconds != null) return waitFor((waitSeconds ?: 30).toInt())
        return when (code) {
            "invalid_credentials" -> DriveError(Kind.Refused, "That email and password do not match an account.", code)
            "account_deleted" -> DriveError(Kind.SignedOut, "This account was deleted.", code)
            "invalid_email" -> DriveError(Kind.Refused, "That email address isn't right.", code)
            "wrong_code" -> DriveError(Kind.Refused, "That code is wrong or expired.", code)
            "password_too_short" -> DriveError(Kind.Refused, "Make the password longer.", code)
            "password_breached" -> DriveError(Kind.Refused, "That password is in a known data leak. Choose another one.", code)
            "password_mismatch" -> DriveError(Kind.Refused, "The passwords are not the same.", code)
            "phrase_word_mismatch" -> DriveError(Kind.Refused, "That word isn't right.", code)
            "invalid_phrase", "phrase_not_accepted" ->
                DriveError(Kind.Refused, "Those 12 words aren't right for this account.", code)
            "network" -> offline
            "server" -> DriveError(Kind.Unreachable, "Beebeeb isn't answering. Try again in a moment.", code)
            "expired", "ticket_expired", "recovery_expired" ->
                DriveError(Kind.Refused, "That took too long. Start again.", code)
            "pilot_key_required" -> DriveError(Kind.Refused, "Sign-up is by invitation for now.", code)
            else -> DriveError(Kind.Refused, wentWrong, code)
        }
    }

    fun of(error: Throwable): DriveError = when (error) {
        is DriveError -> error
        is CancellationException -> silent
        is ServiceException -> service(error)
        is CryptoException -> crypto(error)
        is AuthFlowFfiException -> when (error) {
            is AuthFlowFfiException.Flow -> flow(error.code, error.retryAfterSecs?.toLong())
            else -> DriveError(Kind.Other, wentWrong)
        }
        is SignupFlowFfiException -> when (error) {
            is SignupFlowFfiException.Flow -> flow(error.code, error.retryAfterSecs?.toLong())
            else -> DriveError(Kind.Other, wentWrong)
        }
        is AccountFlowFfiException -> when (error) {
            is AccountFlowFfiException.Failed -> flow(error.code, error.retryAfterSecs?.toLong())
            else -> DriveError(Kind.Other, wentWrong)
        }
        is KeyEntryFfiException -> when (error) {
            is KeyEntryFfiException.KeyEntry -> flow(error.code)
            else -> DriveError(Kind.Other, wentWrong)
        }
        is ShareFlowFfiException -> when (error) {
            is ShareFlowFfiException.Flow -> flow(error.code)
            else -> DriveError(Kind.Other, wentWrong)
        }
        is OffersFfiException -> when (error) {
            is OffersFfiException.Offers -> flow(error.code)
            else -> DriveError(Kind.Other, wentWrong)
        }
        is AccountKitError -> account(error)
        is IOException -> offline
        else -> DriveError(Kind.Other, wentWrong)
    }

    private fun service(error: ServiceException): DriveError = when (error) {
        is ServiceException.Network -> offline
        is ServiceException.RetryAfter -> waitFor(error.seconds.toInt())
        is ServiceException.SessionExpired, is ServiceException.SessionRequired -> sessionOver
        is ServiceException.Authentication -> DriveError(Kind.Refused, "Incorrect password.", "wrong_password")
        is ServiceException.ScreenLocked, is ServiceException.VaultClosed ->
            DriveError(Kind.Locked, "Unlock Beebeeb first.", "locked")
        is ServiceException.Quota -> DriveError(Kind.StorageFull, "Your storage is full.", "quota")
        is ServiceException.Protected -> DriveError(Kind.Refused, error.detail, "protected")
        is ServiceException.ConfirmationRequired ->
            DriveError(Kind.NeedsPassword, "Confirm with your password.", "confirmation_required")
        is ServiceException.SecondFactorRequired ->
            DriveError(Kind.Refused, "Enter your two-step code.", "second_factor_required")
        is ServiceException.SecondFactorRejected -> DriveError(Kind.Refused, "That code isn't right.", "invalid_code")
        is ServiceException.DeletionAlreadyScheduled ->
            DriveError(Kind.Conflict, "Deletion is already planned.", "deletion_scheduled")
        is ServiceException.SubscriptionActive ->
            DriveError(Kind.Refused, "Cancel your subscription first.", "subscription_active")
        is ServiceException.EmailNotSent ->
            DriveError(Kind.Other, "The email couldn't be sent. Try again.", "email_not_sent")
        is ServiceException.ShareRefused -> flow(error.code)
        is ServiceException.Crypto -> unreadable
        is ServiceException.KeyUnavailable -> DriveError(
            Kind.Unreadable,
            "Someone else added this file, and its key can't be read on this account.",
            "key_unavailable",
        )
        is ServiceException.StaleBaseVersion ->
            DriveError(Kind.Conflict, "A newer version of this file was saved.", "stale_base_version")
        is ServiceException.Storage -> DriveError(Kind.Other, "Couldn't read or write on this phone.", "storage")
        is ServiceException.Cancelled -> silent
        else -> DriveError(Kind.Other, wentWrong)
    }

    private fun crypto(error: CryptoException): DriveError = when (error) {
        is CryptoException.InvalidRecoveryPhrase -> DriveError(
            Kind.Refused,
            "Those 12 words aren't right. Check the spelling and the order.",
            "wrong_words",
        )
        is CryptoException.Cancelled -> silent
        else -> unreadable
    }

    private fun account(error: AccountKitError): DriveError = when (error.code) {
        Codes.OFFLINE -> offline
        Codes.SESSION_REFUSED -> sessionOver
        Codes.CANCELLED -> silent
        Codes.STORE -> DriveError(Kind.Other, "Couldn't read or write on this phone.", "storage")
        else -> flow(error.code, error.retryAfterSeconds)
    }
}

fun Throwable.toDriveError(): DriveError = DriveErrors.of(this)

fun AuthHttpResponse.toDriveError(): DriveError = DriveErrors.of(this)
