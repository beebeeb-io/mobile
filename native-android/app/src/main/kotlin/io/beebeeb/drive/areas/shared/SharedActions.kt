package io.beebeeb.drive.areas.shared

import android.content.Context
import android.content.Intent
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.sharing.SharedThing
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.ShareLink
import io.beebeeb.drive.core.SharedWithMe
import io.beebeeb.drive.kit.unlocking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun SharedController.place(): List<Any> = listOf(
    router.tab.value,
    router.paths.value[router.tab.value]?.size ?: 0,
    router.presented.value.size,
)

private suspend fun SharedController.fetch(id: FileID?): FileItem? {
    if (id == null) return null
    return try {
        services.files.unlocking(id) { services.files.item(id) }
    } catch (c: CancellationException) {
        throw c
    } catch (e: Throwable) {
        router.toast(errorLine(e, res.getString(R.string.shared_could_not_open)))
        null
    }
}

/** DA-0505: remove a share someone sent me from my list. */
fun SharedController.leave(shared: SharedWithMe) {
    itemSheet = null
    act("leave:" + shared.id, R.string.shared_couldnt_leave) {
        services.sharing.leave(shared)
        withMe = withMe?.filter { it.id != shared.id }
        router.toast(res.getString(R.string.shared_removed_list))
    }
}

/** DA-0505: keep a shared item on this phone. */
fun SharedController.keepOffline(item: FileItem) {
    itemSheet = null
    act("off:" + item.id, R.string.shared_couldnt_offline) {
        services.files.setOffline(item.id, true)
        router.toast(res.getString(R.string.shared_kept_offline))
    }
}

fun SharedController.details(item: FileItem) {
    itemSheet = null
    router.present(Route.Details(item.id))
}

/** DA-0505: rename, for a share I may edit. The screen shows NameDialog while [renaming] is set. */
fun SharedController.startRename(item: FileItem) {
    itemSheet = null
    renaming = item
}

fun SharedController.stopRename() {
    renaming = null
}

fun SharedController.renamed() {
    renaming = null
    tick += 1
}

/** DA-0505: move, for a share I may edit, into a folder picked with the folder picker. */
fun SharedController.move(item: FileItem) {
    itemSheet = null
    scope.launch {
        val pick = try {
            router.pickFolder(res.getString(R.string.shared_move_to))
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
        if (pick == null) return@launch
        try {
            services.files.move(listOf(item.id), pick.id)
            tick += 1
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            router.toast(errorLine(e, res.getString(R.string.shared_couldnt_move)))
        }
    }
}

fun SharedController.open(shared: SharedWithMe) {
    itemSheet = null
    val at = place()
    val id = shared.item.id
    scope.launch {
        val item = fetch(id) ?: return@launch
        if (place() != at) return@launch
        openSharedItem(services.files, item, router)
    }
}

fun SharedController.openGroup(group: SharedGroup) {
    groupSheet = null
    val id = group.itemID ?: return
    val at = place()
    scope.launch {
        val item = fetch(id) ?: return@launch
        if (place() != at) return@launch
        openSharedItem(services.files, item, router)
    }
}

fun SharedController.openLink(link: ShareLink) {
    linkSheet = null
    val id = link.item?.id ?: return
    val at = place()
    scope.launch {
        val item = fetch(id) ?: return@launch
        if (place() != at) return@launch
        openSharedItem(services.files, item, router)
    }
}

/** DA-0506: copy the link, with its secret part, to the clipboard. */
fun SharedController.copyLink(link: ShareLink) {
    linkSheet = null
    val url = link.url ?: return
    scope.launch {
        try {
            services.system.copySecret(url.toString())
            router.toast(res.getString(R.string.shared_link_copied))
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            router.toast(errorLine(e, res.getString(R.string.shared_link_couldnt_copy)))
        }
    }
}

/** DA-0506: pause or resume a folder link; the server keeps the open count and the row updates in place. */
fun SharedController.togglePause(link: ShareLink) {
    linkSheet = null
    val next = !link.paused
    act("pause:" + link.id, R.string.shared_couldnt_pause) {
        services.sharing.setPaused(link, next)
        links = links?.map { if (it.id == link.id) it.copy(paused = next) else it }
    }
}

/** DA-0506: hand the link to another app through the system chooser, as the iPhone app does. */
fun SharedController.shareLink(link: ShareLink, context: Context) {
    linkSheet = null
    val url = link.url?.toString() ?: return
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, url)
    }
    try {
        context.startActivity(Intent.createChooser(send, null))
    } catch (e: Throwable) {
        router.toast(errorLine(e, res.getString(R.string.shared_could_not_share)))
    }
}

fun SharedController.startExpiry(link: ShareLink) {
    linkSheet = null
    expiring = link
}

/** DA-0506: set how long a folder link stays open; null means never. */
fun SharedController.pickExpiry(link: ShareLink, hours: Int?) {
    expiring = null
    act("exp:" + link.id, R.string.shared_couldnt_change_expiry) {
        services.sharing.setExpiry(link, hours)
        tick += 1
    }
}

fun SharedController.stopLink(link: ShareLink) {
    linkSheet = null
    stoppingLink = null
    act("stop:" + link.id, R.string.shared_cant_stop) {
        services.sharing.revoke(link)
        links = links?.filter { it.id != link.id }
        router.toast(res.getString(R.string.shared_sharing_stopped))
    }
}

/** DA-0506: stop sharing with every person of a group: the members of the folder or the invites of the item. */
fun SharedController.stopPeople(group: SharedGroup) {
    groupSheet = null
    stoppingGroup = null
    act("grp:" + groupKey(group), R.string.shared_cant_stop) {
        val removed = try {
            stopPeopleSharing(services, group)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            tick += 1
            throw e
        }
        if (!removed) {
            router.toast(res.getString(R.string.shared_cant_stop_none))
        } else {
            router.toast(res.getString(R.string.shared_sharing_stopped))
            tick += 1
        }
    }
}

fun SharedController.openPeople(link: ShareLink) {
    linkSheet = null
    val item = link.item ?: return
    people = SharedThing.of(item)
}

fun SharedController.openGroupPeople(group: SharedGroup) {
    groupSheet = null
    val id = group.itemID ?: return
    people = SharedThing(id = id, name = group.name, isFolder = group.isFolder)
}

fun SharedController.closePeople() {
    people = null
    tick += 1
}

fun SharedController.changed() {
    tick += 1
}
