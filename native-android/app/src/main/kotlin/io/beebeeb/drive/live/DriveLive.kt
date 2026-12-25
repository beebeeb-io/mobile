package io.beebeeb.drive.live

import android.app.Application
import io.beebeeb.account.AccountClient
import io.beebeeb.account.AccountState
import io.beebeeb.account.SignedOutNotice
import io.beebeeb.account.backend.PlanState
import io.beebeeb.drive.areas.audio.AudioPlayer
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
import io.beebeeb.drive.provider.ProviderHub
import io.beebeeb.drive.provider.ProviderWrites
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The one door of the app to core's live layer: it makes the [LiveContext], builds the services the screens call and
 * follows the account package's state to open and close the session in core. Sign-out and device revocation run the
 * lists registered on the context.
 */
object DriveLive {
    private val planState = MutableStateFlow<PlanInfo?>(null)
    private val accountPlanState = MutableStateFlow<PlanState?>(null)
    private val planActions = CopyOnWriteArrayList<suspend () -> Unit>()

    @Volatile
    private var started = false

    @Volatile
    private var liveContext: LiveContext? = null

    @Volatile
    private var liveServices: Services? = null

    @Volatile
    private var appScope: CoroutineScope? = null

    @Volatile
    private var serverLeft: List<String> = emptyList()

    /** Core's client and session door. Usable after [start]. */
    val context: LiveContext
        get() = liveContext ?: error("DriveLive.start was not called")

    /** What the screens call. Usable after [start]. */
    val services: Services
        get() = liveServices ?: error("DriveLive.start was not called")

    /** The account's storage plan, null until it is read. */
    val plan: StateFlow<PlanInfo?> = planState.asStateFlow()

    /** The plan as the account package reads it (trial, where it was bought, what is deleted when); null until it is read. */
    val accountPlan: StateFlow<PlanState?> = accountPlanState.asStateFlow()

    /** Makes the live layer once, in `Application.onCreate`, and follows the account state from there. */
    fun start(app: Application, account: AccountClient, scope: CoroutineScope, onLeftBehind: (List<String>) -> Unit = {}) {
        if (started) return
        started = true
        val c = LiveContext.get(app, account, scope)
        liveContext = c
        c.onClose {
            forgetPlan()
            withContext(Dispatchers.Main) { AudioPlayer.stop() }
        }
        c.onRevoked {
            forgetPlan()
            withContext(Dispatchers.Main) { AudioPlayer.stop() }
        }
        ProviderHub.follow(app, c)
        appScope = scope
        val livePlan = LivePlan(c)
        onRefreshPlan { livePlan.refresh() }
        onRefreshPlan { livePlan.refreshAccountPlan() }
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
        c.onOpen {
            planChanged()
            ProviderWrites.restore(c)
        }
        // Only how much is used changes with the files; the plan itself is read at opening and after the plan page.
        c.onFilesChanged { scope.launch { runCatching { livePlan.refresh() } } }
        scope.launch {
            var current: String? = null
            account.state.buffer(Channel.UNLIMITED).collect { state ->
                when (state) {
                    is AccountState.SignedIn -> {
                        current = state.profile.userId
                        try {
                            // Clears first what another account left here.
                            c.open()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                        }
                    }
                    is AccountState.SignedOut -> {
                        // The same person can come back with the password alone: what waits to upload and unsaved text stay.
                        val keep = state.notice == SignedOutNotice.SessionEnded ||
                            state.notice == SignedOutNotice.AccountSuspended ||
                            state.notice == SignedOutNotice.KeysGone
                        val server = if (state.notice == null) serverLeft else emptyList()
                        serverLeft = emptyList()
                        forgetPlan()
                        try {
                            if (keep) {
                                c.close()
                            } else {
                                val stayed = server + c.leave(current)
                                if (stayed.isNotEmpty()) onLeftBehind(stayed)
                                current = null
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                        }
                    }
                    is AccountState.Loading -> Unit
                }
            }
        }
    }

    /** Only what has to tell the server. The rest goes once the state is SignedOut. */
    suspend fun signOut(): List<String> {
        serverLeft = liveContext?.signOut(needsServer = true) ?: emptyList()
        return emptyList()
    }

    /** Runs what belongs to a device somebody signed out, then takes the session out of core. */
    suspend fun revoked(userId: String) {
        forgetPlan()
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

    /** Puts the account package's plan that was read. */
    internal fun setAccountPlan(plan: PlanState?) {
        accountPlanState.value = plan
    }

    private fun forgetPlan() {
        planState.value = null
        accountPlanState.value = null
    }
}
