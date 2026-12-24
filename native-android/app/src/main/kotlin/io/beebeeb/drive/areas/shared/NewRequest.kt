package io.beebeeb.drive.areas.shared

import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.RequestOptions
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.ADialogRows
import io.beebeeb.kit.AField
import io.beebeeb.kit.AFieldKind
import io.beebeeb.kit.AFields
import io.beebeeb.kit.AFull
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.ARadioRow
import io.beebeeb.kit.ARow
import io.beebeeb.kit.ATextAction
import io.beebeeb.kit.Ak
import java.text.NumberFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val DEFAULT_EXPIRES: Int = 30 * 86_400
private const val NO_LIMIT_FILES: Int = 1000
private val SIZE_CHOICES: List<Pair<Long?, Int>> = listOf(
    null to R.string.shared_no_limit,
    100_000_000L to R.string.shared_size_100_mb,
    500_000_000L to R.string.shared_size_500_mb,
    1_000_000_000L to R.string.shared_size_1_gb,
    5_000_000_000L to R.string.shared_size_5_gb,
)

/** DA-0504: the New request form, over the whole screen, with its pickers and the discard question. */
@Composable
internal fun NewRequestScreen(services: Services, router: Router) {
    val context = LocalContext.current
    val res = context.resources
    val scope = rememberCoroutineScope()

    var title by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var folder by remember { mutableStateOf<FileID?>(null) }
    var folderName by remember { mutableStateOf<String?>(null) }
    var expires by remember { mutableStateOf<Int?>(DEFAULT_EXPIRES) }
    var maxFiles by remember { mutableStateOf(NO_LIMIT_FILES) }
    var maxBytes by remember { mutableStateOf<Long?>(null) }
    var picker by remember { mutableStateOf<String?>(null) }
    var editingFiles by remember { mutableStateOf(false) }
    var filesText by remember { mutableStateOf(NO_LIMIT_FILES.toString()) }
    var filesError by remember { mutableStateOf<Int?>(null) }
    var confirmDiscard by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf<String?>(null) }

    val dirty = title.isNotBlank() || note.isNotBlank() || folder != null ||
        expires != DEFAULT_EXPIRES || maxFiles != NO_LIMIT_FILES || maxBytes != null
    val canCreate = title.trim().isNotEmpty() && !busy

    fun close() {
        if (busy) return
        if (dirty) confirmDiscard = true else router.dismiss()
    }

    fun pickFolder() {
        scope.launch {
            val pick = try {
                router.pickFolder(res.getString(R.string.shared_files_go_to))
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
            if (pick == null) return@launch
            folder = pick.id
            folderName = if (pick.id == null) {
                null
            } else {
                try {
                    services.files.item(pick.id).name
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    null
                }
            }
        }
    }

    fun create() {
        if (!canCreate) return
        busy = true
        failed = null
        scope.launch {
            try {
                val options = RequestOptions(
                    title = title.trim(),
                    note = note.trim().takeIf { it.isNotEmpty() },
                    folder = folder,
                    maxFiles = maxFiles,
                    maxBytes = maxBytes,
                    expiresInSeconds = expires,
                )
                val request = services.requests.create(options)
                val url = try {
                    services.requests.link(request)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    null
                }
                if (url != null) {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, url.toString())
                    }
                    try {
                        context.startActivity(Intent.createChooser(send, null))
                    } catch (_: Exception) {
                        router.toast(res.getString(R.string.shared_could_not_share))
                    }
                    busy = false
                    router.dismiss()
                } else {
                    busy = false
                    router.dismiss()
                    router.toast(res.getString(R.string.shared_link_missing))
                }
            } catch (c: CancellationException) {
                busy = false
                throw c
            } catch (e: Throwable) {
                busy = false
                failed = errorLine(e, res.getString(R.string.shared_couldnt_create))
            }
        }
    }

    AFull(
        title = stringResource(R.string.shared_new_request),
        onClose = { close() },
        action = ATextAction(
            label = stringResource(R.string.shared_create_link),
            enabled = canCreate,
            main = true,
            onClick = { create() },
        ),
    ) {
        Column(Modifier.fillMaxWidth()) {
            AFields(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                AField(
                    value = title,
                    onValueChange = { title = it },
                    label = stringResource(R.string.shared_title_label),
                    placeholder = stringResource(R.string.shared_title_placeholder),
                    enabled = !busy,
                    maxLength = 200,
                )
                AField(
                    value = note,
                    onValueChange = { note = it },
                    label = stringResource(R.string.shared_note_label),
                    placeholder = stringResource(R.string.shared_note_placeholder),
                    enabled = !busy,
                    singleLine = false,
                    minLines = 2,
                    maxLines = 6,
                    maxLength = 2000,
                )
            }
            val error = failed
            if (error != null) {
                Text(
                    text = error,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    color = Ak.colors.red,
                    style = Ak.type.sub,
                )
            }
            AGroup(modifier = Modifier.padding(top = 8.dp), footer = stringResource(R.string.shared_request_footer)) {
                item {
                    ARow(
                        title = stringResource(R.string.shared_files_go_to),
                        sub = folderName ?: stringResource(R.string.shared_files_name),
                        enabled = !busy,
                        onClick = { pickFolder() },
                    )
                }
                item {
                    ARow(
                        title = stringResource(R.string.shared_expires_label),
                        sub = stringResource(expiresLabel(expires)),
                        enabled = !busy,
                        onClick = { picker = EXPIRES },
                    )
                }
                item {
                    ARow(
                        title = stringResource(R.string.shared_most_files),
                        sub = if (maxFiles == 1) {
                            stringResource(R.string.shared_one_file)
                        } else {
                            stringResource(
                                R.string.shared_up_to_files,
                                NumberFormat.getIntegerInstance().format(maxFiles),
                            )
                        },
                        enabled = !busy,
                        onClick = {
                            filesText = maxFiles.toString()
                            filesError = null
                            editingFiles = true
                        },
                    )
                }
                item {
                    ARow(
                        title = stringResource(R.string.shared_total_size),
                        sub = stringResource(sizeLabel(maxBytes)),
                        enabled = !busy,
                        onClick = { picker = SIZE },
                    )
                }
            }
        }
    }

    if (picker != null) {
        ADialog(
            title = stringResource(if (picker == EXPIRES) R.string.shared_expires_label else R.string.shared_total_size),
            onDismiss = { picker = null },
            actions = listOf(
                ADialogAction(label = stringResource(R.string.shared_cancel)) { picker = null },
            ),
        ) {
            ADialogRows {
                if (picker == EXPIRES) {
                    for (choice in listOf<Int?>(24 * 3600, 7 * 86_400, 30 * 86_400, null)) {
                        ARadioRow(
                            title = stringResource(expiresLabel(choice)),
                            selected = expires == choice,
                            onClick = {
                                expires = choice
                                picker = null
                            },
                        )
                    }
                } else {
                    for ((bytes, label) in SIZE_CHOICES) {
                        ARadioRow(
                            title = stringResource(label),
                            selected = maxBytes == bytes,
                            onClick = {
                                maxBytes = bytes
                                picker = null
                            },
                        )
                    }
                }
            }
        }
    }

    if (editingFiles) {
        val bad = filesError
        val numError = if (bad != null) stringResource(bad) else null
        val validCount = filesText.trim().toIntOrNull().let { it != null && it in 1..NO_LIMIT_FILES }
        ADialog(
            title = stringResource(R.string.shared_most_files),
            onDismiss = { editingFiles = false },
            actions = listOf(
                ADialogAction(label = stringResource(R.string.shared_cancel)) { editingFiles = false },
                ADialogAction(
                    label = stringResource(R.string.shared_save),
                    enabled = validCount,
                    onClick = {
                        val typed = filesText.trim()
                        val n = typed.toIntOrNull()
                        if (n == null || n !in 1..NO_LIMIT_FILES) {
                            filesError = R.string.shared_most_files_error
                        } else {
                            maxFiles = n
                            editingFiles = false
                        }
                    },
                ),
            ),
        ) {
            ADialogRows {
                AField(
                    value = filesText,
                    onValueChange = {
                        filesText = it.filter { ch -> ch.isDigit() }
                        filesError = null
                    },
                    label = stringResource(R.string.shared_most_files),
                    hint = stringResource(R.string.shared_most_files_hint),
                    error = numError,
                    kind = AFieldKind.Number,
                    selectAll = true,
                    maxLength = 4,
                )
            }
        }
    }

    if (confirmDiscard) {
        ADialog(
            title = stringResource(R.string.shared_discard_title),
            text = stringResource(R.string.shared_discard_text),
            onDismiss = { confirmDiscard = false },
            actions = listOf(
                ADialogAction(label = stringResource(R.string.shared_keep_editing)) { confirmDiscard = false },
                ADialogAction(
                    label = stringResource(R.string.shared_discard),
                    danger = true,
                    onClick = {
                        confirmDiscard = false
                        router.dismiss()
                    },
                ),
            ),
        )
    }
}

private const val EXPIRES = "expires"
private const val SIZE = "size"

private fun expiresLabel(seconds: Int?): Int = when (seconds) {
    24 * 3600 -> R.string.shared_in_1_day
    7 * 86_400 -> R.string.shared_in_7_days
    30 * 86_400 -> R.string.shared_in_30_days
    else -> R.string.shared_never
}

private fun sizeLabel(bytes: Long?): Int = SIZE_CHOICES.firstOrNull { it.first == bytes }?.second ?: R.string.shared_no_limit
