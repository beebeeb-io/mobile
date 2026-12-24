package io.beebeeb.drive.areas.backup

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.beebeeb.account.AccountClient
import io.beebeeb.account.BeebeebConfirm
import io.beebeeb.drive.R
import io.beebeeb.drive.core.BackupDevice
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileSort
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.clockTime
import io.beebeeb.drive.kit.dayText
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.kit.ACode
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.ALead
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ARowLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

internal fun countText(value: Int): String = NumberFormat.getIntegerInstance(Locale.getDefault()).format(value)

@Composable
internal fun photosCount(count: Int): String = pluralStringResource(R.plurals.backup_photos, count, countText(count))

@Composable
internal fun itemsCount(count: Int): String = pluralStringResource(R.plurals.kit_items, count, countText(count))

@Composable
internal fun joinedDot(vararg parts: String?): String? {
    val list = parts.filterNotNull().filter { it.isNotEmpty() }
    if (list.isEmpty()) return null
    var out = list[0]
    for (i in 1 until list.size) out = stringResource(R.string.kit_meta_dot, out, list[i])
    return out
}

@Composable
internal fun joinedAnd(names: List<String>): String? {
    val clean = names.filter { it.isNotBlank() }
    if (clean.isEmpty()) return null
    if (clean.size == 1) return clean[0]
    return stringResource(R.string.backup_and, clean.dropLast(1).joinToString(", "), clean.last())
}

@Composable
internal fun backupDayText(at: Instant?): String? {
    if (at == null) return null
    val zone = ZoneId.systemDefault()
    val now = Instant.now()
    return if (at.atZone(zone).toLocalDate() == now.atZone(zone).toLocalDate()) {
        stringResource(R.string.backup_today)
    } else {
        at.dayText(now, zone)
    }
}

@Composable
internal fun backupDateTime(at: Instant?): String? {
    if (at == null) return null
    val zone = ZoneId.systemDefault()
    val now = Instant.now()
    return if (at.atZone(zone).toLocalDate() == now.atZone(zone).toLocalDate()) {
        stringResource(R.string.kit_today, at.clockTime(zone))
    } else {
        at.dayText(now, zone)
    }
}

@Composable
internal fun backupClockText(at: Instant?): String? {
    if (at == null) return null
    val zone = ZoneId.systemDefault()
    val now = Instant.now()
    return if (at.atZone(zone).toLocalDate() == now.atZone(zone).toLocalDate()) {
        at.clockTime(zone)
    } else {
        at.dayText(now, zone)
    }
}

internal fun deviceIcon(kind: BackupDevice.Kind): AkIcon = when (kind) {
    BackupDevice.Kind.Phone -> AkIcon.Phone
    BackupDevice.Kind.Tablet -> AkIcon.Tablet
    BackupDevice.Kind.Computer -> AkIcon.Laptop
    BackupDevice.Kind.Other -> AkIcon.Devices
}

internal fun deviceNounRes(kind: BackupDevice.Kind): Int = when (kind) {
    BackupDevice.Kind.Phone -> R.string.backup_noun_phone
    BackupDevice.Kind.Tablet -> R.string.backup_noun_tablet
    BackupDevice.Kind.Computer -> R.string.backup_noun_computer
    BackupDevice.Kind.Other -> R.string.backup_noun_device
}

internal fun folderSymbol(name: String): AkIcon = when (name.lowercase(Locale.ROOT)) {
    "photos", "camera roll" -> AkIcon.Photo
    "contacts" -> AkIcon.People
    "calendar" -> AkIcon.Calendar
    else -> AkIcon.Folder
}

internal fun isPhotosFolder(name: String): Boolean {
    val n = name.lowercase(Locale.ROOT)
    return n == "photos" || n == "camera roll"
}

internal fun isVideoName(name: String): Boolean {
    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return ext in setOf("mov", "mp4", "m4v", "mkv", "webm", "avi", "3gp")
}

internal fun topRank(name: String): Int = when {
    name.equals("Contacts", ignoreCase = true) -> 1
    name.equals("Calendar", ignoreCase = true) -> 2
    else -> 0
}

