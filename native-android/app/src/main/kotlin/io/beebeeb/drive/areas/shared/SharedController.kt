package io.beebeeb.drive.areas.shared

import android.content.res.Resources
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.sharing.SharedThing
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.Invite
import io.beebeeb.drive.core.KeyWarning
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.ShareLink
import io.beebeeb.drive.core.SharedWithMe
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The state and the actions of the Shared tab (DA-0501, 0502, 0505, 0506, 0507, 0515): both lists with their next
 * pages, the open sheets and dialogs, and every action that changes the server. The screen only draws it.
 */
@Stable
class SharedController(
    internal val services: Services,
    internal val router: Router,
    internal val scope: CoroutineScope,
    internal val res: Resources,
) {
    var tick by mutableStateOf(0)
    var refreshing by mutableStateOf(false)
    var now by mutableStateOf(Instant.now())
    var loaded by mutableStateOf(0)

    var withMe by mutableStateOf<List<SharedWithMe>?>(null)
    var withMeNext by mutableStateOf<String?>(null)
    var withMeError by mutableStateOf<Throwable?>(null)
    var withMeMoreFailed by mutableStateOf(false)

    var links by mutableStateOf<List<ShareLink>?>(null)
    var linksNext by mutableStateOf<String?>(null)
    var linksError by mutableStateOf<Throwable?>(null)
    var linksMoreFailed by mutableStateOf(false)

    var invites by mutableStateOf<List<Invite>>(emptyList())
    var invitesLoaded by mutableStateOf(false)
    var invitesError by mutableStateOf<Throwable?>(null)
    var busy by mutableStateOf<Set<String>>(emptySet())

    var itemSheet by mutableStateOf<SharedWithMe?>(null)
    var linkSheet by mutableStateOf<ShareLink?>(null)
    var groupSheet by mutableStateOf<SharedGroup?>(null)
    var expiring by mutableStateOf<ShareLink?>(null)
    var declining by mutableStateOf<Invite?>(null)
    var stoppingLink by mutableStateOf<ShareLink?>(null)
    var stoppingGroup by mutableStateOf<SharedGroup?>(null)
    var renaming by mutableStateOf<FileItem?>(null)
    var people by mutableStateOf<SharedThing?>(null)
    var comparing by mutableStateOf<KeyWarning?>(null)
    var warned by mutableStateOf<Invite?>(null)
    var warning by mutableStateOf<KeyWarning?>(null)

    val requests = RequestsState()

    /** The first pages of both lists and the invites; one read of everything a page needs. */
    suspend fun load() {
        refreshing = true
        now = Instant.now()
        val freshInvites = try {
            services.sharing.invites()
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            invitesError = e
            invitesLoaded = true
            null
        }
        if (freshInvites != null) {
            invites = freshInvites
            invitesLoaded = true
            invitesError = null
        }
        try {
            val page = services.sharing.withMe(null)
            withMe = page.items
            withMeNext = page.next
            withMeError = null
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            withMe = null
            withMeNext = null
            withMeError = e
        }
        try {
            val page = services.sharing.byMe(null)
            links = page.items
            linksNext = page.next
            linksError = null
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            links = null
            linksNext = null
            linksError = e
        }
        refreshing = false
        loaded += 1
    }

    /** With a sort other than Date changed the whole list is needed, so the rest of the pages is read in a row. */
    suspend fun readRest(segment: Int, sort: SharedSort) {
        if (segment == 0 && sort != SharedSort.Modified && withMe != null) {
            while (true) {
                val cursor = withMeNext ?: break
                val page = try {
                    services.sharing.withMe(cursor)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    withMeMoreFailed = true
                    break
                }
                withMe = withMe.orEmpty() + page.items
                withMeNext = page.next
            }
        } else if (segment == 1 && sort != SharedSort.Modified && links != null) {
            while (true) {
                val cursor = linksNext ?: break
                val page = try {
                    services.sharing.byMe(cursor)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    linksMoreFailed = true
                    break
                }
                links = links.orEmpty() + page.items
                linksNext = page.next
            }
        }
    }

    fun refresh() {
        refreshing = true
        tick += 1
    }

    internal fun act(id: String, fallback: Int, work: suspend () -> Unit) {
        if (id in busy) return
        busy = busy + id
        scope.launch {
            try {
                work()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                router.toast(errorLine(e, res.getString(fallback)))
            } finally {
                busy = busy - id
            }
        }
    }

    fun moreWithMe() {
        val cursor = withMeNext ?: return
        scope.launch {
            try {
                val page = services.sharing.withMe(cursor)
                withMe = withMe.orEmpty() + page.items
                withMeNext = page.next
                withMeMoreFailed = false
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                withMeMoreFailed = true
            }
        }
    }

    fun moreLinks() {
        val cursor = linksNext ?: return
        scope.launch {
            try {
                val page = services.sharing.byMe(cursor)
                links = links.orEmpty() + page.items
                linksNext = page.next
                linksMoreFailed = false
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                linksMoreFailed = true
            }
        }
    }

    private suspend fun approveNow(invite: Invite) {
        try {
            services.sharing.answer(invite, true)
            tick += 1
        } catch (e: DriveError) {
            if (e.code == "safety_stopped") {
                comparing = KeyWarning(email = invite.email, now = "", name = invite.personName)
            } else {
                throw e
            }
        }
    }

    /** Accepts an invite; when the contact's key changed, the warning dialog comes first. */
    fun accept(invite: Invite) {
        act("inv:" + invite.id, R.string.shared_cant_accept) {
            val found = try {
                services.sharing.keyWarning(invite.email)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
            if (found != null) {
                warned = invite
                warning = found
            } else {
                approveNow(invite)
            }
        }
    }

    /** Approves an invite someone already accepted (By me, waiting for approval). */
    fun approveInvite(invite: Invite) {
        act("inv:" + invite.id, R.string.shared_cant_accept) {
            approveNow(invite)
        }
    }

    fun decline(invite: Invite) {
        declining = null
        act("inv:" + invite.id, R.string.shared_cant_decline) {
            services.sharing.answer(invite, false)
            tick += 1
        }
    }

    fun startComparing(found: KeyWarning) {
        warned = null
        warning = null
        comparing = found
    }

    fun trustAndAccept(found: KeyWarning) {
        val invite = warned ?: return
        val id = "inv:" + invite.id
        if (id in busy) return
        warned = null
        warning = null
        act(id, R.string.shared_cant_accept) {
            services.sharing.accept(found)
            approveNow(invite)
        }
    }

    fun keepWarning() {
        warned = null
        warning = null
    }

    /** Safety numbers matched: the new key is accepted; the invite still waits for its own Accept. */
    fun markMatched(found: KeyWarning) {
        scope.launch {
            try {
                services.sharing.accept(found)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                router.toast(errorLine(e, res.getString(R.string.shared_cant_accept)))
            } finally {
                comparing = null
            }
        }
    }
}
