package io.beebeeb.drive.areas.text

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.beebeeb.drive.R
import io.beebeeb.drive.core.FileID
import io.beebeeb.drive.core.FileKind
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.opening
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.ABtnSize
import io.beebeeb.kit.AChip
import io.beebeeb.kit.AField
import io.beebeeb.kit.AFieldKind
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.ASheet
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.drive.kit.words
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val CHIPS = listOf("txt", "py", "js", "json", "sh", "log", "csv")
private val NON_TEXT = setOf(
    "doc", "docx", "docm", "xls", "xlsx", "xlsm", "ppt", "pptx", "pptm", "pdf",
    "png", "jpg", "jpeg", "gif", "webp", "heic", "bmp", "tif", "tiff",
    "mp3", "wav", "flac", "aac", "m4a", "mp4", "mov", "mkv", "avi", "webm",
    "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "epub", "psd", "ai", "exe", "dmg", "apk", "iso",
)
private val TEXT_EXT = Regex("^[a-z0-9][a-z0-9_+-]*$")

private fun sanitizeExt(raw: String): String =
    raw.lowercase().filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == '+' || it == '.' }.trimStart('.').take(12)

private fun cleanStem(base: String, suffix: String, markdown: Boolean): String {
    var s = base.trim()
    if (markdown) {
        if (s.lowercase().endsWith(".md")) s = s.dropLast(3)
    } else if (suffix.isNotEmpty() && s.lowercase().endsWith("." + suffix.lowercase())) {
        s = s.dropLast(suffix.length + 1)
    }
    return s
}

private fun nameProblem(stem: String): Int? = when {
    stem.isEmpty() -> R.string.text_name_empty
    stem.contains('/') -> R.string.text_name_slash
    stem.any { it.code < 32 || it.code == 127 } -> R.string.text_name_control
    stem.toByteArray(Charsets.UTF_8).size > 255 -> R.string.text_name_long
    else -> null
}

@Composable
private fun ErrorLine(text: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        AIcon(icon = AkIcon.Error, size = 16.dp, tint = Ak.colors.red)
        Spacer(Modifier.width(6.dp))
        Text(text, style = Ak.type.sub, color = Ak.colors.red)
    }
}

@Composable
private fun TypeTile(extension: String, name: String, modifier: Modifier = Modifier, onPick: () -> Unit) {
    val c = Ak.colors
    Column(
        modifier = modifier
            .width(88.dp)
            .clickable(role = Role.Button, onClick = onPick)
            .clearAndSetSemantics {
                contentDescription = name
                role = Role.Button
                onClick(label = name) {
                    onPick()
                    true
                }
            },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier.size(72.dp).background(c.tile, RoundedCornerShape(20.dp)),
        ) {
            AIcon(
                icon = AkIcon.Doc,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp).size(36.dp),
                size = 36.dp,
                tint = c.ink2,
            )
            Text(
                text = extension,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 38.dp),
                style = Ak.type.mono.copy(fontWeight = FontWeight.SemiBold, fontSize = 11.sp, lineHeight = 16.sp),
                color = c.ink,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(name, style = Ak.type.label.copy(fontWeight = FontWeight.Medium), color = c.ink)
    }
}

/**
 * DA-1521 and DA-1522: choosing a type, then naming the file in the same sheet.
 * Markdown is a note; everything else takes any plain-text extension.
 */
