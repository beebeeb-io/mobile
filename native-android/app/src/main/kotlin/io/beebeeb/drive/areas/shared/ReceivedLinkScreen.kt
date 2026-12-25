package io.beebeeb.drive.areas.shared

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.ReceivedLink
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.clockTime
import io.beebeeb.drive.kit.dayText
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.opening
import io.beebeeb.drive.kit.symbol
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.AField
import io.beebeeb.kit.AFieldKind
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.ARing
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ATile
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * A link someone sent me: DA-0505 and the received-link screen of the sharing flow. It unlocks with a passphrase
 * when the link has one, tells what the file is, and saves it to Drive or opens it in the browser.
 */
@Composable
internal fun ReceivedLinkScreen(services: Services, router: Router, token: String, secret: String?) {
    val context = LocalContext.current
    val res = context.resources
    val scope = rememberCoroutineScope()
    val zone = remember { ZoneId.systemDefault() }
    val now = remember { Instant.now() }

    val presented by router.presented.collectAsState()
    val live = presented.lastOrNull { presentedLayer ->
        val route = presentedLayer.route
        route is Route.ReceivedLink && route.token == token
    }?.route as? Route.ReceivedLink
    // The key may arrive with the route in memory; it is never written down.
    val useSecret = live?.secret ?: secret
    val isSheet = live != null

    var link by remember { mutableStateOf<ReceivedLink?>(null) }
    var locked by remember { mutableStateOf(false) }
    var passphrase by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf<FileItem?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var retryable by remember { mutableStateOf(false) }

    fun web(): Uri = services.sharing.webURL(token, useSecret)

    suspend fun open(typed: String?) {
        error = null
        try {
            link = services.sharing.openReceived(token, useSecret, typed)
            passphrase = ""
        } catch (c: CancellationException) {
            throw c
        } catch (e: DriveError) {
            if (e.kind == DriveError.Kind.NeedsPassword) {
                // The first time only asks; later it says why the passphrase did not work.
                if (locked) error = e.text.takeIf { it.isNotBlank() } ?: res.getString(R.string.shared_link_unavailable)
                locked = true
            } else {
                retryable = e.kind == DriveError.Kind.Offline ||
                    e.kind == DriveError.Kind.Unreachable ||
                    e.kind is DriveError.Kind.WaitSeconds
                error = errorLine(e, res.getString(R.string.shared_link_unavailable))
            }
        } catch (e: Throwable) {
            retryable = false
            error = errorLine(e, res.getString(R.string.shared_link_unavailable))
        }
    }

    LaunchedEffect(token, useSecret) {
        if (link == null && !locked && error == null) open(null)
    }

    fun unlock() {
        if (passphrase.isEmpty() || busy) return
        busy = true
        val typed = passphrase
        scope.launch {
            try {
                open(typed)
            } finally {
                busy = false
            }
        }
    }

    fun save(target: ReceivedLink) {
        // Busy from the tap, so a second one does not ask for a folder and save again.
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val pick = router.pickFolder(res.getString(R.string.shared_save_to))
                if (pick == null) return@launch
                try {
                    saved = services.sharing.save(target, pick.id)
                    router.toast(res.getString(R.string.shared_saving_to_drive))
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Throwable) {
                    error = errorLine(e, res.getString(R.string.shared_could_not_save))
                    router.toast(res.getString(R.string.shared_could_not_save))
                }
            } catch (c: CancellationException) {
                throw c
            } finally {
                busy = false
            }
        }
    }

    fun browse(uri: Uri) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: Exception) {
            router.toast(res.getString(R.string.shared_could_not_open_link))
        }
    }

    val bar: @Composable () -> Unit = {
        if (isSheet) {
            ABar(title = stringResource(R.string.shared_received_title), onClose = { router.dismiss() })
        } else {
            ABar(title = stringResource(R.string.shared_received_title), onBack = { router.dismiss() })
        }
    }

    AScreen(modifier = Modifier.fillMaxSize(), bar = bar) {
        val current = link
        val msg = error
        when {
            current != null -> ReceivedFile(
                link = current,
                now = now,
                zone = zone,
                saved = saved,
                busy = busy,
                hasSecret = useSecret != null,
                error = msg,
                onSave = { save(current) },
                onOpen = { item -> router.cover(opening(item, listOf(item))) },
                onBrowser = { browse(current.browserURL ?: web()) },
            )
            locked -> {
                AGroup(
                    title = stringResource(R.string.shared_password_protected),
                    footer = stringResource(R.string.shared_password_protected_text),
                    first = true,
                ) {
                    item {
                        AField(
                            value = passphrase,
                            onValueChange = {
                                passphrase = it
                                if (it.isNotEmpty()) error = null
                            },
                            label = stringResource(R.string.shared_passphrase),
                            kind = AFieldKind.Password,
                            enabled = !busy,
                            imeAction = ImeAction.Go,
                            onImeAction = { unlock() },
                        )
                    }
                }
                if (msg != null) {
                    Text(
                        text = msg,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        color = Ak.colors.red,
                        style = Ak.type.sub,
                    )
                }
                ABtn(
                    label = stringResource(R.string.shared_unlock_file),
                    onClick = { unlock() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    enabled = passphrase.isNotEmpty() && !busy,
                    busy = busy,
                    full = true,
                )
                Text(
                    text = stringResource(R.string.shared_encrypted_footer),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    color = Ak.colors.sub,
                    style = Ak.type.sub,
                    textAlign = TextAlign.Center,
                )
            }
            msg != null -> StatePage(
                icon = AkIcon.Warn,
                title = stringResource(R.string.shared_link_unavailable),
                modifier = Modifier.fillMaxWidth(),
                text = msg,
                actions = {
                    StateButton(
                        title = stringResource(if (retryable) R.string.shared_try_again else R.string.shared_try_in_browser),
                        style = StateButtonStyle.Amber,
                        onClick = {
                            if (retryable) {
                                scope.launch { open(null) }
                            } else {
                                browse(web())
                            }
                        },
                    )
                },
            )
            else -> Box(
                modifier = Modifier.fillMaxWidth().padding(top = 48.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    ARing(size = 28.dp)
                    Text(
                        text = stringResource(R.string.shared_loading_share),
                        modifier = Modifier.padding(top = 12.dp),
                        color = Ak.colors.sub,
                        style = Ak.type.sub,
                    )
                }
            }
        }
    }
}

