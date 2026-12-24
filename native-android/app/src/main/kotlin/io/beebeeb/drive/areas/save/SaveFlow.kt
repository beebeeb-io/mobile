package io.beebeeb.drive.areas.save

import android.app.Application
import android.content.Intent
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.beebeeb.account.AccountState
import io.beebeeb.account.LockMethod
import io.beebeeb.account.LockResult
import io.beebeeb.drive.DriveApp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.kit.AkIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** What "Save to Beebeeb" shows at this moment (DA-0901 to DA-0908b). */
sealed interface SavePhase {
    data object Checking : SavePhase
    data object Locked : SavePhase
    data object NoLock : SavePhase
    data object SignIn : SavePhase
    data object Unreadable : SavePhase
    data object Picker : SavePhase
    data object Saving : SavePhase
    data object Saved : SavePhase
    data object Failed : SavePhase
    data object StorageFull : SavePhase
}

/** One row of the saving sheet (DA-0903). */
data class SaveRow(val name: String, val symbol: AkIcon, val sub: String, val progress: Float)

data class SaveUi(
    val phase: SavePhase = SavePhase.Checking,
    val items: List<SharedItem> = emptyList(),
    val folderName: String = "",
    val rows: List<SaveRow> = emptyList(),
    val savedLine: String = "",
    val clash: String? = null,
    val busy: Boolean = false,
)

/**
 * The state and the work of the share activity. It lives across rotation; the upload itself runs in [DriveApp.scope] so that
 * it goes on when the sheet is put away (DA-0903).
 */
class SaveViewModel(application: Application) : AndroidViewModel(application) {
    internal val app = application as DriveApp
    internal val services get() = app.services
    private val account get() = app.account

    internal val _ui = MutableStateFlow(SaveUi())
    val ui: StateFlow<SaveUi> = _ui.asStateFlow()

    /** Set by the activity: closes it, also from a background coroutine. */
    var onFinish: (() -> Unit)? = null

    internal var items: List<SharedItem> = emptyList()
    private var started = false
    private var authed = false
    private var waitingSignIn = false
    internal var folderId: FileID? = null
    internal var folderLabel: String = ""
    internal var named: List<Pair<SharedItem, String>> = emptyList()
    internal var initialIds: Set<String> = emptySet()
    internal var ourIds: MutableSet<String> = mutableSetOf()
    internal var keepBothNames: List<Pair<SharedItem, String>> = emptyList()
    internal var cacheDir: File? = null
    internal var stagedFiles: List<StagedFile> = emptyList()
    internal var job: Job? = null
    internal var dismissed = false

    fun start(activity: FragmentActivity, intent: Intent, savedPhase: String?) {
        if (started) return
        val shared = ShareIn.read(app, intent)
        if (shared == null) {
            _ui.update { it.copy(phase = SavePhase.Unreadable) }
            started = true
            return
        }
        items = shared
        _ui.update { it.copy(items = shared) }
        when (savedPhase) {
            PHASE_AUTHED -> {
                started = true
                authed = true
                _ui.update { it.copy(phase = SavePhase.Picker) }
            }
            PHASE_SIGNIN -> {
                started = true
                waitingSignIn = true
                _ui.update { it.copy(phase = SavePhase.SignIn) }
                afterAuthIfSignedIn()
            }
            PHASE_SAVING -> {
                // The upload goes on in the background; this activity starts the choosing again.
                started = true
                authed = true
                _ui.update { it.copy(phase = SavePhase.Picker) }
            }
            else -> {
                started = true
                begin(activity)
            }
        }
    }

    /** The name the activity puts in its saved state. */
    fun phaseKey(): String = when (_ui.value.phase) {
        SavePhase.SignIn -> PHASE_SIGNIN
        SavePhase.Saving -> PHASE_SAVING
        SavePhase.Picker -> if (authed) PHASE_AUTHED else PHASE_PICKER
        SavePhase.Saved, SavePhase.Failed, SavePhase.StorageFull -> PHASE_SAVING
        else -> PHASE_PICKER
    }

    private fun begin(activity: FragmentActivity) {
        viewModelScope.launch {
            val lock = account.lock
            if (lock.settings.value.on) {
                if (lock.method == LockMethod.None) {
                    _ui.update { it.copy(phase = SavePhase.NoLock) }
                    return@launch
                }
                when (lock.unlock(activity)) {
                    LockResult.Confirmed -> Unit
                    LockResult.Unavailable -> {
                        _ui.update { it.copy(phase = SavePhase.NoLock) }
                        return@launch
                    }
                    LockResult.Cancelled, LockResult.Failed -> {
                        _ui.update { it.copy(phase = SavePhase.Locked) }
                        return@launch
                    }
                }
            }
            afterUnlock()
        }
    }

    /** Unlock in DA-0905 leads back to the lock prompt. */
    fun unlockAgain(activity: FragmentActivity) {
        viewModelScope.launch {
            _ui.update { it.copy(busy = true) }
            val result = try {
                withContext(Dispatchers.Main) { account.lock.unlock(activity) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                LockResult.Failed
            }
            _ui.update { it.copy(busy = false) }
            when (result) {
                LockResult.Confirmed -> afterUnlock()
                LockResult.Unavailable -> _ui.update { it.copy(phase = SavePhase.NoLock) }
                LockResult.Cancelled, LockResult.Failed -> _ui.update { it.copy(phase = SavePhase.Locked) }
            }
        }
    }

    private fun afterUnlock() {
        viewModelScope.launch {
            val state = account.state.first { it != AccountState.Loading }
            val session = if (state is AccountState.SignedIn) {
                withContext(Dispatchers.IO) { account.session() }
            } else {
                null
            }
            if (session == null) {
                waitingSignIn = true
                _ui.update { it.copy(phase = SavePhase.SignIn) }
                return@launch
            }
            runCatching { session.masterKey.close() }
            authed = true
            waitingSignIn = false
            ready()
        }
    }

    /** After Sign in on DA-0906: go on when the keys are on this phone now. */
    fun onSignInResult(ok: Boolean) {
        viewModelScope.launch {
            if (!ok) {
                _ui.update { it.copy(phase = SavePhase.SignIn) }
                return@launch
            }
            waitingSignIn = false
            afterAuthIfSignedIn()
        }
    }

    private fun afterAuthIfSignedIn() {
        viewModelScope.launch {
            val state = account.state.first { it != AccountState.Loading }
            val session = if (state is AccountState.SignedIn) {
                withContext(Dispatchers.IO) { account.session() }
            } else {
                null
            }
            if (session == null) {
                _ui.update { it.copy(phase = SavePhase.SignIn) }
                return@launch
            }
            runCatching { session.masterKey.close() }
            authed = true
            waitingSignIn = false
            ready()
        }
    }

    /** Storage is checked before anything is encrypted (DA-0908b), against the plan as the server last reported it. */
    private suspend fun ready() {
        val plan = services.plan.value
        if (plan != null && !plan.mayUpload) {
            _ui.update { it.copy(phase = SavePhase.StorageFull) }
            return
        }
        if (plan != null && plan.tooSmallFor(items)) {
            _ui.update { it.copy(phase = SavePhase.StorageFull) }
            return
        }
        _ui.update { it.copy(phase = SavePhase.Picker, folderName = app.getString(R.string.actions_files)) }
    }

    companion object {
        const val KEY_PHASE = "save_phase"
        const val PHASE_AUTHED = "authed"
        const val PHASE_PICKER = "picker"
        const val PHASE_SIGNIN = "signin"
        const val PHASE_SAVING = "saving"
    }
}
