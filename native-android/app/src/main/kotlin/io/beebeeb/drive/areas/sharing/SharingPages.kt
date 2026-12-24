package io.beebeeb.drive.areas.sharing

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import io.beebeeb.drive.R
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FolderRole
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.ShareMember
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.symbol
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.drive.kit.StatePage
import kotlinx.coroutines.CancellationException

/** One file or folder that the sharing screens show. */
data class SharedThing(
    val id: FileID,
    val name: String,
    val isFolder: Boolean,
    val item: FileItem? = null,
) {
    companion object {
        fun of(item: FileItem): SharedThing = SharedThing(item.id, item.name, item.isFolder, item)
    }
}

/** A person's name as shown, else their address. */
val ShareMember.shownName: String
    get() = name?.trim()?.takeIf { it.isNotEmpty() } ?: email

/** The first word of the name, else the address. Used where the drawing says "Jonas". */
val ShareMember.firstName: String
    get() = name?.trim()?.takeIf { it.isNotEmpty() }?.substringBefore(' ') ?: email

/** The short name of an address or warning, for "Jonas's key has changed". */
fun shortNameOf(name: String?, email: String): String {
    val n = name?.trim()?.takeIf { it.isNotEmpty() }
    return n?.substringBefore(' ') ?: email
}

fun roleRes(role: FolderRole): Int = when (role) {
    FolderRole.View -> R.string.share_can_view
    FolderRole.Add -> R.string.share_can_add
    FolderRole.Edit -> R.string.share_can_edit
}

@Composable
fun FolderRole.title(): String = stringResource(roleRes(this))

@Composable
fun roleSub(role: FolderRole): String? = when (role) {
    FolderRole.Add -> stringResource(R.string.share_add_sub)
    FolderRole.Edit -> stringResource(R.string.share_edit_sub)
    FolderRole.View -> null
}

/** Two letters for an avatar tile. */
fun initialsOf(name: String): String {
    val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return when {
        parts.isEmpty() -> "?"
        parts.size == 1 -> parts.first().take(2).uppercase()
        else -> (parts.first().first().toString() + parts.last().first().toString()).uppercase()
    }
}

/** The size of a file or the count of a folder, under its name. */
@Composable
fun sharingHeaderLine(thing: SharedThing): String {
    val item = thing.item
    return when {
        thing.isFolder -> item?.itemCount?.let { pluralStringResource(R.plurals.kit_items, it, it.toString()) }
            ?: stringResource(R.string.share_folder)
        else -> formatSize(item?.size ?: 0L)
    }
}

/** A red line under a sheet or group; [message] is a string resource and [text] a reason from the server that wins. */
@Composable
fun SharingErrorLine(message: Int?, text: String? = null, modifier: Modifier = Modifier) {
    val shown = when {
        text != null -> text
        message != null -> stringResource(message)
        else -> null
    }
    if (shown != null) {
        Text(
            text = shown,
            modifier = modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 8.dp),
            style = Ak.type.sub,
            color = Ak.colors.red,
        )
    }
}

/** The server's code or words to the line the drawing asks for. */
fun shareErrorRes(e: Throwable): Int {
    val de = e as? DriveError
    val code = de?.code?.lowercase().orEmpty()
    val words = de?.text?.lowercase().orEmpty()
    return when {
        code.contains("nested") || words.contains("nested") -> R.string.share_err_nested
        code.contains("too_many") || words.contains("too many") -> R.string.share_err_too_many
        code.contains("upgrade") || (words.contains("older") && words.contains("shared")) -> R.string.share_err_old_folder
        code.contains("backup") || words.contains("backup") -> R.string.share_err_backups
        else -> R.string.share_err_generic
    }
}

/**
 * The share flow of one file or folder: the sheet (DA-0407, 0407b, 0407c, 0607), People (DA-0511), a person
 * (DA-0512), the safety number (DA-0513) and the invite sheet (DA-0514). People and the comparison are states of
 * this flow, because the router has no route for them. With [ids] holding several files, the sheet makes one link
 * for all of them (DA-0403, DA-0602); a folder among them leaves Share off, and a folder on its own keeps People.
 */
@Composable
fun ShareFlow(services: Services, router: Router, ids: List<FileID>) {
    val key = ids.distinct()
    var things by remember(key) { mutableStateOf<List<SharedThing>?>(null) }
    var failed by remember(key) { mutableStateOf(false) }
    var tick by remember(key) { mutableStateOf(0) }
    var people by remember(key) { mutableStateOf(false) }
    var inviteNow by remember(key) { mutableStateOf(false) }
    var folderOn by remember(key) { mutableStateOf<Boolean?>(null) }

    LaunchedEffect(key, tick) {
        failed = false
        try {
            things = key.map { id -> SharedThing.of(services.files.unlocking(id) { services.files.item(id) }) }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            failed = true
        }
    }

    val loaded = things
    val single = loaded?.singleOrNull()
    LaunchedEffect(single) {
        if (single != null && single.isFolder && folderOn == null) {
            val on = try {
                services.sharing.folderSharing()
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                true
            }
            folderOn = on
            if (!on) {
                inviteNow = true
                people = true
            }
        }
    }

    val waitingFolder = single?.isFolder == true && folderOn == null
    when {
        people && single != null -> PeopleScreen(
            services = services,
            router = router,
            thing = single,
            initialInvite = inviteNow,
            onBack = {
                people = false
                inviteNow = false
            },
            onChanged = { tick++ },
        )
        failed -> ShareNoticeSheet(retry = { tick++ }, onDismiss = { router.dismiss() })
        loaded == null || waitingFolder -> ShareNoticeSheet(retry = null, onDismiss = { router.dismiss() })
        else -> ShareSheet(
            services = services,
            router = router,
            item = loaded.first(),
            others = loaded.drop(1),
            onDismiss = { router.dismiss() },
            onInvite = {
                inviteNow = true
                people = true
            },
            folderShared = folderOn != false,
        )
    }
}

@Composable
private fun ShareNoticeSheet(retry: (() -> Unit)?, onDismiss: () -> Unit) {
    ASheet(title = stringResource(R.string.share_title), onDismiss = onDismiss) {
        if (retry != null) {
            StatePage(icon = AkIcon.Warn, title = stringResource(R.string.kit_could_not_load))
            ABtn(
                label = stringResource(R.string.kit_try_again),
                onClick = retry,
                kind = ABtnKind.Tonal,
                full = true,
            )
        } else {
            ASkeleton(rows = 4)
        }
    }
}

/** The door of the sharing area: the share flow of one item. */
fun NavGraphBuilder.sharingPages(services: Services, router: Router) {
    composable<Route.Share> { entry ->
        val route = entry.toRoute<Route.Share>()
        ShareFlow(services = services, router = router, ids = route.ids)
    }
}
