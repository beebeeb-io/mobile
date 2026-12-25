package io.beebeeb.drive.areas.sharing

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.beebeeb.drive.R
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FolderRole
import io.beebeeb.drive.core.KeyWarning
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.SafetyNumber
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.ShareMember
import io.beebeeb.drive.kit.symbol
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.kit.AActions
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.AField
import io.beebeeb.kit.AFieldKind
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.ALead
import io.beebeeb.kit.AList
import io.beebeeb.kit.ANote
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASeg
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.ATile
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StatePage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * DA-0511: the people who can open one shared folder. The bottom button opens the invite sheet (DA-0514); a row
 * opens that person (DA-0512). The owner's own row does nothing. [onChanged] tells the share flow that a member or
 * role changed.
 */
@Composable
fun PeopleScreen(
    services: Services,
    router: Router,
    thing: SharedThing,
    modifier: Modifier = Modifier,
    initialInvite: Boolean = false,
    onBack: () -> Unit,
    onChanged: () -> Unit = {},
) {
    var members by remember(thing.id) { mutableStateOf<List<ShareMember>?>(null) }
    var failed by remember(thing.id) { mutableStateOf(false) }
    var tick by remember(thing.id) { mutableStateOf(0) }
    var invite by remember(thing.id) { mutableStateOf(initialInvite) }
    var person by remember(thing.id) { mutableStateOf<ShareMember?>(null) }

    LaunchedEffect(thing.id, tick) {
        failed = false
        try {
            members = services.sharing.members(thing.id)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            failed = true
        }
    }

    val selected = person
    if (selected != null) {
        PersonScreen(
            services = services,
            router = router,
            thing = thing,
            member = selected,
            onBack = {
                person = null
                tick++
            },
            onRemoved = {
                person = null
                tick++
                onChanged()
            },
            onChanged = {
                tick++
                onChanged()
            },
        )
        return
    }
    BackHandler { onBack() }

    AScreen(
        modifier = modifier,
        bar = {
            ABar(
                title = stringResource(R.string.people_title),
                onBack = onBack,
            )
        },
        bottom = {
            AActions {
                ABtn(
                    label = stringResource(R.string.share_invite_someone),
                    onClick = { invite = true },
                    full = true,
                )
            }
        },
        scroll = null,
    ) {
        when {
            failed -> StatePage(
                icon = AkIcon.Warn,
                title = stringResource(R.string.kit_could_not_load),
                actions = {
                    StateButton(
                        title = stringResource(R.string.kit_try_again),
                        onClick = { tick++ },
                    )
                },
            )
            members == null -> ASkeleton(rows = 4)
            else -> LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                item {
                    Column(modifier = Modifier.padding(vertical = 8.dp)) {
                        AList {
                            item {
                                ARow(
                                    title = thing.name,
                                    sub = sharingHeaderLine(thing),
                                    lead = ALead.Tile(
                                        thing.item?.symbol ?: if (thing.isFolder) AkIcon.Folder else AkIcon.File,
                                    ),
                                )
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                        AList {
                            for (member in members.orEmpty()) {
                                item {
                                    PersonRow(member = member, onClick = { person = member })
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (invite) {
        InviteSheet(
            services = services,
            thing = thing,
            onDismiss = { invite = false },
            onSent = {
                invite = false
                tick++
                onChanged()
            },
        )
    }
}

@Composable
private fun PersonRow(member: ShareMember, onClick: () -> Unit) {
    val role = member.role.title()
    val sub = when {
        member.isOwner -> stringResource(R.string.people_you_owner)
        member.claimed -> stringResource(
            R.string.people_sub,
            role,
            stringResource(R.string.people_accepted_for_you),
        )
        member.pending -> stringResource(
            R.string.people_sub,
            role,
            stringResource(R.string.people_invited_waiting),
        )
        else -> role
    }
    ARow(
        title = member.shownName,
        sub = sub,
        lead = ALead.Avatar(initialsOf(member.shownName)),
        onClick = { if (!member.isOwner) onClick() },
    )
}

/** DA-0512: one person on a shared folder: their address, access, safety number and Remove access. */
@Composable
private fun PersonScreen(
    services: Services,
    router: Router,
    thing: SharedThing,
    member: ShareMember,
    onBack: () -> Unit,
    onRemoved: () -> Unit,
    onChanged: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var role by remember(member.id) { mutableStateOf(member.role) }
    var changing by remember(member.id) { mutableStateOf(false) }
    var removing by remember(member.id) { mutableStateOf(false) }
    var askRemove by remember(member.id) { mutableStateOf(false) }
    var comparing by remember(member.id) { mutableStateOf(false) }
    var safety by remember(member.email) { mutableStateOf<SafetyNumber?>(null) }
    var safetyTick by remember(member.email) { mutableStateOf(0) }

    LaunchedEffect(member.email, safetyTick) {
        safety = try {
            services.sharing.safetyNumber(member.email)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
    }

    if (comparing) {
        SafetyNumberScreen(
            services = services,
            email = member.email,
            title = member.shownName,
            shortName = member.firstName,
            onBack = {
                comparing = false
                safetyTick++
            },
            matched = {
                comparing = false
                safetyTick++
            },
            remove = { services.sharing.remove(member) },
            onRemoved = {
                comparing = false
                onRemoved()
            },
            thingName = thing.name,
            thingIsFolder = thing.isFolder,
        )
        return
    }
    BackHandler { if (!changing && !removing) onBack() }

    fun changeRole(next: FolderRole) {
        if (changing || next == role) return
        val old = role
        role = next
        changing = true
        scope.launch {
            try {
                services.sharing.setRole(member, next)
                onChanged()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                role = old
                router.toast(
                    (e as? DriveError)?.text?.takeIf { it.isNotBlank() }
                        ?: context.getString(R.string.person_cant_change_access),
                )
            } finally {
                changing = false
            }
        }
    }

    val safetySub = when {
        safety?.stopped == true -> stringResource(R.string.person_didnt_match)
        safety?.compared == true -> stringResource(R.string.person_compared)
        else -> stringResource(R.string.person_not_compared)
    }

    AScreen(
        bar = {
            ABar(
                title = member.shownName,
                onBack = { if (!changing && !removing) onBack() },
            )
        },
    ) {
        AList {
            item {
                ARow(
                    title = stringResource(R.string.person_email),
                    sub = member.email,
                    mono = true,
                )
            }
        }
        if (thing.isFolder) {
            AGroup(title = stringResource(R.string.person_access)) {
                item {
                    val options = if (member.role == FolderRole.Add) {
                        listOf(FolderRole.View, FolderRole.Add, FolderRole.Edit)
                    } else {
                        listOf(FolderRole.View, FolderRole.Edit)
                    }
                    ASeg(
                        items = options.map { it.title() },
                        selected = options.indexOf(role).coerceAtLeast(0),
                        onSelect = { index -> options.getOrNull(index)?.let { changeRole(it) } },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 8.dp),
                    )
                }
            }
        }
        AGroup(
            title = stringResource(R.string.person_identity),
            footer = stringResource(R.string.person_identity_note, member.firstName),
        ) {
            item {
                ARow(
                    title = stringResource(R.string.person_safety_number),
                    sub = safetySub,
                    onClick = { comparing = true },
                )
            }
        }
        AGroup(title = stringResource(R.string.person_remove_group)) {
            item {
                ARow(
                    title = stringResource(R.string.person_remove_access),
                    danger = true,
                    enabled = !removing && !changing,
                    onClick = { askRemove = true },
                )
            }
        }
        if (member.claimed) {
            Text(
                text = stringResource(
                    if (thing.isFolder) R.string.person_accepted_folder else R.string.person_accepted_file,
                    member.firstName,
                ),
                modifier = Modifier.padding(horizontal = AkSize.gutter, vertical = 12.dp),
                style = Ak.type.sub,
                color = Ak.colors.sub,
            )
        }
    }

    if (askRemove) {
        RemoveAccessDialog(
            shortName = member.firstName,
            thingName = thing.name,
            isFolder = thing.isFolder,
            busy = removing,
            onCancel = { if (!removing) askRemove = false },
            onConfirm = {
                if (!removing) {
                    removing = true
                    scope.launch {
                        try {
                            services.sharing.remove(member)
                            askRemove = false
                            onRemoved()
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Throwable) {
                            askRemove = false
                            router.toast(context.getString(R.string.person_cant_remove))
                        } finally {
                            removing = false
                        }
                    }
                }
            },
        )
    }
}

/** DA-0514: the invite sheet of a shared folder, with the key-change warning (DA-0515) and the comparison. */
@Composable
private fun InviteSheet(
    services: Services,
    thing: SharedThing,
    onDismiss: () -> Unit,
    onSent: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf("") }
    var role by remember { mutableStateOf(FolderRole.View) }
    var found by remember { mutableStateOf<ShareMember?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var warning by remember { mutableStateOf<KeyWarning?>(null) }
    var comparing by remember { mutableStateOf<KeyWarning?>(null) }
    val focus = remember { FocusRequester() }

    LaunchedEffect(Unit) { focus.requestFocus() }

    fun sendInvite(address: String) {
        busy = true
        error = null
        errorText = null
        scope.launch {
            try {
                services.files.unlocking(thing.id) {
                    services.sharing.invite(
                        address.trim(),
                        thing.id,
                        if (thing.isFolder) role else FolderRole.View,
                    )
                }
                busy = false
                onSent()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                busy = false
                val code = (e as? DriveError)?.code?.lowercase().orEmpty()
                if (code.contains("safety_stopped")) {
                    comparing = KeyWarning(email = address.trim(), now = "")
                } else {
                    error = R.string.invite_cant_send
                    errorText = (e as? DriveError)?.text?.takeIf { it.isNotBlank() }
                }
            }
        }
    }

    fun submit() {
        if (busy) return
        val address = email.trim()
        if (address.isEmpty()) return
        busy = true
        error = null
        errorText = null
        scope.launch {
            try {
                val existing = if (thing.isFolder) {
                    services.sharing.members(thing.id)
                        .firstOrNull { it.email.equals(address, ignoreCase = true) }
                } else {
                    null
                }
                if (existing != null) {
                    found = existing
                    role = existing.role
                    busy = false
                    return@launch
                }
                val warningNow = services.sharing.keyWarning(address)
                busy = false
                if (warningNow != null) {
                    warning = warningNow
                } else {
                    sendInvite(address)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                busy = false
                val code = (e as? DriveError)?.code?.lowercase().orEmpty()
                if (code.contains("safety_stopped")) {
                    comparing = KeyWarning(email = address, now = "")
                } else {
                    error = R.string.invite_cant_send
                    errorText = (e as? DriveError)?.text?.takeIf { it.isNotBlank() }
                }
            }
        }
    }

    fun changeAccess() {
        val m = found ?: return
        if (busy || role == m.role) return
        busy = true
        error = null
        errorText = null
        scope.launch {
            try {
                services.sharing.setRole(m, role)
                busy = false
                onSent()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                busy = false
                error = R.string.person_cant_change_access
                errorText = (e as? DriveError)?.text?.takeIf { it.isNotBlank() }
            }
        }
    }

    val cmp = comparing
    if (cmp != null) {
        SafetyNumberScreen(
            services = services,
            email = cmp.email,
            title = cmp.name?.trim()?.takeIf { it.isNotEmpty() } ?: cmp.email,
            shortName = shortNameOf(cmp.name, cmp.email),
            onBack = { if (!busy) comparing = null },
            matched = {
                services.sharing.accept(cmp)
                comparing = null
            },
        )
        return
    }

    ASheet(
        title = stringResource(R.string.invite_title),
        onDismiss = { if (!busy) onDismiss() },
        actions = {
            val current = found
            ABtn(
                label = stringResource(
                    if (current != null) R.string.invite_change_access else R.string.invite_send,
                ),
                onClick = { if (current != null) changeAccess() else submit() },
                enabled = if (current != null) !busy && role != current.role else email.isNotBlank() && !busy,
                busy = busy,
                full = true,
            )
        },
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            AField(
                value = email,
                onValueChange = {
                    email = it
                    val f = found
                    if (f != null && !f.email.equals(it.trim(), ignoreCase = true)) found = null
                },
                label = stringResource(R.string.person_email),
                kind = AFieldKind.Email,
                imeAction = ImeAction.Send,
                onImeAction = { if (found != null) changeAccess() else submit() },
                focusRequester = focus,
                modifier = Modifier.padding(horizontal = AkSize.gutter),
            )
            SharingErrorLine(error, errorText)
            val member = found
            if (thing.isFolder) {
                Text(
                    text = stringResource(R.string.person_access),
                    modifier = Modifier
                        .padding(horizontal = AkSize.gutter)
                        .padding(top = 16.dp, bottom = 4.dp),
                    style = Ak.type.cap,
                    color = Ak.colors.sub,
                )
                val options = if (member?.role == FolderRole.Add || role == FolderRole.Add) {
                    listOf(FolderRole.View, FolderRole.Add, FolderRole.Edit)
                } else {
                    listOf(FolderRole.View, FolderRole.Edit)
                }
                ASeg(
                    items = options.map { it.title() },
                    selected = options.indexOf(role).coerceAtLeast(0),
                    onSelect = { index -> options.getOrNull(index)?.let { role = it } },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter),
                )
            }
            ANote(
                text = stringResource(R.string.invite_note),
                modifier = Modifier.padding(horizontal = AkSize.gutter, vertical = 16.dp),
            )
        }
    }

    val w = warning
    if (w != null) {
        KeyWarningDialog(
            shortName = shortNameOf(w.name, w.email),
            busy = busy,
            onCompare = {
                warning = null
                comparing = w
            },
            onShareAnyway = {
                if (!busy) {
                    busy = true
                    scope.launch {
                        try {
                            services.sharing.accept(w)
                            warning = null
                            busy = false
                            sendInvite(w.email)
                        } catch (c: CancellationException) {
                            throw c
                        } catch (e: Throwable) {
                            warning = null
                            busy = false
                            error = R.string.invite_cant_send
                            errorText = (e as? DriveError)?.text?.takeIf { it.isNotBlank() }
                        }
                    }
                }
            },
            onCancel = { if (!busy) warning = null },
        )
    }
}

/** DA-0515: the changed key warning. Outside taps do nothing; back is Cancel. */
@Composable
private fun KeyWarningDialog(
    shortName: String,
    busy: Boolean,
    onCompare: () -> Unit,
    onShareAnyway: () -> Unit,
    onCancel: () -> Unit,
) {
    Dialog(
        onDismissRequest = { if (!busy) onCancel() },
        properties = DialogProperties(
            dismissOnClickOutside = false,
            dismissOnBackPress = true,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = RoundedCornerShape(AkSize.cornerSheet),
                color = Ak.colors.sheet,
                modifier = Modifier.widthIn(max = 328.dp),
            ) {
                Column(modifier = Modifier.padding(24.dp)) {
                    ATile(
                        icon = AkIcon.Warn,
                        tone = AkTone.Red,
                        size = 40.dp,
                        filled = true,
                    )
                    Text(
                        text = stringResource(R.string.invite_key_changed, shortName),
                        modifier = Modifier.padding(top = 12.dp),
                        style = Ak.type.title,
                        color = Ak.colors.ink,
                    )
                    Text(
                        text = stringResource(R.string.invite_key_changed_text, shortName),
                        modifier = Modifier.padding(top = 8.dp),
                        style = Ak.type.sub,
                        color = Ak.colors.ink2,
                    )
                    Spacer(Modifier.height(20.dp))
                    AActions {
                        ABtn(
                            label = stringResource(R.string.invite_compare),
                            onClick = onCompare,
                            enabled = !busy,
                            full = true,
                        )
                        ABtn(
                            label = stringResource(R.string.invite_share_anyway),
                            onClick = onShareAnyway,
                            kind = ABtnKind.Text,
                            enabled = !busy,
                            busy = busy,
                            full = true,
                        )
                        ABtn(
                            label = stringResource(R.string.share_cancel),
                            onClick = onCancel,
                            kind = ABtnKind.Text,
                            enabled = !busy,
                            full = true,
                        )
                    }
                }
            }
        }
    }
}