/** The received file, once its link opened: its name, what the link tells about it, and the two ways to use it. */
@Composable
private fun ReceivedFile(
    link: ReceivedLink,
    now: Instant,
    zone: ZoneId,
    saved: FileItem?,
    busy: Boolean,
    hasSecret: Boolean,
    error: String?,
    onSave: () -> Unit,
    onOpen: (FileItem) -> Unit,
    onBrowser: () -> Unit,
) {
    val res = LocalContext.current.resources
    val note = when {
        link.browserURL != null -> stringResource(R.string.shared_folder_in_browser)
        saved != null -> stringResource(R.string.shared_saved_decrypted)
        !hasSecret -> stringResource(R.string.shared_open_original)
        else -> null
    }
    Column(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ATile(icon = link.kind.symbol, size = 64.dp, filled = true)
            Text(
                text = link.name,
                modifier = Modifier.padding(top = 12.dp, start = 24.dp, end = 24.dp),
                color = Ak.colors.ink,
                style = Ak.type.head,
                textAlign = TextAlign.Center,
            )
        }
        AGroup(footer = stringResource(R.string.shared_encrypted_footer)) {
            if (!link.from.isNullOrBlank()) {
                item { ARow(title = stringResource(R.string.shared_shared_by), value = link.from) }
            }
            if (link.size > 0) {
                item { ARow(title = stringResource(R.string.shared_size_label), value = formatSize(link.size)) }
            }
            link.expires?.let { expires ->
                item {
                    ARow(
                        title = stringResource(R.string.shared_expiry_label),
                        value = if (expires.isBefore(now)) {
                            res.getString(R.string.shared_expired)
                        } else {
                            expires.dayText(now, zone) + " " + expires.clockTime(zone)
                        },
                    )
                }
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // A folder is only for the browser; without the key in the link nothing can be saved here.
            val kept = saved
            if (link.browserURL == null) {
                if (kept != null) {
                    ABtn(
                        label = stringResource(R.string.shared_open),
                        onClick = { onOpen(kept) },
                        full = true,
                    )
                } else if (hasSecret) {
                    ABtn(
                        label = stringResource(R.string.shared_save_to_drive),
                        onClick = onSave,
                        busy = busy,
                        enabled = !busy,
                        full = true,
                    )
                }
            }
            ABtn(
                label = stringResource(R.string.shared_open_in_browser),
                onClick = onBrowser,
                kind = ABtnKind.Tonal,
                icon = AkIcon.Globe,
                full = true,
            )
        }
        if (error != null) {
            Text(
                text = error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                color = Ak.colors.red,
                style = Ak.type.sub,
                textAlign = TextAlign.Center,
            )
        }
        if (note != null) {
            Text(
                text = note,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                color = Ak.colors.sub,
                style = Ak.type.sub,
                textAlign = TextAlign.Center,
            )
        }
    }
}