@Composable
fun NewFileSheet(folder: FileID?, services: Services, router: Router, onClose: () -> Unit) {
    val c = Ak.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var type by rememberSaveable { mutableStateOf<String?>(null) }
    var base by remember { mutableStateOf("") }
    var suffix by remember { mutableStateOf("txt") }
    var place by remember { mutableStateOf("") }
    var taken by remember { mutableStateOf<String?>(null) }
    var typed by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }

    val markdown = type == "md"
    val stem = cleanStem(base, suffix, markdown)
    val name = if (markdown) "$stem.md" else "$stem.$suffix"
    val problem = nameProblem(stem)
    val extBad = !markdown && suffix.isNotEmpty() && (suffix in NON_TEXT || !TEXT_EXT.matches(suffix))
    val extEmpty = !markdown && suffix.isEmpty()
    val nameProblem = when {
        problem != null -> stringResource(problem)
        taken == name -> stringResource(R.string.text_taken, name)
        else -> null
    }
    val extError = when {
        extEmpty -> stringResource(R.string.text_pick_extension)
        extBad -> stringResource(R.string.text_not_text)
        else -> null
    }
    val errorLine = extError ?: nameProblem.takeIf { typed } ?: failed.takeIf { it.isNotBlank() }
    val ready = !busy && problem == null && !extEmpty && !extBad && failed.isBlank() && taken != name

    fun closeAll() = onClose()

    val submit: () -> Unit = {
        if (ready && type != null) {
            busy = true
            failed = ""
            scope.launch {
                try {
                    val item = services.transfers.newText(name, if (markdown) FileKind.Markdown else FileKind.Text, folder)
                    busy = false
                    closeAll()
                    router.toast(context.getString(R.string.text_created, item.name))
                    val target = opening(item)
                    if (target is Route.Document) {
                        router.push(Route.Document(item.id, edit = true))
                    } else if (target != null) {
                        router.cover(target)
                    }
                } catch (e: Throwable) {
                    busy = false
                    val again = runCatching { services.transfers.freeName(name, folder) }.getOrNull()
                    if (again != null && again != name) {
                        taken = name
                    } else {
                        failed = runCatching { e.words }.getOrNull()?.takeIf { it.isNotBlank() }
                            ?: context.getString(R.string.text_could_not_create)
                    }
                }
            }
        }
    }

    LaunchedEffect(type) {
        val chosen = type ?: return@LaunchedEffect
        val isMd = chosen == "md"
        base = ""
        suffix = if (isMd) "md" else "txt"
        taken = null
        typed = false
        failed = ""
        val wanted = if (isMd) "Untitled note.md" else "Untitled.txt"
        val free = runCatching { services.transfers.freeName(wanted, folder) }.getOrDefault(wanted)
        if (isMd) {
            base = free.removeSuffix(".md")
            suffix = "md"
        } else {
            base = free.removeSuffix(".txt")
            suffix = "txt"
        }
        place = if (folder == null) {
            context.getString(R.string.text_place_files)
        } else {
            runCatching { services.files.item(folder)?.name }.getOrNull() ?: context.getString(R.string.text_place_this_folder)
        }
        delay(80)
        runCatching { focus.requestFocus() }
    }

    LaunchedEffect(type, name, extEmpty, extBad, problem) {
        if (type == null || extEmpty || extBad || problem != null) {
            taken = null
            return@LaunchedEffect
        }
        delay(250)
        val free = runCatching { services.transfers.freeName(name, folder) }.getOrNull()
        taken = if (free != null && free != name) name else null
    }

    ASheet(
        onDismiss = onClose,
        content = {
            BackHandler(enabled = type != null) { type = null }
            if (type == null) {
                Text(
                    text = stringResource(R.string.text_new_file),
                    style = Ak.type.sheet.copy(fontWeight = FontWeight.Bold),
                    color = c.ink,
                )
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AIcon(icon = AkIcon.Lock, size = 16.dp, tint = c.sub)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.text_encrypted_here), style = Ak.type.sub, color = c.sub)
                }
                Spacer(Modifier.height(24.dp))
                Text(
                    text = stringResource(R.string.text_pick_type),
                    style = Ak.type.cap.copy(fontWeight = FontWeight.SemiBold),
                    color = c.sub,
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TypeTile(extension = ".md", name = stringResource(R.string.text_type_markdown)) { type = "md" }
                    TypeTile(extension = ".txt", name = stringResource(R.string.text_type_text)) { type = "txt" }
                }
                Spacer(Modifier.height(24.dp))
                Text(stringResource(R.string.text_office_note), style = Ak.type.sub, color = c.sub)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.text_back)) { type = null },
                        contentAlignment = Alignment.Center,
                    ) {
                        AIcon(icon = AkIcon.Back, size = 20.dp, label = stringResource(R.string.text_back))
                    }
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(if (markdown) R.string.text_new_note else R.string.text_new_text_file),
                        style = Ak.type.sheet.copy(fontWeight = FontWeight.Bold),
                        color = c.ink,
                    )
                }
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AField(
                        value = base,
                        onValueChange = {
                            base = it
                            typed = true
                            failed = ""
                        },
                        label = stringResource(R.string.text_name),
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        imeAction = if (markdown) ImeAction.Done else ImeAction.Next,
                        onImeAction = if (markdown) submit else null,
                        focusRequester = focus,
                        selectAll = true,
                        autofill = false,
                        error = null,
                    )
                    if (!markdown) {
                        AField(
                            value = suffix,
                            onValueChange = {
                                suffix = sanitizeExt(it)
                                typed = true
                                failed = ""
                            },
                            label = stringResource(R.string.text_extension),
                            modifier = Modifier.width(96.dp),
                            kind = AFieldKind.Text,
                            mono = true,
                            singleLine = true,
                            maxLength = 12,
                            imeAction = ImeAction.Done,
                            onImeAction = submit,
                            autofill = false,
                            error = null,
                        )
                    }
                }
                if (errorLine != null) ErrorLine(errorLine)
                if (!markdown) {
                    Spacer(Modifier.height(16.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CHIPS.forEach { suggestion ->
                            val dot = ".$suggestion"
                            val chosen = suffix == suggestion
                            AChip(
                                label = dot,
                                onClick = {
                                    suffix = suggestion
                                    failed = ""
                                },
                                on = chosen,
                                modifier = Modifier.semantics {
                                    contentDescription = context.getString(R.string.text_use_ext, dot)
                                },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(20.dp))
                Text(
                    text = stringResource(if (markdown) R.string.text_goes_into else R.string.text_goes_into_text, place),
                    style = Ak.type.sub,
                    color = c.sub,
                )
            }
        },
        actions = {
            if (type != null) {
                ABtn(
                    label = stringResource(
                        when {
                            busy -> R.string.text_creating
                            markdown -> R.string.text_create_note
                            else -> R.string.text_create_file
                        }
                    ),
                    onClick = submit,
                    modifier = Modifier.fillMaxWidth(),
                    kind = ABtnKind.Main,
                    size = ABtnSize.Large,
                    enabled = ready,
                    busy = busy,
                    full = true,
                )
            }
        },
    )
}
