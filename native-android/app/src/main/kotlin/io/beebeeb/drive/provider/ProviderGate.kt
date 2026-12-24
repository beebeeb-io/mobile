package io.beebeeb.drive.provider

import android.app.AuthenticationRequiredException
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.beebeeb.account.AccountState
import io.beebeeb.drive.MainActivity
import io.beebeeb.drive.live.DriveLive
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Who may read or write through the file picker: only a signed-in account on an unlocked phone (DA-0746: it
 * follows the phone's own lock, never Beebeeb's app lock). The Files app shows the unlock or sign-in screen
 * through the exception's pending intent.
 */
internal object ProviderGate {
    private val unlockAsked = AtomicBoolean(false)

    /** Called whenever the picker asks for an unlock or sign-in; lets the service tell the screens. */
    @Volatile
    var onUnlockAsked: (() -> Unit)? = null

    /** Waits a moment for the live layer and the kept session, then asks the same question as [requireAccess]. */
    suspend fun ready(context: Context) {
        withTimeoutOrNull(10_000) {
            while (runCatching { DriveLive.context }.isFailure) delay(50)
            val c = DriveLive.context
            c.account.state.first { it != AccountState.Loading }
            if (c.userId == null && c.account.state.value is AccountState.SignedIn) runCatching { c.open() }
        }
        requireAccess(context)
    }

    fun requireAccess(context: Context) {
        val c = runCatching { DriveLive.context }.getOrNull() ?: authRequired(context)
        // The process was just started by the picker: give the account package a moment to adopt the kept session instead of asking at once.
        if (c.userId == null) {
            runCatching {
                runBlocking {
                    withTimeoutOrNull(5_000) {
                        while (c.userId == null && c.account.state.value !is AccountState.SignedOut) {
                            runCatching { c.open() }
                            if (c.userId == null) delay(50)
                        }
                    }
                }
            }
        }
        val state = runCatching { c.account.state.value }.getOrNull()
        if (c.userId == null || state !is AccountState.SignedIn) authRequired(context)
        // DA-0746: the Files app follows the phone's own lock, never Beebeeb's app lock.
        val keyguard = runCatching { context.getSystemService(KeyguardManager::class.java) }.getOrNull()
        if (keyguard?.isDeviceLocked == true) authRequired(context)
    }

    /** True once since the last call if the picker asked for unlock or sign-in. */
    fun takeUnlockRequest(): Boolean = unlockAsked.getAndSet(false)

    private fun authRequired(context: Context): Nothing {
        unlockAsked.set(true)
        runCatching { onUnlockAsked?.invoke() }
        throw AuthenticationRequiredException(
            SecurityException("Unlock your phone to open these files."),
            pendingIntent(context),
        )
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP,
        ).putExtra(EXTRA_FILES_UNLOCK, true)
        return PendingIntent.getActivity(
            context,
            REQUEST_FILES_UNLOCK,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Set on the intent that opens the app after the Files app asked for an unlock or sign-in. */
    const val EXTRA_FILES_UNLOCK = "files_unlock"

    private const val REQUEST_FILES_UNLOCK = 41
}