private fun backsUpPhotos(device: BackupDevice): Boolean =
    device.kind != BackupDevice.Kind.Computer &&
        (device.kind == BackupDevice.Kind.Phone || device.kind == BackupDevice.Kind.Tablet || (device.photos ?: 0) > 0)

/** The sentence that follows a deletion of a device that still holds photos and is signed in, else null. */
@Composable
internal fun againSentence(device: BackupDevice): String? {
    if (!device.thisDevice && device.signedIn != true) return null
    if (!backsUpPhotos(device)) return null
    val photos = stringResource(R.string.backup_item_photos)
    return if (device.thisDevice) {
        stringResource(R.string.backup_again_this, photos)
    } else {
        stringResource(R.string.backup_again_other, photos, stringResource(deviceNounRes(device.kind)))
    }
}

internal suspend fun computerFolderNames(services: Services, id: FileID): List<String> {
    val items = services.files.unlocking(id) {
        services.files.children(of = id, sort = FileSort.Name, reversed = false, after = null)
    }.items
    return items.filter { it.isFolder && it.name != "Contacts" && it.name != "Calendar" }.map { it.name }
}

@Composable
internal fun deviceRootSub(device: BackupDevice, folderNames: List<String>): String? {
    val folders = joinedAnd(folderNames)
    return when {
        device.thisDevice -> joinedDot(
            stringResource(R.string.backup_this_phone),
            device.photos?.let { photosCount(it) } ?: device.bytes?.let { formatSize(it) },
        )
        device.kind == BackupDevice.Kind.Computer -> joinedDot(folders, device.bytes?.let { formatSize(it) })
        else -> joinedDot(
            device.photos?.let { photosCount(it) } ?: device.bytes?.let { formatSize(it) },
            if (device.signedIn == false) stringResource(R.string.backup_not_signed_in) else backupDayText(device.lastBackup),
        )
    }
}

@Composable
internal fun deviceSettingsSub(device: BackupDevice, folderNames: List<String>): String? {
    val folders = joinedAnd(folderNames)
    return when {
        device.thisDevice -> joinedDot(
            stringResource(R.string.backup_this_phone),
            device.photos?.let { photosCount(it) } ?: device.bytes?.let { formatSize(it) },
        )
        device.kind == BackupDevice.Kind.Computer -> joinedDot(folders, backupDayText(device.lastBackup))
        else -> joinedDot(
            device.photos?.let { photosCount(it) } ?: device.bytes?.let { formatSize(it) },
            if (device.signedIn == false) stringResource(R.string.backup_not_signed_in) else backupDayText(device.lastBackup),
        )
    }
}

@Composable
internal fun deviceSummary(device: BackupDevice): String? {
    val parts = listOfNotNull(
        device.photos?.takeIf { it > 0 }?.let { photosCount(it) },
        device.bytes?.let { formatSize(it) },
    )
    if (parts.isEmpty()) return null
    var out = parts[0]
    for (i in 1 until parts.size) out = stringResource(R.string.kit_meta_dot, out, parts[i])
    return out
}

internal data class ConfirmWords(val first: String, val rest: String)

@Composable
internal fun deviceDeleteWords(device: BackupDevice): ConfirmWords {
    val photos = device.photos
    val bytes = device.bytes
    val first = when {
        photos != null && photos > 0 && bytes != null ->
            stringResource(R.string.backup_delete_what_photos_bytes, photosCount(photos), formatSize(bytes))
        photos != null && photos > 0 -> stringResource(R.string.backup_delete_what_noun, photosCount(photos))
        bytes != null -> stringResource(R.string.backup_delete_what_noun, formatSize(bytes))
        else -> stringResource(R.string.backup_delete_what_all)
    }
    val one = photos == 1 && bytes == null
    val rest0 = stringResource(if (one) R.string.backup_delete_rest_one else R.string.backup_delete_rest_many)
    val again = againSentence(device)
    return ConfirmWords(first, listOfNotNull(rest0, again).joinToString(" "))
}

