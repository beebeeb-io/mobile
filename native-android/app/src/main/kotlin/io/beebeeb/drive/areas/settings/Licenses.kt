package io.beebeeb.drive.areas.settings

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.R
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABtn
import io.beebeeb.kit.ABtnKind
import io.beebeeb.kit.AEmpty
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.LocalAScreenEnd
import org.json.JSONObject

/** One open-source part, with what its makers state. */
private data class LicencePart(
    val name: String,
    val version: String,
    val licence: String,
    val copyright: String,
    val text: String,
)

/** One group of parts: App, Encryption core or Fonts. */
private data class LicenceGroup(val id: String, val parts: List<LicencePart>)

/** DA-0751b: the open-source licences, and one part's full licence text behind a row. */
@Composable
fun LicensesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val groups = remember { loadLicences(context) }
    var opened by remember { mutableStateOf<LicencePart?>(null) }
    val part = opened

    if (part != null) {
        BackHandler { opened = null }
        LicenceTextScreen(part, onBack = { opened = null })
    } else {
        BackHandler { onBack() }
        LicenceListScreen(groups, onBack = onBack, onOpen = { opened = it })
    }
}

@Composable
private fun LicenceListScreen(
    groups: List<LicenceGroup>?,
    onBack: () -> Unit,
    onOpen: (LicencePart) -> Unit,
) {
    AScreen(
        modifier = Modifier.fillMaxSize(),
        bar = { ABar(title = stringResource(R.string.licences_title), onBack = onBack) },
        scroll = null,
    ) {
        when {
            groups == null -> {
                AEmpty(
                    icon = AkIcon.Warn,
                    title = stringResource(R.string.licences_unavailable),
                    modifier = Modifier.padding(top = 48.dp),
                    action = {
                        AEmptyBack(onBack = onBack)
                    },
                )
            }
            groups.all { it.parts.isEmpty() } -> {
                AEmpty(
                    icon = AkIcon.Warn,
                    title = stringResource(R.string.licences_empty),
                    modifier = Modifier.padding(top = 48.dp),
                    action = {
                        AEmptyBack(onBack = onBack)
                    },
                )
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = LocalAScreenEnd.current),
                ) {
                    groups.forEachIndexed { index, group ->
                        if (group.parts.isNotEmpty()) {
                            item(key = "group-${group.id}") {
                                AGroup(title = groupTitle(group.id), first = index == 0) {
                                    group.parts.forEach { item ->
                                        item {
                                            ARow(
                                                title = item.name,
                                                sub = item.licence,
                                                wrap = true,
                                                onClick = { onOpen(item) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AEmptyBack(onBack: () -> Unit) {
    ABtn(
        label = stringResource(R.string.licences_back),
        onClick = onBack,
        kind = ABtnKind.Tonal,
    )
}

@Composable
private fun LicenceTextScreen(part: LicencePart, onBack: () -> Unit) {
    val context = LocalContext.current
    val body = remember(part) { loadText(context, part) }

    AScreen(
        modifier = Modifier.fillMaxSize(),
        bar = { ABar(title = part.name, onBack = onBack) },
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 16.dp)) {
            if (part.version.isNotBlank()) {
                Text(part.version, style = Ak.type.head, color = Ak.colors.ink)
                Spacer(Modifier.height(4.dp))
            }
            if (part.copyright.isNotBlank()) {
                Text(part.copyright, style = Ak.type.sub, color = Ak.colors.sub)
                Spacer(Modifier.height(12.dp))
            }
            SelectionContainer {
                Text(body, style = Ak.type.body, color = Ak.colors.ink2)
            }
        }
    }
}

@Composable
private fun groupTitle(id: String): String = when (id) {
    "app" -> stringResource(R.string.licences_group_app)
    "core" -> stringResource(R.string.about_core)
    "fonts" -> stringResource(R.string.licences_group_fonts)
    else -> id
}

/** Reads the build's list in `assets/licenses.json`. Returns null when the file cannot be read. */
private fun loadLicences(context: Context): List<LicenceGroup>? = runCatching {
    val json = context.assets.open("licenses.json").bufferedReader().use { it.readText() }
    val array = JSONObject(json).getJSONArray("groups")
    buildList {
        for (i in 0 until array.length()) {
            val group = array.getJSONObject(i)
            val parts = group.getJSONArray("parts")
            add(
                LicenceGroup(
                    id = group.getString("id"),
                    parts = buildList {
                        for (j in 0 until parts.length()) {
                            val part = parts.getJSONObject(j)
                            add(
                                LicencePart(
                                    name = part.getString("name"),
                                    version = part.optString("version"),
                                    licence = part.getString("license"),
                                    copyright = part.optString("copyright"),
                                    text = part.getString("text"),
                                )
                            )
                        }
                    },
                )
            )
        }
    }
}.getOrNull()

/** The part's full licence text from the app's assets. */
private fun loadText(context: Context, part: LicencePart): String {
    if (part.text.isBlank()) return part.licence
    return runCatching {
        context.assets.open(part.text).bufferedReader().use { it.readText() }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: part.licence
}
