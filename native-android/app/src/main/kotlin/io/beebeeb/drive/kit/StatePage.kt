package io.beebeeb.drive.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileVersion
import io.beebeeb.drive.core.FilesService
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

enum class StateButtonStyle { Amber, Glass, Plain }

/**
 * The full-page state behind every empty, unreadable and failed screen: a
 * square tile on top, a bold heading, one paragraph and the actions beneath.
 */
@Composable
fun StatePage(
    icon: AkIcon,
    title: String,
    modifier: Modifier = Modifier,
    text: String = "",
    green: Boolean = false,
    large: Boolean = false,
    actions: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val side = if (large) 64.dp else 52.dp
    val tileColor = if (green) Ak.colors.greenBg else Ak.colors.tile
    val ink = if (green) Ak.colors.green else Ak.colors.glyph
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 40.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(side)
                .clip(RoundedCornerShape(side * 0.25f))
                .background(tileColor)
                .clearAndSetSemantics { },
            contentAlignment = Alignment.Center,
        ) {
            AIcon(icon, size = if (large) 28.dp else 24.dp, tint = ink)
        }
        Text(
            text = title,
            modifier = Modifier
                .padding(top = 16.dp)
                .semantics { heading() },
            style = Ak.type.head.copy(fontWeight = FontWeight.Bold),
            color = Ak.colors.ink,
            textAlign = TextAlign.Center,
        )
        if (text.isNotEmpty()) {
            Text(
                text = text,
                modifier = Modifier.padding(top = 8.dp),
                style = Ak.type.sub,
                color = Ak.colors.sub,
                textAlign = TextAlign.Center,
            )
        }
        val slot = actions
        if (slot != null) {
            Spacer(Modifier.height(20.dp))
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                slot()
            }
        }
    }
}

@Composable
fun StateButton(
    title: String,
    style: StateButtonStyle = StateButtonStyle.Plain,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busy: Boolean = false,
    onClick: () -> Unit,
) {
    when (style) {
        StateButtonStyle.Amber -> ABtn(
            label = title,
            onClick = onClick,
            modifier = modifier,
            kind = ABtnKind.Main,
            size = ABtnSize.Large,
            enabled = enabled,
            busy = busy,
        )
        StateButtonStyle.Glass -> ABtn(
            label = title,
            onClick = onClick,
            modifier = modifier,
            kind = ABtnKind.Tonal,
            size = ABtnSize.Large,
            enabled = enabled,
            busy = busy,
        )
        StateButtonStyle.Plain -> ABtn(
            label = title,
            onClick = onClick,
            modifier = modifier,
            kind = ABtnKind.Text,
            size = ABtnSize.Medium,
            enabled = enabled,
            busy = busy,
        )
    }
}

/**
 * "Couldn't decrypt this file": try again, report it, or open the newest
 * older version. Report copies the file and version so a problem can be found.
 */
@Composable
fun UnreadableState(
    item: FileItem,
    files: FilesService,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    onCopy: (String) -> Unit = {},
    onToast: (String) -> Unit = {},
    onOpenSupport: () -> Unit = {},
    onOpenCopy: (java.io.File) -> Unit = {},
    onError: ((Throwable) -> Unit)? = null,
) {
    var previous by remember(item.id) { mutableStateOf<FileVersion?>(null) }
    LaunchedEffect(item.id) {
        previous = try {
            files.details(item.id).versions.filter { !it.current }.maxByOrNull { it.number }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
    }
    var busy by remember(item.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val unknown = stringResource(R.string.kit_unknown)
    val reportText = stringResource(R.string.kit_file_version, item.id, item.versionID ?: unknown)
    val copiedText = stringResource(R.string.kit_file_id_copied)
    val openingText = stringResource(R.string.kit_opening)
    val openText = stringResource(R.string.kit_open_previous)
    val couldNotOpen = stringResource(R.string.kit_could_not_open)
    StatePage(
        icon = AkIcon.Warn,
        title = stringResource(R.string.kit_unreadable_title),
        modifier = modifier,
        text = stringResource(R.string.kit_unreadable_text),
        large = true,
    ) {
        StateButton(
            title = stringResource(R.string.kit_try_again),
            style = StateButtonStyle.Amber,
            onClick = onRetry,
        )
        StateButton(
            title = stringResource(R.string.kit_report_problem),
            style = StateButtonStyle.Plain,
            onClick = {
                onCopy(reportText)
                onToast(copiedText)
                onOpenSupport()
            },
        )
        val version = previous
        if (version != null) {
            StateButton(
                title = if (busy) openingText else openText,
                style = StateButtonStyle.Plain,
                enabled = !busy,
                onClick = {
                    if (!busy) {
                        busy = true
                        scope.launch {
                            try {
                                val copy = files.unlocking(item.id) { files.exportVersion(item.id, version.id) }
                                busy = false
                                onOpenCopy(copy)
                            } catch (c: CancellationException) {
                                busy = false
                                throw c
                            } catch (e: Throwable) {
                                busy = false
                                val report = onError
                                if (report != null) report(e) else onToast(e.words ?: couldNotOpen)
                            }
                        }
                    }
                },
            )
        }
    }
}
