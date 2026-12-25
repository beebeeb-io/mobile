package io.beebeeb.drive.areas.pdf

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.beebeeb.drive.DriveApp
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.text.NewerVersionBanner
import io.beebeeb.drive.areas.viewer.mimeOf
import io.beebeeb.drive.areas.viewer.openWith
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileVersion
import io.beebeeb.drive.core.PreviewContent
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.FileActionsSheet
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.StatePage
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.kit.ABar
import io.beebeeb.kit.ABarAction
import io.beebeeb.kit.ADialog
import io.beebeeb.kit.ADialogAction
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.ASkeleton
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.AkType
import io.beebeeb.kit.LocalAScreenEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private sealed interface PdfState {
    data object Loading : PdfState
    data object Unreadable : PdfState
    data object Locked : PdfState
    data object NoPassword : PdfState
    class Ready(val engine: PdfEngine, val sizes: List<PdfPageSize>) : PdfState
}

/**
 * The PDF reader (DA-0408, DA-1505, DA-1506): the document's own page under the bar, pages on a grey ground, a row
 * of thumbnails, finding a word, its own password, and links that ask first.
 *
 * The file is decrypted into the app's own cache and opened as a descriptor. The password typed for a locked PDF
 * is used once and kept nowhere.
 */
@Composable
fun PdfScreen(
    item: FileItem,
    services: Services,
    router: Router,
    modifier: Modifier = Modifier,
    newer: FileVersion? = null,
    onShowNewer: () -> Unit = {},
    onBack: () -> Unit = { router.dismiss() },
) {
    val c = Ak.colors
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val density = LocalDensity.current

    var state by remember(item.id) { mutableStateOf<PdfState>(PdfState.Loading) }
    var attempt by remember(item.id) { mutableIntStateOf(0) }
    var passwordForOpen by remember(item.id) { mutableStateOf<String?>(null) }
    var typed by remember(item.id) { mutableStateOf("") }
    var asking by remember(item.id) { mutableStateOf(false) }
    var wrong by remember(item.id) { mutableStateOf(false) }
    var pendingLink by remember(item.id) { mutableStateOf<String?>(null) }
    var zoom by remember(item.id) { mutableFloatStateOf(PDF_MIN_ZOOM) }
    var page by remember(item.id) { mutableIntStateOf(0) }
    var actions by remember(item.id) { mutableStateOf(false) }

    LaunchedEffect(item.id, attempt) {
        state = PdfState.Loading
        val opened = try {
            val content = services.files.unlocking(item.id) { services.preview.open(item.id) }
            val file = (content as? PreviewContent.File)?.file
            if (file == null) PdfOpen.Unreadable else PdfEngine.open(file, passwordForOpen)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            PdfOpen.Unreadable
        }
        passwordForOpen = null
        state = when (opened) {
            is PdfOpen.Ready -> PdfState.Ready(opened.engine, opened.engine.sizes())
            PdfOpen.NeedsPassword -> {
                asking = true
                wrong = false
                PdfState.Locked
            }
            PdfOpen.WrongPassword -> {
                asking = true
                wrong = true
                PdfState.Locked
            }
            PdfOpen.NoPasswordSupport -> PdfState.NoPassword
            PdfOpen.Unreadable -> PdfState.Unreadable
        }
    }
    DisposableEffect(item.id) {
        onDispose { runCatching { services.preview.close(item.id) } }
    }

    val ready = state as? PdfState.Ready
    val engine = ready?.engine
    val findState = remember(engine) { engine?.let { PdfFindState(it, scope) } }
    val findOpen = findState?.active == true
    val imeHeight = WindowInsets.ime.getBottom(density)
    val extraBottom = if (findOpen) imeHeight.coerceAtLeast(0) else 0

    BackHandler(enabled = findOpen) {
        focus.clearFocus()
        findState?.close()
    }

    fun startFind() {
        val f = findState ?: return
        scope.launch {
            val has = try {
                engine?.hasText() == true
            } catch (_: Exception) {
                false
            }
            if (!has) {
                router.toast(context.getString(R.string.pdf_no_text))
            } else {
                f.start()
            }
        }
    }

    AScreen(
        modifier = modifier,
        bar = {
            ABar(
                title = item.name,
                onBack = onBack,
                actions = listOfNotNull(
                    if (PdfCapability.rich) {
                        ABarAction(AkIcon.Search, label = stringResource(R.string.pdf_find), on = findOpen) { startFind() }
                    } else {
                        null
                    },
                    ABarAction(AkIcon.Share, label = stringResource(R.string.pdf_share)) {
                        router.present(Route.Share(listOf(item.id)))
                    },
                    ABarAction(AkIcon.More, label = stringResource(R.string.pdf_more)) {
                        actions = true
                    },
                ),
            )
        },
        scroll = null,
    ) {
        Column(Modifier.fillMaxSize().background(c.tile)) {
            NewerVersionBanner(version = newer, onShow = onShowNewer)
            if (findOpen && findState != null) {
                PdfFindBar(
                    find = findState,
                    onClose = {
                        focus.clearFocus()
                        findState.close()
                    },
                )
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (val current = state) {
                    PdfState.Loading -> Box(
                        Modifier.fillMaxSize().background(c.tile).padding(AkSize.gutter),
                    ) {
                        ASkeleton(rows = 6, modifier = Modifier.fillMaxSize())
                    }
                    PdfState.Unreadable -> StatePage(
                        icon = AkIcon.Doc,
                        title = stringResource(R.string.pdf_unreadable_title),
                        text = stringResource(R.string.pdf_unreadable_text),
                        actions = {
                            StateButton(
                                title = stringResource(R.string.kit_try_again),
                                style = StateButtonStyle.Amber,
                                onClick = { attempt += 1 },
                            )
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    PdfState.Locked -> StatePage(
                        icon = AkIcon.Lock,
                        title = stringResource(R.string.pdf_password_title),
                        text = stringResource(R.string.pdf_password_text),
                        actions = {
                            StateButton(
                                title = stringResource(R.string.pdf_enter_password),
                                style = StateButtonStyle.Amber,
                                onClick = { asking = true },
                            )
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    PdfState.NoPassword -> StatePage(
                        icon = AkIcon.Lock,
                        title = stringResource(R.string.pdf_password_title),
                        text = stringResource(R.string.pdf_password_open_other),
                        actions = {
                            StateButton(
                                title = stringResource(R.string.viewer_open_other),
                                style = StateButtonStyle.Amber,
                                onClick = {
                                    scope.launch {
                                        val file = runCatching {
                                            services.files.exportCopy(listOf(item.id), zip = false).firstOrNull()
                                        }.getOrNull()
                                        if (file == null || !openWith(context, file, mimeOf(item.name))) {
                                            router.toast(context.getString(R.string.viewer_could_not_open_other))
                                        }
                                    }
                                },
                            )
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    is PdfState.Ready -> ReadyPages(
                        current = current,
                        find = findState,
                        zoom = zoom,
                        page = page,
                        extraBottom = extraBottom,
                        onPage = { page = it },
                        onZoomBy = { factor -> zoom = (zoom * factor).coerceIn(PDF_MIN_ZOOM, PDF_MAX_ZOOM) },
                        onZoomTo = { z -> zoom = z.coerceIn(PDF_MIN_ZOOM, PDF_MAX_ZOOM) },
                        onLink = { pendingLink = it },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }

    if (state is PdfState.Locked && asking) {
        PasswordDialog(
            wrong = wrong,
            value = typed,
            onValue = {
                typed = it
                if (wrong) wrong = false
            },
            onCancel = {
                typed = ""
                asking = false
            },
            onOpen = {
                val given = typed
                typed = ""
                asking = false
                wrong = false
                passwordForOpen = given
                attempt += 1
            },
        )
    }

    val link = pendingLink
    if (link != null) {
        ADialog(
            title = stringResource(R.string.pdf_link_title),
            onDismiss = { pendingLink = null },
            actions = listOf(
                ADialogAction(label = stringResource(R.string.pdf_cancel), onClick = { pendingLink = null }),
                ADialogAction(label = stringResource(R.string.pdf_open_browser), onClick = {
                    pendingLink = null
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
                    } catch (_: ActivityNotFoundException) {
                        router.toast(context.getString(R.string.pdf_no_browser))
                    }
                }),
            ),
            text = link,
        )
    }

    if (actions) {
        FileActionsSheet(
            item = item,
            services = services,
            router = router,
            onDismiss = { actions = false },
            scope = scope,
            onOpen = {},
        )
    }
}

/** The pages, the page label and the thumbnail row of an open PDF. */
@Composable
private fun ReadyPages(
    current: PdfState.Ready,
    find: PdfFindState?,
    zoom: Float,
    page: Int,
    extraBottom: Int,
    onPage: (Int) -> Unit,
    onZoomBy: (Float) -> Unit,
    onZoomTo: (Float) -> Unit,
    onLink: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Ak.colors
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val cache = remember(current.engine) { PdfCache(current.engine, max = 5) }
    val listState = rememberLazyListState()
    DisposableEffect(current.engine) {
        onDispose { (context.applicationContext as DriveApp).scope.launch { current.engine.release() } }
    }
    val count = current.sizes.size
    Column(modifier) {
        PdfPageList(
            engine = current.engine,
            cache = cache,
            sizes = current.sizes,
            page = page,
            zoom = zoom,
            find = find?.takeIf { it.active },
            extraBottom = extraBottom,
            onPage = onPage,
            onZoomBy = onZoomBy,
            onZoomTo = onZoomTo,
            onLink = onLink,
            modifier = Modifier.weight(1f),
            listState = listState,
        )
        Text(
            text = stringResource(R.string.pdf_page, (page + 1).coerceIn(1, count.coerceAtLeast(1)), count),
            modifier = Modifier.fillMaxWidth().background(c.tile).padding(vertical = 8.dp),
            style = Ak.type.cap,
            color = c.ink2,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
        PdfThumbs(
            engine = current.engine,
            cache = cache,
            sizes = current.sizes,
            page = page,
            onPage = { target ->
                onPage(target)
                scope.launch { listState.animateScrollToItem(target) }
            },
        )
        Spacer(Modifier.fillMaxWidth().height(LocalAScreenEnd.current).background(if (count < 2) c.tile else c.surface))
    }
}

