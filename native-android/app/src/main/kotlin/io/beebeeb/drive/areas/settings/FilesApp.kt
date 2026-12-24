package io.beebeeb.drive.areas.settings

import android.content.Intent
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.setup.formatBytes
import io.beebeeb.drive.core.FilesAppStatus
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.provider.ProviderSwitch
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.ANumbered
import io.beebeeb.kit.ANumberedItem
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASwitchRow
import io.beebeeb.kit.rememberSnackState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What waits to upload when the switch is tapped, read fresh from the service. */
private data class PendingOff(val count: Int?, val bytes: Long)

/** DA-0746: Beebeeb in Android's Files app, with the warning DA-0746b before it is turned off. */
@Composable
fun FilesAppScreen(services: Services, router: Router) {
    val context = LocalContext.current
    val snack = rememberSnackState()
    val scope = rememberCoroutineScope()
    var inFiles by remember { mutableStateOf(runCatching { ProviderSwitch.isEnabled(context) }.getOrDefault(false)) }
    var status by remember { mutableStateOf<FilesAppStatus?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<PendingOff?>(null) }
    val failedMsg = stringResource(R.string.filesapp_unavailable)
    val openFailed = stringResource(R.string.settings_could_not_open)

    // Derives the id of the signed-in account each time: a root id of another account does not open this one.
    val rootUri = ProviderSwitch.rootDocumentUri(context)
    val openIntent = remember(rootUri) { Intent(Intent.ACTION_VIEW).setData(rootUri) }
    // Asked off the main thread: the question reaches our own provider, which waits for the account's io.
    val canOpen by produceState(false, openIntent, inFiles) {
        value = inFiles && withContext(Dispatchers.IO) {
            runCatching { openIntent.resolveActivity(context.packageManager) != null }.getOrDefault(false)
        }
    }

    fun refresh() {
        inFiles = runCatching { ProviderSwitch.isEnabled(context) }.getOrDefault(inFiles)
        scope.launch { status = runCatching { services.system.filesStatus() }.getOrNull() }
    }

    fun turnOn() {
        scope.launch {
            busy = true
            try {
                services.system.setFilesLocation(true)
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                snack.show(failedMsg)
            } finally {
                busy = false
            }
        }
    }

    fun turnOff() {
        scope.launch {
            busy = true
            try {
                services.system.setFilesLocation(false)
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                snack.show(failedMsg)
            } finally {
                busy = false
            }
        }
    }

    fun askOff() {
        scope.launch {
            val fresh = runCatching { services.system.filesStatus() }.getOrNull() ?: status
            pending = PendingOff(fresh?.waitingCount, fresh?.waitingBytes ?: 0L)
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(Unit) { refresh() }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val st = status
    val inFilesValue = stringResource(if (inFiles) R.string.filesapp_on else R.string.filesapp_off)
    val syncValue = when {
        !inFiles -> stringResource(R.string.filesapp_off)
        st == null -> "--"
        st.syncing -> stringResource(R.string.filesapp_syncing)
        else -> when (val count = st.waitingCount) {
            0 -> stringResource(R.string.filesapp_up_to_date)
            null -> stringResource(R.string.filesapp_waiting_unknown)
            1 -> stringResource(R.string.filesapp_waiting_one)
            else -> stringResource(R.string.filesapp_waiting_many, count)
        }
    }
    val problems = st?.problems.orEmpty()
    val attentionValue = if (problems.isEmpty()) {
        stringResource(R.string.filesapp_none)
    } else {
        problems.size.toString()
    }

    AScreen(
        modifier = Modifier.fillMaxSize(),
        bar = { ABar(title = stringResource(R.string.filesapp_title), onBack = { router.dismiss() }) },
        snackbar = snack,
    ) {
        AGroup(footer = stringResource(R.string.filesapp_people_footer), first = true) {
            item {
                ASwitchRow(
                    title = stringResource(R.string.filesapp_toggle),
                    checked = inFiles,
                    onCheckedChange = { want -> if (want) turnOn() else askOff() },
                    sub = stringResource(R.string.filesapp_toggle_sub),
                    enabled = !busy,
                )
            }
        }
        AGroup(title = stringResource(R.string.filesapp_status)) {
            item { ARow(title = stringResource(R.string.filesapp_in_files), sub = inFilesValue) }
            item { ARow(title = stringResource(R.string.filesapp_sync), sub = syncValue) }
            item { ARow(title = stringResource(R.string.filesapp_attention), sub = attentionValue) }
            problems.forEach { problem ->
                item { ARow(title = problem.name, sub = problem.reason) }
            }
        }
        if (canOpen) {
            Box(Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 16.dp)) {
                ABtn(
                    label = stringResource(R.string.filesapp_open_files),
                    onClick = {
                        try {
                            context.startActivity(openIntent)
                        } catch (_: Exception) {
                            router.toast(openFailed)
                        }
                    },
                    kind = ABtnKind.Tonal,
                    full = true,
                )
            }
        }
        AGroup(title = stringResource(R.string.filesapp_cant_see)) {
            item {
                ANumbered(
                    items = listOf(
                        ANumberedItem(stringResource(R.string.filesapp_step_open)),
                        ANumberedItem(stringResource(R.string.filesapp_step_menu), text = stringResource(R.string.filesapp_step_menu_text)),
                        ANumberedItem(stringResource(R.string.filesapp_step_choose)),
                    ),
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        val fallbackPhone = stringResource(R.string.filesapp_place_this_phone)
        val phoneName = remember(fallbackPhone) { Build.MODEL?.takeIf { it.isNotBlank() } ?: fallbackPhone }
        PlacesPicture(phoneName)
        Spacer(Modifier.height(24.dp))
    }

    pending?.let { ask ->
        val count = ask.count
        val hasWaiting = count == null || count > 0
        val counted = if (count != null && count > 0) {
            val files = if (count == 1) {
                stringResource(R.string.filesapp_count_one)
            } else {
                stringResource(R.string.filesapp_count_many, count)
            }
            stringResource(R.string.filesapp_waiting_size, files, formatBytes(ask.bytes))
        } else {
            ""
        }
        val before = stringResource(R.string.filesapp_turn_off_before)
        val after = stringResource(R.string.filesapp_turn_off_after)
        ADialog(
            title = stringResource(R.string.filesapp_turn_off_title),
            onDismiss = { pending = null },
            actions = listOf(
                ADialogAction(label = stringResource(R.string.filesapp_cancel), onClick = { pending = null }),
                ADialogAction(
                    label = stringResource(R.string.filesapp_turn_off),
                    danger = hasWaiting,
                    onClick = {
                        pending = null
                        turnOff()
                    },
                ),
            ),
            content = {
                when {
                    count == null -> Text(
                        stringResource(R.string.filesapp_turn_off_unknown),
                        style = Ak.type.body,
                        color = Ak.colors.ink2,
                    )
                    count > 0 -> Text(
                        buildAnnotatedString {
                            append(before)
                            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = Ak.colors.ink)) { append(counted) }
                            append(after)
                        },
                        style = Ak.type.body,
                        color = Ak.colors.ink2,
                    )
                    else -> Text(
                        stringResource(R.string.filesapp_turn_off_plain),
                        style = Ak.type.body,
                        color = Ak.colors.ink2,
                    )
                }
            },
        )
    }
}

/** The list of places in Android's Files app, as a picture: one image, nothing in it can be tapped. */
@Composable
private fun PlacesPicture(phoneName: String) {
    val label = stringResource(R.string.filesapp_picture_label)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AkSize.gutter)
            .clip(RoundedCornerShape(AkSize.cornerBlock))
            .background(Ak.colors.raise)
            .clearAndSetSemantics {
                contentDescription = label
                role = Role.Image
            }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.filesapp_places_title),
            modifier = Modifier.padding(start = 12.dp, top = 4.dp),
            style = Ak.type.label,
            color = Ak.colors.sub,
        )
        PlaceRow(icon = AkIcon.Download, text = stringResource(R.string.filesapp_place_downloads))
        PlaceRow(icon = AkIcon.Phone, text = phoneName)
        PlaceRow(icon = null, text = stringResource(R.string.filesapp_place_drive))
    }
}

@Composable
private fun PlaceRow(icon: AkIcon?, text: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            AIcon(icon, size = 24.dp, tint = Ak.colors.ink2)
        } else {
            Image(
                painter = painterResource(R.drawable.app_mark),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
            )
        }
        Text(text, style = Ak.type.body, color = Ak.colors.ink)
    }
}
