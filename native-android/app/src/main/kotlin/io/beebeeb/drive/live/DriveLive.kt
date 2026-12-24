package io.beebeeb.drive.live

import android.app.Application
import io.beebeeb.account.AccountClient
import io.beebeeb.account.AccountState
import io.beebeeb.drive.core.PlanInfo
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.live.backup.LiveBackup
import io.beebeeb.drive.live.files.LiveFiles
import io.beebeeb.drive.live.photos.LivePhotos
import io.beebeeb.drive.live.preview.LivePreview
import io.beebeeb.drive.live.sharing.LiveRequests
import io.beebeeb.drive.live.sharing.LiveSharing
import io.beebeeb.drive.live.system.LivePlan
import io.beebeeb.drive.live.system.LiveSettings
import io.beebeeb.drive.live.system.LiveSystem
import io.beebeeb.drive.live.transfers.LiveTransfers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The one door of the app to core's live layer: it makes the [LiveContext], builds the services the screens call and
 * follows the account package's state to open and close the session in core. Sign-out and device revocation run the
 * lists registered on the context.
 */
object DriveLive {
    private val planState = MutableStateFlow<PlanInfo?>(null)
    private val planActions = CopyOnWriteArrayList<suspend () -> Unit>()

    @Volatile
    private var started = false

    @Volatile
    private var liveContext: LiveContext? = null

    @Volatile
    private var liveServices: Services? = null

    @Volatile
    private var appScope: CoroutineScope? = null

    /** Core's client and session door. Usable after [start]. */
    val context: LiveContext
        get() = liveContext ?: error("DriveLive.start was not called")

    /** What the screens call. Usable after [start]. */
    val services: Services
        get() = liveServices ?: error("DriveLive.start was not called")

    /** The account's storage plan, null until it is read. */
    val plan: StateFlow<PlanInfo?> = planState.asStateFlow()

    /** Makes the live layer once, in `Application.onCreate`, and follows the account state from there. */
    fun start(app: Application, account: AccountClient, scope: CoroutineScope, onLeftBehind: (List<String>) -> Unit = {}) {
        if (started) return
        started = true
        val c = LiveContext.get(app, account, scope)
        liveContext = c
        c.onClose { planState.value = null }
        c.onRevoked { planState.value = null }
        appScope = scope
        val livePlan = LivePlan(c)
        onRefreshPlan { livePlan.refresh() }
        c.onOpen { planChanged() }
        val files = LiveFiles(c)
        val preview = LivePreview(c)
        preview.offlineKept = { id -> files.offlineKept(id) }
        liveServices = Services(
            files = files,
            transfers = LiveTransfers(c),
            preview = preview,
            photos = LivePhotos(c),
            backup = LiveBackup(c),
            sharing = LiveSharing(c),
            requests = LiveRequests(c),
            settings = LiveSettings(c),
            system = LiveSystem(c),
            plan = planState,
        )
        scope.launch {
            var current: String? = null
            account.state.buffer(Channel.UNLIMITED).collect { state ->
                when (state) {
                    is AccountState.SignedIn -> {
                        current = state.profile.userId
                        try {
                            c.open()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                        }
                    }
                    is AccountState.SignedOut -> {
                        planState.value = null
                        try {
                            if (state.notice == null) {
                                val stayed = c.leave(current)
                                if (stayed.isNotEmpty()) onLeftBehind(stayed)
                            } else {
                                c.close()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                        }
                        current = null
                    }
                    is AccountState.Loading -> Unit
                }
            }
        }
    }

    /** Only what has to tell the server. The rest goes once the state is SignedOut. */
    suspend fun signOut(): List<String> = liveContext?.signOut(needsServer = true) ?: emptyList()

    /** Runs what belongs to a device somebody signed out, then takes the session out of core. */
    suspend fun revoked(userId: String) {
        planState.value = null
        // Not made yet: the account package hears that nothing was removed, and asks again.
        (liveContext ?: error("DriveLive.start was not called")).revoked(userId)
    }

    /** Reads the plan again without holding anybody up: at opening and after the plan page. */
    fun planChanged() {
        appScope?.launch { refreshPlan() }
    }

    /** Asks whoever refreshes the plan to read it again; [Services.plan] follows. */
    suspend fun refreshPlan() {
        for (action in planActions) {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    /** Registers a refresher of the storage plan. */
    fun onRefreshPlan(action: suspend () -> Unit) {
        planActions += action
    }

    /** Puts the plan that was read; null when it is not known. */
    fun setPlan(info: PlanInfo?) {
        planState.value = info
    }
}
