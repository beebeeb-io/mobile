package io.beebeeb.drive.live

import android.app.Application
import io.beebeeb.account.AccountClient
import io.beebeeb.drive.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.beebeeb_uniffi.AuthHttpResponse
import uniffi.beebeeb_uniffi.EngineEventData
import uniffi.beebeeb_uniffi.EventStreamHandle
import uniffi.beebeeb_uniffi.NativeClientConfiguration
import uniffi.beebeeb_uniffi.NativeClientHandle
import uniffi.beebeeb_uniffi.RuntimeProfile
import uniffi.beebeeb_uniffi.ServiceException
import uniffi.beebeeb_uniffi.StoreHandle
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Core's client for this process and everything that belongs to the session around it: adopting the session the account
 * package keeps, the event stream, the request door and the lists that sign-out and revocation run.
 *
 * The client is made once per process. Every call into core runs on [io]. The token and the key are never kept in a field
 * and never written to a log: each time the session is adopted it is read from [AccountClient.session] in a local, core
 * copies the key, and the key handle is closed in the same block.
 */
class LiveContext private constructor(
    val app: Application,
    val account: AccountClient,
    private val scope: CoroutineScope,
) {
    /** The one dispatcher every call into core runs on. */
    val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

    val apiBase: String = BuildConfig.API_ORIGIN

    /** Account of the open session, or null when signed out. Not a secret. */
    @Volatile
    var userId: String? = null
        private set

    /** The store handle shared by the services of the open account, when one was opened. */
    @Volatile
    var store: StoreHandle? = null
        private set

    private val configuration = NativeClientConfiguration(
        apiBase = apiBase,
        clientName = "mobile-android",
        clientVersion = BuildConfig.VERSION_NAME,
        appId = BuildConfig.APPLICATION_ID,
        keychainService = "io.beebeeb.app.core",
        keychainAccessGroup = "",
        runtimeProfile = RuntimeProfile.APPLICATION,
    )

    val client: NativeClientHandle = runBlocking(io) { NativeClientHandle(configuration, null) }

    val events: EventStreamHandle = runBlocking(io) { client.events() }

    val http: Http = Http(this)

    @Volatile
    private var isOpen = false

    private val adoptLock = Mutex()
    private val lifecycle = Mutex()
    private val storeLock = Mutex()

    private val openActions = CopyOnWriteArrayList<suspend () -> Unit>()
    private val closeActions = CopyOnWriteArrayList<suspend () -> Unit>()
    private val signOutClearers = CopyOnWriteArrayList<SignOutClearer>()
    private val revokedActions = CopyOnWriteArrayList<suspend (String) -> Unit>()
    private val changedActions = CopyOnWriteArrayList<suspend () -> Unit>()
    private val eventActions = CopyOnWriteArrayList<suspend (EngineEventData) -> Unit>()
    private val closes = AtomicLong()
    private val changeSignal = Channel<Unit>(Channel.CONFLATED)

    private data class SignOutClearer(val name: String, val needsServer: Boolean, val clear: suspend () -> Boolean)

    init {
        scope.launch(io) { watchEvents() }
        scope.launch(io) {
            for (ignored in changeSignal) {
                delay(250)
                for (action in changedActions) {
                    try {
                        action()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    // Lists

    /** Runs when a session is adopted and the account is open. */
    fun onOpen(action: suspend () -> Unit) {
        openActions += action
    }

    /** Runs when the session ends, before core drops it. */
    fun onClose(action: suspend () -> Unit) {
        closeActions += action
    }

    /**
     * Runs before signing out, while the session still works. Clearers that need the server run first. [clear] returns
     * true when it cleared everything; false or an error leaves [name] behind for the person to read.
     */
    fun onSignOut(name: String, needsServer: Boolean = false, clear: suspend () -> Boolean) {
        signOutClearers += SignOutClearer(name, needsServer, clear)
    }

    /** Runs when somebody signed this device out. The account id is the account whose data must leave this phone. */
    fun onRevoked(action: suspend (String) -> Unit) {
        revokedActions += action
    }

    /** Runs, debounced, after core reports new files. */
    fun onFilesChanged(action: suspend () -> Unit) {
        changedActions += action
    }

    /** Sees every event from core, after the session events of this class were handled. */
    fun onEvent(action: suspend (EngineEventData) -> Unit) {
        eventActions += action
    }

    // Core's door

    /** Runs [work] on [io], after making sure a session was adopted. */
    suspend fun <T> rawCore(work: suspend () -> T): T {
        if (!isOpen) open()
        return withContext(io) { work() }
    }

    /**
     * Runs [work] on [io]. When core says the session is gone, asks the account package once more: a new token goes into
     * core, otherwise the account package is told the session was refused. The work itself is not run twice.
     */
    suspend fun <T> core(work: suspend () -> T): T = try {
        rawCore(work)
    } catch (e: ServiceException.SessionExpired) {
        refused(null)
        throw e
    } catch (e: ServiceException.SessionRequired) {
        refused(null)
        throw e
    }

    /** Sends a core request door request; see [Http]. */
    suspend fun send(request: uniffi.beebeeb_uniffi.AuthHttpRequest): AuthHttpResponse = http.send(request)

    // Session

    /** Adopts the session the account package keeps, if there is one. Called on sign-in and before core work. */
    suspend fun open() {
        adoptCurrent()
    }

    /**
     * Asks the account package for the session once more. When there is one its token is adopted again and true comes
     * back; otherwise the account package is told the session was refused and false comes back.
     */
    suspend fun refused(answer: AuthHttpResponse? = null): Boolean {
        val adopted = try {
            adoptCurrent()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
        if (adopted) return true
        account.sessionRefused(answer)
        return false
    }

    /** Tells the account package the answer was refused, without adopting again. */
    fun notifyRefused(answer: AuthHttpResponse? = null) {
        account.sessionRefused(answer)
    }

    private suspend fun adoptCurrent(): Boolean {
        val session = withContext(io) { account.session() } ?: return false
        val key = session.masterKey
        var keyClosed = false
        try {
            adoptLock.withLock {
                withContext(io) {
                    try {
                        client.adoptSession(session.userId, session.token, key)
                    } finally {
                        keyClosed = true
                        runCatching { key.close() }
                    }
                }
            }
        } finally {
            if (!keyClosed) runCatching { key.close() }
        }
        val user = session.userId
        var runClosedNow = false
        var runOpenedNow = false
        lifecycle.withLock {
            val old = userId
            if (isOpen && old != null && old != user) runClosedNow = true
            userId = user
            if (!isOpen || runClosedNow) {
                isOpen = true
                runOpenedNow = true
            }
        }
        if (runClosedNow) runClosed()
        if (runOpenedNow) runOpened()
        return true
    }

    /** Ends the open session in core and runs the close list. */
    suspend fun close() {
        var was = false
        lifecycle.withLock {
            was = isOpen || userId != null
            isOpen = false
            userId = null
        }
        if (!was) return
        runClosed()
        withContext(io) { runCatching { client.dropAdoptedSession() } }
        closeStore()
    }

    /** Runs the sign-out clearers: those that need the server first, then the others. Returns the names that stayed. */
    suspend fun signOut(): List<String> {
        val stayed = mutableListOf<String>()
        val all = signOutClearers.toList()
        for (needsServer in listOf(true, false)) {
            for (clearer in all) {
                if (clearer.needsServer != needsServer) continue
                val cleared = try {
                    clearer.clear()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (!cleared) stayed += clearer.name
            }
        }
        return stayed
    }

    /** Somebody signed this device out: stop local work, delete the account's data, then take the session out of core. */
    suspend fun revoked(accountId: String) {
        lifecycle.withLock { isOpen = false }
        runClosed()
        closeStore()
        for (action in revokedActions) {
            try {
                action(accountId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
        withContext(io) { runCatching { client.dropAdoptedSession() } }
        lifecycle.withLock { userId = null }
    }

    // Paths

    /** The folder of one account: `files/drive/<userId>/` in the app's private files. */
    fun userDir(userId: String): File = File(File(app.filesDir, "drive"), userId).also { it.mkdirs() }

    /** A named folder under the open account's private folder, made when missing. */
    fun dir(name: String, userId: String = requireNotNull(this.userId) { "not signed in" }): File =
        File(userDir(userId), name).also { it.mkdirs() }

    fun storePath(userId: String): String = File(userDir(userId), "store.sqlite").absolutePath

    val storePath: String
        get() = storePath(requireNotNull(userId) { "not signed in" })

    fun cacheDir(userId: String = requireNotNull(this.userId) { "not signed in" }): File = dir("cache", userId)

    fun stagingDir(userId: String = requireNotNull(this.userId) { "not signed in" }): File = dir("staging", userId)

    /** Opens the store of the open account once and shares it. */
    suspend fun openStore(): StoreHandle {
        store?.let { return it }
        return storeLock.withLock {
            store ?: withContext(io) {
                StoreHandle.open(storePath(requireNotNull(userId) { "not signed in" })).also { store = it }
            }
        }
    }

    private suspend fun closeStore() {
        val old = store
        store = null
        if (old != null) withContext(io) { runCatching { old.close() } }
    }

    // Events and changes

    fun filesChanged() {
        changeSignal.trySend(Unit)
    }

    private suspend fun watchEvents() {
        while (currentCoroutineContext().isActive) {
            val event = try {
                events.next(250uL)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                delay(250)
                continue
            }
            if (event != null) {
                try {
                    handleEvent(event)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
            }
        }
    }

    private suspend fun handleEvent(event: EngineEventData) {
        when (event.kind) {
            "files" -> filesChanged()
            "session_expired", "account_mismatch" -> refused(null)
        }
        for (action in eventActions) {
            try {
                action(event)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun runOpened() {
        var index = 0
        while (index < openActions.size) {
            val seen = closes.get()
            val action = openActions[index]
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
            if (closes.get() != seen) return
            index++
        }
    }

    private suspend fun runClosed() {
        closes.incrementAndGet()
        for (action in closeActions) {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private val lock = Any()

        @Volatile
        private var made: LiveContext? = null

        /** The one live context of this process; [client] is made only here. */
        fun get(app: Application, account: AccountClient, scope: CoroutineScope): LiveContext =
            made ?: synchronized(lock) { made ?: LiveContext(app, account, scope).also { made = it } }
    }
}
