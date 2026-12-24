package io.beebeeb.drive.areas.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.BuildConfig
import io.beebeeb.drive.R
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.kit.ABar
import io.beebeeb.kit.AGroup
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.ARow
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.rememberCopier
import io.beebeeb.kit.rememberSnackState
import kotlinx.coroutines.launch

private const val CORE_URL = "https://github.com/beebeeb-io/core"
private const val AUDITS_URL = "https://beebeeb.io/security"
private const val SITE_URL = "https://beebeeb.io"

/** One open-source part, with the licence it states. */
private data class LicencePart(val name: String, val licence: String)

private val LICENCE_GROUPS: List<Pair<String, List<LicencePart>>> = listOf(
    "App" to listOf(
        LicencePart("Jetpack Compose", "Apache 2.0"),
        LicencePart("Jetpack Glance", "Apache 2.0"),
        LicencePart("Kotlin", "Apache 2.0"),
        LicencePart("OkHttp", "Apache 2.0"),
        LicencePart("ZXing", "Apache 2.0"),
    ),
    "Encryption core" to listOf(
        LicencePart("aes-gcm", "Apache 2.0 or MIT"),
        LicencePart("argon2", "MIT or Apache 2.0"),
        LicencePart("bip39", "CC0 1.0"),
        LicencePart("curve25519-dalek", "BSD 3-Clause"),
        LicencePart("opaque-ke", "Apache 2.0 or MIT"),
        LicencePart("rusqlite", "MIT"),
        LicencePart("UniFFI", "MPL 2.0"),
        LicencePart("x25519-dalek", "BSD 3-Clause"),
    ),
    "Fonts" to listOf(
        LicencePart("Inter", "OFL 1.1"),
        LicencePart("JetBrains Mono", "OFL 1.1"),
    ),
)

/** DA-0751: About Beebeeb, with the open-source licences (DA-0751b) and one licence text behind a row. */
@Composable
fun AboutScreen(services: Services, router: Router) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snack = rememberSnackState()
    val copier = rememberCopier()
    val core by services.system.coreVersion.collectAsState()
    var licences by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf<LicencePart?>(null) }

    val version = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
    val coreText = core ?: "--"
    val copiedMsg = stringResource(R.string.about_copied)
    val versionTitle = stringResource(R.string.about_version)
    val coreTitle = stringResource(R.string.about_core)
    val openFailed = stringResource(R.string.about_open_failed)

    fun copyForReport(title: String, text: String) {
        copier(title, text, false)
        if (Build.VERSION.SDK_INT < 33) {
            scope.launch { snack.show(copiedMsg) }
        }
    }

    fun openUrl(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            router.toast(openFailed)
        }
    }

    val part = opened
    BackHandler(enabled = part != null || licences) {
        if (part != null) opened = null else licences = false
    }

    if (part != null) {
        val body = remember(part) { licenceBody(context, part) }
        AScreen(
            modifier = Modifier.fillMaxSize(),
            bar = { ABar(title = part.name, onBack = { opened = null }) },
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 16.dp)) {
                Text(part.licence, style = Ak.type.head, color = Ak.colors.ink)
                Spacer(Modifier.height(12.dp))
                SelectionContainer {
                    Text(body, style = Ak.type.body, color = Ak.colors.ink2)
                }
            }
        }
    } else if (licences) {
        AScreen(
            modifier = Modifier.fillMaxSize(),
            bar = { ABar(title = stringResource(R.string.licences_title), onBack = { licences = false }) },
        ) {
            LICENCE_GROUPS.forEachIndexed { index, (group, parts) ->
                AGroup(title = licenceGroupTitle(group), first = index == 0) {
                    parts.forEach { item ->
                        item {
                            ARow(
                                title = item.name,
                                sub = item.licence,
                                onClick = { opened = item },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    } else {
        AScreen(
            modifier = Modifier.fillMaxSize(),
            bar = { ABar(title = stringResource(R.string.about_title), onBack = { router.dismiss() }) },
            snackbar = snack,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Image(
                    painter = painterResource(R.drawable.app_mark),
                    contentDescription = null,
                    modifier = Modifier.size(64.dp),
                )
                Text(
                    text = stringResource(R.string.about_app),
                    modifier = Modifier.padding(top = 12.dp).semantics { heading() },
                    style = Ak.type.large,
                    color = Ak.colors.ink,
                )
                Text(
                    text = stringResource(R.string.about_sub),
                    style = Ak.type.sub,
                    color = Ak.colors.sub,
                )
            }
            AGroup(footer = stringResource(R.string.about_copy_footer)) {
                item {
                    ARow(
                        title = versionTitle,
                        sub = version,
                        onLongClick = { copyForReport(versionTitle, version) },
                    )
                }
                item {
                    ARow(
                        title = coreTitle,
                        sub = coreText,
                        onLongClick = { copyForReport(coreTitle, coreText) },
                    )
                }
            }
            AGroup(title = stringResource(R.string.about_open_source)) {
                item {
                    ARow(
                        title = stringResource(R.string.about_core_github),
                        external = true,
                        onClick = { openUrl(CORE_URL) },
                    )
                }
                item {
                    ARow(
                        title = stringResource(R.string.about_licences),
                        onClick = { licences = true },
                    )
                }
            }
            AGroup(title = stringResource(R.string.about_more)) {
                item {
                    ARow(
                        title = stringResource(R.string.about_audits),
                        external = true,
                        onClick = { openUrl(AUDITS_URL) },
                    )
                }
                item {
                    ARow(
                        title = stringResource(R.string.about_site),
                        external = true,
                        onClick = { openUrl(SITE_URL) },
                    )
                }
            }
            Text(
                text = stringResource(R.string.about_company),
                modifier = Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 24.dp),
                style = Ak.type.label.copy(fontWeight = FontWeight.Normal),
                color = Ak.colors.sub,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun licenceGroupTitle(group: String): String = when (group) {
    "App" -> stringResource(R.string.licences_group_app)
    "Encryption core" -> stringResource(R.string.about_core)
    else -> stringResource(R.string.licences_group_fonts)
}

/**
 * The full text of one part's licence. The build puts one file per part in `assets/licences/<slug>.txt`;
 * until that file is there the licence name is shown.
 */
private fun licenceBody(context: Context, part: LicencePart): String {
    val slug = part.name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
    val asset = runCatching {
        context.assets.open("licences/$slug.txt").bufferedReader().use { it.readText() }
    }.getOrNull()
    return asset?.takeIf { it.isNotBlank() } ?: part.licence
}