@Composable
internal fun folderDeleteWords(item: FileItem, device: BackupDevice?, mail: Boolean): ConfirmWords {
    val photosFolder = !mail && isPhotosFolder(item.name) && device != null && backsUpPhotos(device)
    val count = item.itemCount ?: if (photosFolder) device?.photos else null
    val first = when {
        photosFolder && count != null -> stringResource(R.string.backup_delete_what_noun, photosCount(count))
        item.itemCount != null -> stringResource(R.string.backup_delete_what_noun, itemsCount(item.itemCount))
        else -> stringResource(R.string.backup_delete_what_named_all, item.name)
    }
    val one = item.itemCount == null || item.itemCount == 1
    val rest0 = stringResource(if (one) R.string.backup_delete_rest_one else R.string.backup_delete_rest_many)
    val again = if (photosFolder) device?.let { againSentence(it) } else null
    return ConfirmWords(first, listOfNotNull(rest0, again).joinToString(" "))
}

@Composable
internal fun selectionDeleteWords(count: Int): ConfirmWords {
    val first = stringResource(R.string.backup_delete_what_noun, itemsCount(count))
    val rest = stringResource(if (count == 1) R.string.backup_delete_rest_one else R.string.backup_delete_rest_many)
    return ConfirmWords(first, rest)
}

/** True when a refusal asks for a fresh code rather than reporting another problem. */
internal fun isCodeWrong(error: Throwable): Boolean {
    val de = error as? DriveError ?: return false
    if (de.kind == DriveError.Kind.NeedsPassword) return true
    val c = de.code.lowercase(Locale.ROOT)
    if (c.contains("code") || c.contains("confirm") || c.contains("totp")) return true
    return de.text.lowercase(Locale.ROOT).contains("biometric")
}

internal fun toastTrashed(
    services: Services,
    router: Router,
    scope: CoroutineScope,
    ids: List<FileID>,
    moved: String,
    restored: String,
    couldNotRestore: String,
    onChanged: () -> Unit = {},
) {
    router.toast(moved, undo = {
        scope.launch {
            try {
                services.files.restore(ids)
                onChanged()
                router.toast(restored)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                router.toast(couldNotRestore)
            }
        }
    })
}

/** The code step of DA-0742 and DA-0743: bold first line, rest, label, boxes and Cancel + danger action. */
@Composable
internal fun BackupCodeDialog(
    title: String,
    first: String,
    rest: String,
    actionLabel: String,
    busy: Boolean,
    wrong: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var code by remember { mutableStateOf("") }
    var localWrong by remember { mutableStateOf(false) }
    val wrongText = stringResource(R.string.backup_code_wrong)
    val codeLabel = stringResource(R.string.backup_code_a11y)
    LaunchedEffect(wrong) {
        if (wrong) {
            code = ""
            localWrong = true
        }
    }
    ADialog(
        title = title,
        onDismiss = { if (!busy) onDismiss() },
        actions = listOf(
            ADialogAction(label = stringResource(R.string.actions_cancel), enabled = !busy, onClick = onDismiss),
            ADialogAction(
                label = actionLabel,
                danger = true,
                enabled = code.length == 6 && !busy,
                busy = busy,
                onClick = { onConfirm(code) },
            ),
        ),
    ) {
        Text(
            text = first,
            style = Ak.type.body.copy(fontWeight = FontWeight.SemiBold),
            color = Ak.colors.ink,
        )
        Text(
            text = rest,
            modifier = Modifier.padding(top = 8.dp),
            style = Ak.type.sub,
            color = Ak.colors.sub,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.backup_authenticator_code),
            style = Ak.type.label,
            color = Ak.colors.ink,
        )
        Spacer(Modifier.height(8.dp))
        ACode(
            value = code,
            onValueChange = { v ->
                code = v.filter { ch -> ch.isDigit() }.take(6)
                localWrong = false
            },
            modifier = Modifier.semantics { contentDescription = codeLabel },
            error = localWrong,
            enabled = !busy,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.backup_code_helper),
            style = Ak.type.cap,
            color = Ak.colors.sub,
        )
        val line = if (localWrong) wrongText else error
        if (line != null) {
            Text(
                text = line,
                modifier = Modifier.padding(top = 8.dp),
                style = Ak.type.sub,
                color = Ak.colors.red,
            )
        }
    }
}

