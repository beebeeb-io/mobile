package io.beebeeb.drive.areas.sharing

import android.content.ClipData
import android.content.Intent
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.core.content.FileProvider
import io.beebeeb.drive.R
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FolderRole
import io.beebeeb.drive.core.LinkOptions
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.ShareLink
import io.beebeeb.drive.core.ThumbSize
import io.beebeeb.drive.kit.FileThumbnail
import io.beebeeb.drive.kit.isPicture
import io.beebeeb.drive.kit.symbol
import io.beebeeb.kit.AActions
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AField
import io.beebeeb.kit.AFieldKind
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.ALead
import io.beebeeb.kit.AList
import io.beebeeb.kit.ARadioRow
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.BeebeebTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class ShareDialog { Who, Expiry, Password, Upload, Label }

private data class Choice(
    val label: String,
    val sub: String? = null,
    val selected: Boolean,
    val pick: () -> Unit,
)

private const val GB = 1_000_000_000L

/**
 * DA-0407, 0407b, 0407c and 0607: the share sheet of one file or folder. A picture opens dark over the viewer.
 * [folderShared] false is a server without shared folders: there is no Invite someone.
 */
@Composable
fun ShareSheet(
    services: Services,
    router: Router,
    item: SharedThing,
    onDismiss: () -> Unit,
    onInvite: () -> Unit,
    folderShared: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val dark = item.item?.isPicture == true
    if (dark) {
        BeebeebTheme(dark = true) {
            ShareSheetBody(services, router, item, onDismiss, onInvite, folderShared, modifier)
        }
    } else {
        ShareSheetBody(services, router, item, onDismiss, onInvite, folderShared, modifier)
    }
}

