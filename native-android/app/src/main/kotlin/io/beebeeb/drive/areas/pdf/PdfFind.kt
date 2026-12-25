package io.beebeeb.drive.areas.pdf

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.kit.AIcon
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Finding a word in the open PDF (DA-1506). [hits] is every match in the file, page by page; [at] is the one the
 * arrows stand on. The count follows what is typed; capitals make no difference.
 */
@Stable
class PdfFindState internal constructor(
    private val engine: PdfEngine,
    private val scope: CoroutineScope,
) {
    var active by mutableStateOf(false)
        private set
    var query by mutableStateOf("")
        private set
    var hits by mutableStateOf<List<PdfHit>>(emptyList())
        private set
    var at by mutableIntStateOf(1)
        private set

    private var job: Job? = null

    val of: Int get() = hits.size

    /** The match the arrows stand on, null when there is none. */
    val current: PdfHit? get() = if (hits.isEmpty()) null else hits[(at - 1).coerceIn(0, hits.lastIndex)]

    fun start() {
        job?.cancel()
        active = true
        query = ""
        hits = emptyList()
        at = 1
    }

    fun close() {
        job?.cancel()
        active = false
        query = ""
        hits = emptyList()
        at = 1
    }

    fun onValueChange(value: String) {
        query = value
        at = 1
        job?.cancel()
        if (value.isEmpty()) {
            hits = emptyList()
            return
        }
        job = scope.launch {
            val found = try {
                engine.search(value)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                emptyList()
            }
            if (query == value) {
                hits = found
                at = 1
            }
        }
    }

    /** The next match; after the last comes the first. */
    fun next() {
        if (hits.isNotEmpty()) at = if (at >= hits.size) 1 else at + 1
    }

    /** The match before this one; before the first comes the last. */
    fun previous() {
        if (hits.isNotEmpty()) at = if (at <= 1) hits.size else at - 1
    }
}

/** The field under the bar (DA-1506): the typed word, its count, up, down and the x that ends finding. */
@Composable
fun PdfFindBar(find: PdfFindState, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val c = Ak.colors
    val focus = remember { FocusRequester() }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val preview = LocalInspectionMode.current
    LaunchedEffect(Unit) {
        if (!preview) runCatching { focus.requestFocus() }
    }
    val countText = if (find.of > 0) {
        stringResource(R.string.pdf_found, find.at.coerceIn(1, find.of), find.of)
    } else {
        stringResource(R.string.pdf_no_results)
    }
    Row(
        modifier = modifier.fillMaxWidth().background(c.surface).padding(start = AkSize.gutter, top = 4.dp, end = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = find.query,
            onValueChange = find::onValueChange,
            modifier = Modifier.weight(1f).heightIn(min = 40.dp).focusRequester(focus),
            singleLine = true,
            textStyle = Ak.type.body.copy(color = c.ink),
            cursorBrush = SolidColor(c.ink),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                find.next()
                keyboard?.show()
            }),
            decorationBox = { inner ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .background(c.tile, RoundedCornerShape(20.dp))
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.CenterStart,
                ) { inner() }
            },
        )
        Text(
            text = countText,
            modifier = Modifier.padding(start = 12.dp, end = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = Ak.type.cap,
            color = c.ink2,
            maxLines = 1,
        )
        FindIconButton(AkIcon.ChevronUp, stringResource(R.string.pdf_previous), enabled = find.of > 0) { find.previous() }
        FindIconButton(AkIcon.ChevronDown, stringResource(R.string.pdf_next), enabled = find.of > 0) { find.next() }
        FindIconButton(AkIcon.Close, stringResource(R.string.pdf_close_search), enabled = true) { onClose() }
    }
}

@Composable
private fun FindIconButton(icon: AkIcon, label: String, enabled: Boolean, onClick: () -> Unit) {
    val c = Ak.colors
    Box(
        modifier = Modifier
            .size(AkSize.touch)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        AIcon(icon, size = AkSize.icon, tint = if (enabled) c.ink else c.ink3)
    }
}
