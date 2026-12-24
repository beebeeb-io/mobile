package io.beebeeb.drive

import android.app.Application
import com.google.firebase.FirebaseOptions
import io.beebeeb.account.AccountClient
import io.beebeeb.account.AccountState
import io.beebeeb.drive.account.AccountGate
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.system.PushRegistration
import io.beebeeb.drive.live.system.SettingsStore
import io.beebeeb.push.GoogleWaker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The parts that live as long as the app: the account door, the live services and where the screens are. Screens reach them through
 * [MainActivity]; a kit part that needs the account package's client (the account row, the proof, the lock setup) reads [account].
 */
class DriveApp : Application() {
    /** Work that goes on when a screen goes away. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var router: Router
        private set

    lateinit var gate: AccountGate
        private set

    /** What the screens call. Core's client, the session and the signed-out lists belong to [DriveLive] (P17). */
    val services: Services get() = DriveLive.services

    /** The account package's client, for the kit's shared parts. */
    val account: AccountClient get() = gate.account

    /** Google's push service for Drive's own notifications (P63); null when the build has no FCM values. */
    private var waker: GoogleWaker? = null

    /** True when our server can reach this phone through Google's push: values in the build and Google Play services on. */
    val pushAvailable: Boolean get() = waker?.available == true

    /** The last token Google gave this app; null until there is one and after signing out. */
    @Volatile
    private var pushToken: String? = null

    override fun onCreate() {
        super.onCreate()
        // Made before anything else, so a push that started this process finds Firebase's settings.
        waker = makeWaker()
        router = Router()
        gate = AccountGate(app = this, router = router)
        // P17's live layer takes the session from the account package into core and keeps the lists that sign-out and revocation run.
        DriveLive.start(this, gate.account, scope) { names -> router.setLeftBehind(router.leftBehind.value + names) }
        followPush()
    }

    /** Firebase's settings come from the build. Empty values mean no push: no waker, no error. */
    private fun makeWaker(): GoogleWaker? {
        val appId = BuildConfig.FCM_APP_ID
        val apiKey = BuildConfig.FCM_API_KEY
        val projectId = BuildConfig.FCM_PROJECT_ID
        val senderId = BuildConfig.FCM_SENDER_ID
        if (listOf(appId, apiKey, projectId, senderId).any { it.isBlank() }) return null
        return runCatching {
            val options = FirebaseOptions.Builder()
                .setApplicationId(appId)
                .setApiKey(apiKey)
                .setProjectId(projectId)
                .setGcmSenderId(senderId)
                .build()
            GoogleWaker(context = this, product = PRODUCT, options = options)
        }.getOrNull()
    }

    /**
     * The waker lives as long as the signed-in account: it starts when someone is signed in and forgets Google's token at signing out.
     * Each start asks Google for the token, and every token is registered with our server; a new token is registered again. Turning
     * Allow notifications back on after off registers again, since off unregistered this phone.
     */
    private fun followPush() {
        val push = waker ?: return
        scope.launch {
            var started = false
            gate.account.state.collect { state ->
                when (state) {
                    is AccountState.SignedIn -> if (!started) {
                        started = true
                        push.start(
                            onToken = { token ->
                                pushToken = token
                                scope.launch(Dispatchers.IO) { registerPush(token) }
                            },
                            onWake = { },
                        )
                    }
                    is AccountState.SignedOut -> {
                        started = false
                        pushToken = null
                        push.forget()
                    }
                    is AccountState.Loading -> Unit
                }
            }
        }
        scope.launch {
            services.settings.notifications.map { it.push }.distinctUntilChanged().drop(1).collect { on ->
                val token = pushToken
                if (on && token != null && gate.account.state.value is AccountState.SignedIn) {
                    registerPush(token)
                }
            }
        }
    }

    /** Tells the server to send Drive's notifications here. Offline or refused: the next start or token tries again. */
    private suspend fun registerPush(token: String) {
        if (gate.account.state.value !is AccountState.SignedIn) return
        if (!services.settings.notifications.value.push) return
        try {
            PushRegistration.register(DriveLive.context, SettingsStore.of(this), token)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Offline or refused: the next start of the app or the next token tries again.
        }
    }

    private companion object {
        const val PRODUCT = "drive"
    }
}
