package io.beebeeb.drive.areas.add

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.ConflictChoice
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.core.SyncProblem
import io.beebeeb.drive.core.UploadConflict
import io.beebeeb.drive.kit.TwoVersionsSheet as KitTwoVersionsSheet
import io.beebeeb.drive.kit.formatSize
import io.beebeeb.drive.kit.listText
import io.beebeeb.drive.kit.words
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkTone
import io.beebeeb.kit.ANote
import io.beebeeb.kit.ASheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.Instant

/** One side of a clash, ready to show: which device, when and how big. */
private data class Edition(val device: String?, val date: Instant?, val size: Long?)

private data class Clash(
    val name: String,
    val note: String,
    val mine: Edition,
    val theirs: Edition,
)

/**
 * DA-0429 Two versions: one file with two versions, from an upload that clashes with a file already here
 * ([Route.Conflict] with an upload conflict id) or from a sync problem ([Route.Conflict] with its id). Drawn by
 * the kit's TwoVersionsSheet; this only finds the clash and sends the choice on.
 */
@Composable
fun TwoVersionsSheet(id: String, services: Services, router: Router) {
    val presented = rememberPresentedId(router)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uploads by services.transfers.conflicts.collectAsState()
    var problems by remember { mutableStateOf<List<SyncProblem>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<ConflictChoice?>(null) }
    var all by remember { mutableStateOf(false) }
    val fail = stringResource(R.string.add_could_not_save)
    val loadFail = stringResource(R.string.add_could_not_load)
    val retry = stringResource(R.string.add_try_again)

    suspend fun reload() {
        try {
            problems = services.files.syncProblems()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            error = e.words ?: loadFail
        }
    }
    LaunchedEffect(id) { reload() }

    val upload = uploads.firstOrNull { it.id == id }
    val sync = problems?.find { it.id == id && it.conflict != null }
    LaunchedEffect(problems != null, upload?.id, sync?.id) {
        if (problems != null && upload == null && sync == null) closePresented(router, presented)
    }

    val clash: Clash? = when {
        upload != null -> uploadClash(upload, stringResource(R.string.add_upload_clash))
        sync != null -> syncClash(sync, stringResource(R.string.add_changed_both))
        else -> null
    }

    val choose: (ConflictChoice) -> Unit = { choice ->
        if (busy == null && clash != null) {
            busy = choice
            scope.launch {
                try {
                    if (upload != null) {
                        val count = if (all) uploads.size else 1
                        services.transfers.resolve(upload.id, choice, all)
                        if (choice == ConflictChoice.Skip) {
                            val msg = if (count == 1) {
                                context.getString(R.string.add_skipped_one)
                            } else {
                                context.getString(R.string.add_skipped_many, count)
                            }
                            router.toast(msg)
                        }
                    } else if (sync != null) {
                        services.files.resolveSync(sync.id, choice)
                    }
                    error = null
                    reload()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    error = e.words ?: fail
                } finally {
                    busy = null
                }
            }
        }
    }

    if (clash != null) {
        KitTwoVersionsSheet(
            name = clash.name,
            mineValue = editionLine(clash.mine),
            theirsValue = editionLine(clash.theirs),
            onDismiss = { closePresented(router, presented) },
            choose = choose,
            note = clash.note,
            device = clash.theirs.device?.takeIf { it.isNotBlank() },
            busy = busy,
            error = error,
            all = if (upload != null) uploads.size else 0,
            allOn = all,
            onAllChange = { all = it },
        )
    } else {
        ASheet(
            onDismiss = { closePresented(router, presented) },
            title = stringResource(R.string.actions_two_versions),
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter).padding(bottom = 16.dp)) {
                if (error != null) {
                    ANote(error ?: "", Modifier.fillMaxWidth(), icon = AkIcon.Warn, tone = AkTone.Red)
                    ABtn(
                        label = retry,
                        onClick = { error = null; scope.launch { reload() } },
                        kind = ABtnKind.Tonal,
                        full = true,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                } else {
                    CircularProgressIndicator(
                        color = Ak.colors.sub,
                        modifier = Modifier.padding(top = 16.dp).size(AkSize.icon),
                    )
                }
            }
        }
    }
}

private fun uploadClash(upload: UploadConflict, note: String): Clash = Clash(
    name = upload.name,
    note = note,
    mine = Edition(device = null, date = upload.newDate, size = upload.newSize),
    theirs = Edition(device = upload.existingDevice, date = upload.existingDate, size = upload.existingSize),
)

private fun syncClash(problem: SyncProblem, note: String): Clash? {
    val conflict = problem.conflict ?: return null
    return Clash(
        name = problem.name,
        note = note,
        mine = Edition(device = conflict.mine.device, date = conflict.mine.date, size = conflict.mine.size),
        theirs = Edition(device = conflict.theirs.device, date = conflict.theirs.date, size = conflict.theirs.size),
    )
}

@Composable
private fun editionLine(edition: Edition): String =
    listOfNotNull(edition.date?.listText(), edition.size?.let { formatSize(it) }).joinToString(" · ")
