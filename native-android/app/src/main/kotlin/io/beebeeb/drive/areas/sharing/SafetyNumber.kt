package io.beebeeb.drive.areas.sharing

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.SafetyNumber
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.AActions
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.ASafety
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.ATile
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkTone
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StatePage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * DA-0513 and 0513b: the safety number of one person, and the stopped state after a mismatch.
 *
 * [title] is the full name ("Jonas Meier", the safety number's own title); [shortName] is the first name the
 * drawing puts in its sentences ("Jonas"). [matched] runs after the server took "they match": the person's screen
 * closes the comparison, the invite sheet accepts a key warning and then closes. [remove] takes the person's access
 * away; when it is null the remove button is not drawn. "Compare again" only lifts the stop on this screen's view:
 * the server keeps the stop until setSafetyMatch says they match.
 */
@Composable
fun SafetyNumberScreen(
    services: Services,
    email: String,
    title: String,
    shortName: String,
    onBack: () -> Unit,
    matched: suspend () -> Unit,
    remove: (suspend () -> Unit)? = null,
    onRemoved: () -> Unit = {},
    thingName: String = "",
    thingIsFolder: Boolean = true,
    modifier: Modifier = Modifier,
) {
    var number by remember(email) { mutableStateOf<SafetyNumber?>(null) }
    var failed by remember(email) { mutableStateOf(false) }
    var tick by remember(email) { mutableStateOf(0) }
    var stopped by remember(email) { mutableStateOf(false) }
    var busy by remember(email) { mutableStateOf(false) }
    var error by remember(email) { mutableStateOf<Int?>(null) }
    var askRemove by remember(email) { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    BackHandler { if (!busy) onBack() }

    LaunchedEffect(email, tick) {
        failed = false
        number = null
        try {
            val n = services.sharing.safetyNumber(email)
            number = n
            stopped = n.stopped
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            failed = true
        }
    }

    fun answer(match: Boolean) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                services.sharing.setSafetyMatch(email, match)
                if (match) {
                    matched()
                } else {
                    stopped = true
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                error = R.string.safety_cant_save
            } finally {
                busy = false
            }
        }
    }

    val n = number
    AScreen(
        modifier = modifier,
        bar = {
            ABar(
                title = stringResource(R.string.safety_title),
                onBack = { if (!busy) onBack() },
            )
        },
        bottom = if (n != null) {
            {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    SharingErrorLine(error)
                    AActions {
                        if (stopped) {
                            ABtn(
                                label = stringResource(R.string.safety_compare_again),
                                onClick = {
                                    stopped = false
                                    error = null
                                },
                                enabled = !busy,
                                full = true,
                            )
                            if (remove != null) {
                                ABtn(
                                    label = stringResource(R.string.safety_remove_access, shortName),
                                    onClick = { askRemove = true },
                                    kind = ABtnKind.DangerText,
                                    enabled = !busy,
                                    full = true,
                                )
                            }
                        } else {
                            ABtn(
                                label = stringResource(R.string.safety_they_match),
                                onClick = { answer(true) },
                                enabled = !busy,
                                busy = busy,
                                full = true,
                            )
                            ABtn(
                                label = stringResource(R.string.safety_they_dont_match),
                                onClick = { answer(false) },
                                kind = ABtnKind.Text,
                                enabled = !busy,
                                full = true,
                            )
                        }
                    }
                }
            }
        } else {
            null
        },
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
            n == null -> ASkeleton(rows = 5)
            else -> {
                if (stopped) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        ATile(
                            icon = AkIcon.Warn,
                            tone = AkTone.Red,
                            size = 64.dp,
                            filled = true,
                        )
                        Text(
                            text = stringResource(R.string.safety_stopped_title, shortName),
                            modifier = Modifier
                                .padding(top = 16.dp)
                                .semantics {
                                    heading()
                                    liveRegion = LiveRegionMode.Polite
                                },
                            style = Ak.type.head.copy(fontWeight = FontWeight.Bold),
                            color = Ak.colors.ink,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = stringResource(R.string.safety_stopped_sub),
                            modifier = Modifier.padding(top = 6.dp),
                            style = Ak.type.sub,
                            color = Ak.colors.sub,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = stringResource(R.string.safety_stopped_note, shortName),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 16.dp),
                            style = Ak.type.sub,
                            color = Ak.colors.ink2,
                            textAlign = TextAlign.Center,
                        )
                    }
                } else {
                    Text(
                        text = stringResource(R.string.safety_compare_note, shortName),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        style = Ak.type.sub,
                        color = Ak.colors.ink2,
                    )
                }
                ASafety(
                    groups = n.groups,
                    mismatch = stopped,
                    title = title,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                if (stopped) {
                    Text(
                        text = stringResource(R.string.safety_again_note, shortName),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        style = Ak.type.sub,
                        color = Ak.colors.sub,
                    )
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (askRemove && remove != null) {
        RemoveAccessDialog(
            shortName = shortName,
            thingName = thingName,
            isFolder = thingIsFolder,
            busy = busy,
            onCancel = { if (!busy) askRemove = false },
            onConfirm = {
                if (!busy) {
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            remove()
                            askRemove = false
                            onRemoved()
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Throwable) {
                            askRemove = false
                            error = R.string.person_cant_remove
                        } finally {
                            busy = false
                        }
                    }
                }
            },
        )
    }
}

/**
 * DA-0512b: "Remove Jonas's access?" with Cancel and the red Remove access. [isFolder] picks the sentence about
 * the shared folder or the shared file; [thingName] is that folder or file in the sentence.
 */
@Composable
fun RemoveAccessDialog(
    shortName: String,
    thingName: String,
    isFolder: Boolean,
    busy: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val text = if (isFolder) {
        stringResource(R.string.person_remove_folder_text, shortName, thingName)
    } else {
        stringResource(R.string.person_remove_file_text, shortName, thingName)
    }
    ADialog(
        title = stringResource(R.string.person_remove_title, shortName),
        text = text,
        onDismiss = { if (!busy) onCancel() },
        actions = listOf(
            ADialogAction(
                label = stringResource(R.string.share_cancel),
                enabled = !busy,
                onClick = onCancel,
            ),
            ADialogAction(
                label = stringResource(R.string.person_remove_access),
                danger = true,
                enabled = !busy,
                busy = busy,
                onClick = onConfirm,
            ),
        ),
    )
}
