package io.beebeeb.drive.live

import android.app.Application
import android.content.Context
import io.beebeeb.account.AccountClient
import io.beebeeb.account.AccountState
import io.beebeeb.account.SignedOutNotice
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
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

private val noLeftBehind: (List<String>) -> Unit = {}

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

    @Volatile
    private var remembered: String? = null

    @Volatile
    private var serverLeft: List<String> = emptyList()

    /** Told what stayed on the phone after a sign-out or a revoked device. */
    var onLeftBehind: (List<String>) -> Unit = noLeftBehind

    private fun accountPrefs(app: Application) = app.getSharedPreferences("drive_account", Context.MODE_PRIVATE)

    private fun last(app: Application): String? = accountPrefs(app).getString("user", null)

    /** Core's client and session door. Usable after [start]. */
    val context: LiveContext
        get() = liveContext ?: error("DriveLive.start was not called")

    /** What the screens call. Usable after [start]. */
    val services: Services
        get() = liveServices ?: error("DriveLive.start was not called")

    /** The account's storage plan, null until it is read. */
    val plan: StateFlow<PlanInfo?> = planState.asStateFlow()

    /** Makes the live layer once, in `Application.onCreate`, and follows the account state from there. */
    fun start(app: Application, account: AccountClient, scope: CoroutineScope, onLeftBehind: (List<String>) -> Unit = noLeftBehind) {
        if (started) return
        started = true
        if (onLeftBehind !== noLeftBehind) {
            val existing = this.onLeftBehind
            this.onLeftBehind = if (existing === noLeftBehind) {
                onLeftBehind
            } else {
                { names -> onLeftBehind(names); existing(names) }
            }
        }
        val c = LiveContext.get(app, account, scope)
        liveContext = c
        remembered = last(app)
        c.onClose {
            planState.value = null
            withContext(Dispatchers.Main) { AudioPlayer.stop() }
        }
        c.onRevoked {
            planState.value = null
            withContext(Dispatchers.Main) { AudioPlayer.stop() }
        }
        c.onRevoked { account ->
            ProviderWrites.clearAccount(account)
            ProviderWrites.forget()
        }
        c.onSignOut("provider-writes", needsServer = false) {
            val uid = c.userId ?: remembered ?: last(app)
            if (uid != null) ProviderWrites.clearAccount(uid)
            ProviderWrites.forget()
            true
        }
        appScope = scope
        val livePlan = LivePlan(c)
        onRefreshPlan { livePlan.refresh() }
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
        c.onFilesChanged { planChanged() }
        scope.launch {
            account.state.buffer(Channel.UNLIMITED).collect { state ->
                when (state) {
                    is AccountState.SignedIn -> {
                        remembered = state.profile.userId
                        try {
                            val old = last(app)
                            if (old != null && old != state.profile.userId) {
                                remembered = old
                                c.signOut(needsServer = false)
                                withContext(Dispatchers.IO) {
                                    File(File(app.filesDir, "drive"), old).deleteRecursively()
                                    File(app.cacheDir, "export").deleteRecursively()
                                }
                            }
                            withContext(Dispatchers.IO) {
                                accountPrefs(app).edit().putString("user", state.profile.userId).commit()
                            }
                            remembered = state.profile.userId
                            c.open()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                        }
                    }
                    is AccountState.SignedOut -> {
                        val uid = c.userId ?: last(app)
                        val keep = state.notice == SignedOutNotice.SessionEnded ||
                            state.notice == SignedOutNotice.AccountSuspended ||
                            state.notice == SignedOutNotice.KeysGone
                        planState.value = null
                        try {
                            if (uid != null && !keep) {
                                remembered = uid
                                val left = serverLeft + c.signOut(needsServer = false)
                                if (left.isNotEmpty()) this@DriveLive.onLeftBehind(left)
                            }
                            serverLeft = emptyList()
                            c.close()
                            if (uid != null && !keep) {
                                withContext(Dispatchers.IO) {
                                    File(File(app.filesDir, "drive"), uid).deleteRecursively()
                                    File(app.cacheDir, "export").deleteRecursively()
                                    accountPrefs(app).edit().remove("user").commit()
                                }
                                if (remembered == uid) remembered = null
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
