package io.beebeeb.drive.provider

import android.app.AuthenticationRequiredException
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.beebeeb.account.AccountState
import io.beebeeb.drive.MainActivity
import io.beebeeb.drive.live.DriveLive
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Who may read or write through the file picker: only a signed-in account whose app lock is not engaged.
 * The Files app shows the unlock or sign-in screen through the exception's pending intent.
 */
internal object ProviderGate {
    private val unlockAsked = AtomicBoolean(false)

    /** Called whenever the picker asks for an unlock or sign-in; lets the service tell the screens. */
    @Volatile
    var onUnlockAsked: (() -> Unit)? = null

    fun requireAccess(context: Context) {
        val c = runCatching { DriveLive.context }.getOrNull() ?: authRequired(context)
        val state = runCatching { c.account.state.value }.getOrNull()
        if (c.userId == null || state !is AccountState.SignedIn) authRequired(context)
        val lock = c.account.lock
        val lockOn = runCatching { lock.settings.value.on }.getOrDefault(false)
        val locked = runCatching { lock.locked.value }.getOrDefault(true)
        if (lockOn && locked) authRequired(context)
    }

    /** True once since the last call if the picker asked for unlock or sign-in. */
    fun takeUnlockRequest(): Boolean = unlockAsked.getAndSet(false)

    private fun authRequired(context: Context): Nothing {
        unlockAsked.set(true)
        runCatching { onUnlockAsked?.invoke() }
        throw AuthenticationRequiredException(
            SecurityException("Unlock Beebeeb to open these files."),
            pendingIntent(context),
        )
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
