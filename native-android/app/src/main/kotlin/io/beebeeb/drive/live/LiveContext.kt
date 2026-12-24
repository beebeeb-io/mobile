package io.beebeeb.drive.live

import android.app.Application
import android.content.Context
import io.beebeeb.account.AccountClient
import io.beebeeb.drive.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import uniffi.beebeeb_uniffi.AuthHttpResponse
import uniffi.beebeeb_uniffi.EngineEventData
import uniffi.beebeeb_uniffi.EventStreamHandle
import uniffi.beebeeb_uniffi.NativeClientConfiguration
import uniffi.beebeeb_uniffi.NativeClientHandle
import uniffi.beebeeb_uniffi.RuntimeProfile
import uniffi.beebeeb_uniffi.ServiceException
import uniffi.beebeeb_uniffi.StoreHandle
import java.io.File
import java.io.IOException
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
    /** Where every call into core runs: the calls block, so never on the main thread. Core guards its own state, so they may run side by side. */
    val io: CoroutineDispatcher = Dispatchers.IO

    val apiBase: String = BuildConfig.API_ORIGIN

    /** Account of the open session, or null when signed out. Not a secret. */
    @Volatile
    var userId: String? = null
        private set

    /** The open account, or else the one whose data is still on this phone. Not a secret. */
    val lastUser: String? get() = userId ?: owners.getString("user", null)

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
    private val storeLock = Mutex()

    /** Whose data is on this phone; still there after the app was stopped halfway a sign-out. Not a secret. */
    private val owners get() = app.getSharedPreferences("drive_owner", Context.MODE_PRIVATE)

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
        // Blocks one thread of its own, 250 ms at a time.
        scope.launch(Dispatchers.IO) { watchEvents() }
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
        if (adopted) {
            // The stored token can be the refused one: the account package asks the server itself.
            account.sessionRefused(answer)
            return true
        }
        account.sessionRefused(answer)
        return false
    }

    /** Tells the account package the answer was refused, without adopting again. */
    fun notifyRefused(answer: AuthHttpResponse? = null) {
        account.sessionRefused(answer)
    }

    private suspend fun adoptCurrent(): Boolean {
        var switched = false
        var opens = false
        var user = ""
        var previous: String? = null
        var oldStore: StoreHandle? = null
        adoptLock.withLock {
            val session = withContext(io) { account.session() } ?: return false
            try {
                withContext(io) { client.adoptSession(session.userId, session.token, session.masterKey) }
            } finally {
                runCatching { session.masterKey.close() }
            }
            user = session.userId
            previous = userId
            switched = isOpen && previous != null && previous != user
            opens = !isOpen || switched
            if (switched) {
                oldStore = store
                store = null
            }
            userId = user
            isOpen = true
        }
        // Whole or not at all: a screen that goes away halfway may not leave the account before this one half cleared, or this one half open.
        withContext(NonCancellable) {
            if (switched) runClosed()
            oldStore?.let { old -> withContext(io) { runCatching { old.close() } } }
            if (opens) {
                val owner = withContext(io) { owners.getString("user", null) }
                val old = owner?.takeIf { it != user } ?: previous?.takeIf { switched && it != user }
                if (old != null) {
                    clear(old)
                    removeFolder(old)
                    removeCopies()
                }
                withContext(io) { owners.edit().putString("user", user).commit() }
                runOpened()
            }
        }
        return true
    }

    /** Ends the open session in core and runs the close list. What is on the phone stays. */
    suspend fun close() {
        var was = false
        var user: String? = null
        var oldStore: StoreHandle? = null
        adoptLock.withLock {
            was = isOpen || userId != null
            user = userId
            oldStore = store
            isOpen = false
            userId = null
            store = null
        }
        if (!was) return
        runClosed()
        // Opened files are readable; the preview service cannot find them once userId is null.
        user?.let { id -> withContext(Dispatchers.IO) { runCatching { File(userDir(id), "cache/open").deleteRecursively() } } }
        adoptLock.withLock { if (!isOpen) withContext(io) { runCatching { client.dropAdoptedSession() } } }
        oldStore?.let { old -> withContext(io) { runCatching { old.close() } } }
    }

    /** Runs one half of the sign-out clearers. Returns the names that stayed. */
    suspend fun signOut(needsServer: Boolean): List<String> {
        val stayed = mutableListOf<String>()
        for (clearer in signOutClearers.toList()) {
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
        return stayed
    }

    /** Runs the clearers that need no server for [owner], also when that account is not open any more: they ask [userId] whose data goes. */
    private suspend fun clear(owner: String): List<String> {
        val before = userId
        userId = owner
        return try {
            signOut(needsServer = false)
        } finally {
            if (userId == owner) userId = before
        }
    }

    /** The person left the account: everything of it goes. Also finishes one that was cut off. [left]: who was signed in. */
    suspend fun leave(left: String?): List<String> {
        // The next account is open already; opening it cleared the one before.
        if (left != null && userId != null && userId != left) return emptyList()
        val owner = userId ?: withContext(io) { owners.getString("user", null) }
        if (owner == null) {
            close()
            return emptyList()
        }
        val stayed = clear(owner).toMutableList()
        close()
        if (removeFolder(owner)) withContext(io) { owners.edit().remove("user").commit() } else stayed += "file list"
        removeCopies()
        return stayed
    }

    /** Somebody signed this device out: everything of the account goes. Throws when something stayed; the account package then asks again. */
    suspend fun revoked(accountId: String) {
        withContext(Dispatchers.IO) {
            val owner = userId ?: owners.getString("user", null)
            if (owner == null || owner == accountId) {
                clear(accountId)
                for (action in revokedActions) {
                    try {
                        action(accountId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
                close()
                removeCopies()
            }
            if (!removeFolder(accountId)) throw IOException("account data stayed")
            if (owners.getString("user", null) == accountId) owners.edit().remove("user").commit()
            Unit
        }
    }

    /** Not through userDir(): that makes the folder again. */
    private suspend fun removeFolder(user: String): Boolean = withContext(Dispatchers.IO) {
        val folder = File(File(app.filesDir, "drive"), user)
        !folder.exists() || folder.deleteRecursively()
    }

    /** Readable copies outside the account's folder: exports, picked files, pictures of the camera, files of opened links, and what was shared to Beebeeb or edited in another app. */
    private suspend fun removeCopies() = withContext(Dispatchers.IO) {
        for (name in listOf("export", "add-picked", "camera", "received")) runCatching { File(app.cacheDir, name).deleteRecursively() }
        for (name in listOf("save-staging", "provider-writes")) runCatching { File(app.filesDir, name).deleteRecursively() }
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
                val user = requireNotNull(userId) { "not signed in" }
                val opened = StoreHandle.open(storePath(user))
                // Another account can have come while the file was opened.
                if (userId != user) {
                    runCatching { opened.close() }
                    error("not signed in")
                }
                opened.also { store = it }
            }
        }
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
            } else {
                // An empty answer: give the thread back and let cancellation in.
                yield()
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