@Composable
private fun ShareSheetBody(
    services: Services,
    router: Router,
    item: SharedThing,
    onDismiss: () -> Unit,
    onInvite: () -> Unit,
    folderShared: Boolean,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val preparing by services.sharing.preparing.collectAsState()

    var role by remember(item.id) { mutableStateOf(FolderRole.View) }
    var canDownload by remember(item.id) { mutableStateOf(false) }
    var expiryHours by remember(item.id) { mutableStateOf<Int?>(720) }
    var maxBytes by remember(item.id) { mutableStateOf<Long?>(null) }
    var label by remember(item.id) { mutableStateOf("") }
    var password by remember(item.id) { mutableStateOf<String?>(null) }
    var made by remember(item.id) { mutableStateOf<ShareLink?>(null) }
    var busy by remember(item.id) { mutableStateOf(false) }
    var error by remember(item.id) { mutableStateOf<Int?>(null) }
    var errorText by remember(item.id) { mutableStateOf<String?>(null) }
    var tooMany by remember(item.id) { mutableStateOf(false) }
    var dialog by remember(item.id) { mutableStateOf<ShareDialog?>(null) }
    var pwDraft by remember(item.id) { mutableStateOf("") }
    var labelDraft by remember(item.id) { mutableStateOf("") }
    val snack = remember { SnackbarHostState() }

    fun tell(res: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            scope.launch { snack.showSnackbar(context.getString(res)) }
        }
    }

    fun copyText(text: String, res: Int) {
        services.system.copySecret(text)
        tell(res)
    }

    fun makeLink() {
        if (busy || made != null || tooMany || preparing != null) return
        busy = true
        error = null
        errorText = null
        scope.launch {
            try {
                val options = LinkOptions(
                    expiresInHours = expiryHours,
                    passphrase = password,
                    role = if (item.isFolder) role else null,
                    label = if (item.isFolder) label.trim().takeIf { it.isNotEmpty() } else null,
                    maxBytes = if (item.isFolder && role != FolderRole.View) maxBytes else null,
                    canDownload = if (item.isFolder) true else canDownload,
                )
                val link = services.sharing.createLink(item.id, options)
                made = link
                val url = link.url?.toString().orEmpty()
                if (password == null) {
                    if (url.isNotEmpty()) services.system.copySecret(url)
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        router.toast(context.getString(R.string.share_link_copied))
                    }
                    onDismiss()
                } else if (url.isNotEmpty()) {
                    copyText(url, R.string.share_link_copied)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                val res = shareErrorRes(e)
                error = res
                errorText = if (res == R.string.share_err_generic) {
                    (e as? DriveError)?.text?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
                if (res == R.string.share_err_too_many) tooMany = true
            } finally {
                busy = false
            }
        }
    }

    fun copyLink() {
        val link = made
        if (link != null) {
            val url = link.url?.toString().orEmpty()
            if (url.isNotEmpty()) copyText(url, R.string.share_link_copied)
        } else {
            makeLink()
        }
    }

    fun sendCopy() {
        if (busy) return
        busy = true
        error = null
        errorText = null
        scope.launch {
            try {
                val file = services.files.exportCopy(listOf(item.id), zip = false).firstOrNull()
                    ?: error(R.string.share_err_send_copy)
                val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = context.contentResolver.getType(uri) ?: "*/*"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newUri(context.contentResolver, item.name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(send, null))
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                error = R.string.share_err_send_copy
                errorText = (e as? DriveError)?.text?.takeIf { it.isNotBlank() }
            } finally {
                busy = false
            }
        }
    }

    val rowsOn = made == null && !busy && preparing == null
    val picture = item.item
    val isPicture = picture?.isPicture == true
    val inviteAllowed = !isPicture && (!item.isFolder || folderShared)
    val madeHasPassword = made?.hasPassphrase == true && password != null

    ASheet(
        onDismiss = { if (!busy) onDismiss() },
        title = stringResource(R.string.share_title),
        modifier = modifier,
        actions = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (preparing != null) {
                    val p = preparing
                    if (p != null) {
                        Text(
                            text = stringResource(R.string.share_preparing, p.done, p.total),
                            modifier = Modifier.padding(bottom = 8.dp),
                            style = Ak.type.sub,
                            color = Ak.colors.sub,
                        )
                    }
                }
                ABtn(
                    label = stringResource(R.string.share_copy_link),
                    onClick = { copyLink() },
                    enabled = !tooMany && !busy && preparing == null,
                    busy = busy || preparing != null,
                    full = true,
                )
                when {
                    madeHasPassword -> ABtn(
                        label = stringResource(R.string.share_copy_password),
                        onClick = { password?.let { copyText(it, R.string.share_password_copied) } },
                        kind = ABtnKind.Text,
                        enabled = !busy,
                        full = true,
                    )
                    isPicture -> ABtn(
                        label = stringResource(R.string.share_send_a_copy),
                        onClick = { sendCopy() },
                        kind = ABtnKind.Text,
                        enabled = !busy,
                        full = true,
                    )
                    inviteAllowed -> ABtn(
                        label = stringResource(R.string.share_invite_someone),
                        onClick = onInvite,
                        kind = ABtnKind.Text,
                        enabled = !busy,
                        full = true,
                    )
                }
                SnackbarHost(snack)
            }
        },
    ) {
        AList {
            item {
                ARow(
                    title = item.name,
                    sub = sharingHeaderLine(item),
                    lead = if (isPicture && picture != null) {
                        ALead.Custom {
                            FileThumbnail(item = picture, size = ThumbSize.Row, files = services.files)
                        }
                    } else {
                        ALead.Tile(picture?.symbol ?: if (item.isFolder) AkIcon.Folder else AkIcon.File)
                    },
                )
            }
        }
        SharingErrorLine(error, errorText)
        AGroup {
            item {
                ARow(
                    title = stringResource(R.string.share_anyone_with_link),
                    sub = if (item.isFolder) {
                        role.title()
                    } else {
                        stringResource(if (canDownload) R.string.share_can_download else R.string.share_can_view)
                    },
                    sub2 = if (item.isFolder) roleSub(role) else null,
                    enabled = rowsOn,
                    onClick = { dialog = ShareDialog.Who },
                )
            }
            if (item.isFolder && role != FolderRole.View) {
                item {
                    ARow(
                        title = stringResource(R.string.share_upload_limit),
                        sub = uploadLimitTitle(maxBytes),
                        enabled = rowsOn,
                        onClick = { dialog = ShareDialog.Upload },
                    )
                }
            }
            item {
                ARow(
                    title = stringResource(R.string.share_link_expires),
                    sub = stringResource(expiryRes(expiryHours)),
                    enabled = rowsOn,
                    onClick = { dialog = ShareDialog.Expiry },
                )
            }
            item {
                ARow(
                    title = stringResource(R.string.share_password),
                    sub = stringResource(if (password != null) R.string.share_on else R.string.share_off),
                    enabled = rowsOn,
                    onClick = {
                        pwDraft = password.orEmpty()
                        dialog = ShareDialog.Password
                    },
                )
            }
            if (item.isFolder) {
                item {
                    ARow(
                        title = stringResource(R.string.share_label),
                        sub = label.takeIf { it.isNotBlank() } ?: stringResource(R.string.share_none),
                        enabled = rowsOn,
                        onClick = {
                            labelDraft = label
                            dialog = ShareDialog.Label
                        },
                    )
                }
            }
        }
    }

    when (dialog) {
        ShareDialog.Who -> {
            val options = if (item.isFolder) {
                listOf(
                    Choice(stringResource(R.string.share_can_view), null, role == FolderRole.View) { role = FolderRole.View },
                    Choice(stringResource(R.string.share_can_add), stringResource(R.string.share_add_sub), role == FolderRole.Add) { role = FolderRole.Add },
                    Choice(stringResource(R.string.share_can_edit), stringResource(R.string.share_edit_sub), role == FolderRole.Edit) { role = FolderRole.Edit },
                )
            } else {
                listOf(
                    Choice(stringResource(R.string.share_can_view), null, !canDownload) { canDownload = false },
                    Choice(stringResource(R.string.share_can_download), null, canDownload) { canDownload = true },
                )
            }
            RadioDialog(
                title = stringResource(R.string.share_anyone_with_link),
                onDismiss = { dialog = null },
                options = options,
            )
        }
        ShareDialog.Expiry -> RadioDialog(
            title = stringResource(R.string.share_link_expires),
            onDismiss = { dialog = null },
            options = listOf(
                Choice(stringResource(R.string.share_in_1_day), selected = expiryHours == 24) { expiryHours = 24 },
                Choice(stringResource(R.string.share_in_7_days), selected = expiryHours == 168) { expiryHours = 168 },
                Choice(stringResource(R.string.share_in_30_days), selected = expiryHours == 720) { expiryHours = 720 },
                Choice(stringResource(R.string.share_never), selected = expiryHours == null) { expiryHours = null },
            ),
        )
        ShareDialog.Upload -> RadioDialog(
            title = stringResource(R.string.share_upload_limit),
            onDismiss = { dialog = null },
            options = listOf(
                Choice(stringResource(R.string.share_no_limit), selected = maxBytes == null) { maxBytes = null },
                Choice(stringResource(R.string.share_limit_1gb), selected = maxBytes == GB) { maxBytes = GB },
                Choice(stringResource(R.string.share_limit_5gb), selected = maxBytes == 5 * GB) { maxBytes = 5 * GB },
                Choice(stringResource(R.string.share_limit_10gb), selected = maxBytes == 10 * GB) { maxBytes = 10 * GB },
            ),
        )
        ShareDialog.Password -> {
            val isFolder = item.isFolder
            val value = if (isFolder) pwDraft else pwDraft.trim()
            val valid = value.length >= 4 && value.isNotBlank()
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            fun setPassword() {
                password = value
                pwDraft = value
                dialog = null
            }
            val actions = buildList {
                add(ADialogAction(label = stringResource(R.string.share_cancel), onClick = { dialog = null }))
                if (password != null) {
                    add(ADialogAction(label = stringResource(R.string.share_remove_password), onClick = {
                        password = null
                        pwDraft = ""
                        dialog = null
                    }))
                }
                add(ADialogAction(
                    label = stringResource(R.string.share_set_password),
                    enabled = valid,
                    onClick = { setPassword() },
                ))
            }
            ADialog(
                title = stringResource(R.string.share_password_title),
                text = stringResource(R.string.share_password_text),
                onDismiss = { dialog = null },
                actions = actions,
            ) {
                AField(
                    value = pwDraft,
                    onValueChange = { pwDraft = it },
                    label = stringResource(R.string.share_password),
                    kind = AFieldKind.Password,
                    hint = stringResource(R.string.share_password_hint),
                    imeAction = ImeAction.Done,
                    onImeAction = { if (valid) setPassword() },
                    focusRequester = focus,
                    autofill = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        ShareDialog.Label -> {
            val actions = listOf(
                ADialogAction(label = stringResource(R.string.share_cancel), onClick = { dialog = null }),
                ADialogAction(label = stringResource(R.string.share_save), onClick = {
                    label = labelDraft.trim().take(60)
                    dialog = null
                }),
            )
            ADialog(
                title = stringResource(R.string.share_label),
                onDismiss = { dialog = null },
                actions = actions,
            ) {
                AField(
                    value = labelDraft,
                    onValueChange = { labelDraft = it.take(60) },
                    label = stringResource(R.string.share_label),
                    maxLength = 60,
                    imeAction = ImeAction.Done,
                    onImeAction = {
                        label = labelDraft.trim().take(60)
                        dialog = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        null -> Unit
    }
}

@Composable
private fun RadioDialog(title: String, onDismiss: () -> Unit, options: List<Choice>) {
    ADialog(
        title = title,
        onDismiss = onDismiss,
        actions = listOf(
            ADialogAction(
                label = stringResource(R.string.share_cancel),
                onClick = onDismiss,
            ),
        ),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            for (option in options) {
                ARadioRow(
                    title = option.label,
                    sub = option.sub,
                    selected = option.selected,
                    onClick = {
                        option.pick()
                        onDismiss()
                    },
                )
            }
        }
    }
}

@Composable
private fun expiryTitle(hours: Int?): String = stringResource(expiryRes(hours))

private fun expiryRes(hours: Int?): Int = when (hours) {
    24 -> R.string.share_in_1_day
    168 -> R.string.share_in_7_days
    null -> R.string.share_never
    else -> R.string.share_in_30_days
}

@Composable
private fun uploadLimitTitle(bytes: Long?): String = stringResource(uploadRes(bytes))

private fun uploadRes(bytes: Long?): Int = when (bytes) {
    GB -> R.string.share_limit_1gb
    5 * GB -> R.string.share_limit_5gb
    10 * GB -> R.string.share_limit_10gb
    else -> R.string.share_no_limit
}