/**
 * The proof step before deleting or turning something off: BeebeebConfirm when the shell supplies the account,
 * otherwise the drawn code dialog. What goes is said first. [onConfirm] gets the token or code.
 */
@Composable
internal fun ConfirmGate(
    account: AccountClient?,
    confirmTitle: String,
    dialogTitle: String,
    first: String,
    rest: String,
    actionLabel: String,
    busy: Boolean,
    wrong: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onConfirm: (String?) -> Unit,
) {
    if (account != null) {
        var warned by remember { mutableStateOf(false) }
        var ask by remember { mutableStateOf(true) }
        val failed = error ?: if (wrong) stringResource(R.string.backup_error_delete) else null
        if (!warned) {
            ADialog(
                title = dialogTitle,
                onDismiss = onDismiss,
                actions = listOf(
                    ADialogAction(label = stringResource(R.string.actions_cancel), onClick = onDismiss),
                    ADialogAction(label = actionLabel, danger = true, onClick = { warned = true }),
                ),
            ) {
                Text(
                    text = first,
                    style = Ak.type.body.copy(fontWeight = FontWeight.SemiBold),
                    color = Ak.colors.ink,
                )
                Text(
                    text = rest,
                    modifier = Modifier.padding(top = 8.dp),
                    style = Ak.type.sub,
                    color = Ak.colors.sub,
                )
            }
        } else if (ask) {
            BeebeebConfirm(
                account = account,
                title = confirmTitle,
                onConfirmed = { token -> ask = false; onConfirm(token) },
                onCancel = onDismiss,
            )
        } else if (!busy && failed != null) {
            ADialog(
                title = dialogTitle,
                text = failed,
                onDismiss = onDismiss,
                actions = listOf(
                    ADialogAction(label = stringResource(R.string.actions_cancel), onClick = onDismiss),
                    ADialogAction(label = stringResource(R.string.backup_try_again), onClick = { ask = true }),
                ),
            )
        }
    } else {
        BackupCodeDialog(
            title = dialogTitle,
            first = first,
            rest = rest,
            actionLabel = actionLabel,
            busy = busy,
            wrong = wrong,
            error = error,
            onDismiss = onDismiss,
            onConfirm = { code -> onConfirm(code) },
        )
    }
}

/** DA-0425 over a Mail Backup folder. OK first (left), Open Settings second (amber). */
@Composable
internal fun ProtectedMailDialog(onDismiss: () -> Unit, onOpenSettings: () -> Unit) {
    ADialog(
        title = stringResource(R.string.actions_protected_title),
        onDismiss = onDismiss,
        text = stringResource(R.string.actions_protected_text, stringResource(R.string.actions_protected_mail)),
        actions = listOf(
            ADialogAction(label = stringResource(R.string.actions_ok), onClick = onDismiss),
            ADialogAction(label = stringResource(R.string.actions_open_settings), onClick = onOpenSettings),
        ),
    )
}

/** Explains that Android's settings must allow access; the way to the app's system page. */
@Composable
internal fun AccessNeededDialog(onDismiss: () -> Unit, onOpen: () -> Unit) {
    ADialog(
        title = stringResource(R.string.backup_access_title),
        text = stringResource(R.string.backup_access_text),
        onDismiss = onDismiss,
        actions = listOf(
            ADialogAction(label = stringResource(R.string.actions_cancel), onClick = onDismiss),
            ADialogAction(label = stringResource(R.string.backup_access_open), onClick = onOpen),
        ),
    )
}

/** One row of a sheet the backup screens draw themselves. */
@Composable
internal fun BackupSheetAction(
    label: String,
    icon: AkIcon,
    danger: Boolean = false,
    first: Boolean = false,
    onClick: () -> Unit,
) {
    ARowLine(line = !first, modifier = Modifier.padding(horizontal = 16.dp)) {
        ARow(title = label, lead = ALead.Icon(icon), danger = danger, onClick = onClick)
    }
}
