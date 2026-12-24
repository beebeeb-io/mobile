package io.beebeeb.drive.areas.office

import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.beebeeb.drive.R
import io.beebeeb.drive.areas.text.NewerVersionBanner
import io.beebeeb.drive.areas.text.OlderOfficeScreen
import io.beebeeb.drive.core.FileItem
import io.beebeeb.drive.core.FileVersion
import io.beebeeb.drive.core.PreviewContent
import io.beebeeb.drive.core.Route
import io.beebeeb.drive.core.Router
import io.beebeeb.drive.core.Services
import io.beebeeb.drive.kit.FileActionsSheet
import io.beebeeb.drive.kit.StateButton
import io.beebeeb.drive.kit.StateButtonStyle
import io.beebeeb.drive.kit.unlocking
import io.beebeeb.kit.AScreen
import io.beebeeb.kit.Ak
import io.beebeeb.kit.AkIcon
import io.beebeeb.kit.AkSize
import io.beebeeb.kit.LocalAScreenEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private sealed interface DocxState {
    data object Loading : DocxState
    class Converting(val bytes: ByteArray) : DocxState
    data class Ready(val pages: List<String>) : DocxState
    data object Empty : DocxState
    data object TooLarge : DocxState
    data object Unreadable : DocxState
}

/**
 * Word, to read (DA-1507, DA-1510). The file is decrypted on this phone, converted from its bytes only, cleaned, cut
 * into pages and shown as white paper on the grey ground with no script and no network. Nothing is sent anywhere.
 */
@Composable
fun DocxScreen(
    item: FileItem,
    services: Services,
    router: Router,
    modifier: Modifier = Modifier,
    newer: FileVersion? = null,
    onShowNewer: () -> Unit = {},
    onBack: () -> Unit = { router.dismiss() },
) {
    if (officeViewOf(item) == OfficeView.OldOffice) {
        OlderOfficeScreen(item, services, router, onBack = onBack)
        return
    }
    val c = Ak.colors
    val scope = rememberCoroutineScope()
    var state by remember(item.id) { mutableStateOf<DocxState>(DocxState.Loading) }
    var attempt by remember(item.id) { mutableIntStateOf(0) }
    var askEdit by remember(item.id) { mutableStateOf(false) }
    var askOpen by remember(item.id) { mutableStateOf(false) }
    var actions by remember(item.id) { mutableStateOf(false) }
    val listState = rememberLazyListState()

    LaunchedEffect(item.id, attempt) {
        state = DocxState.Loading
        state = try {
            val content = services.files.unlocking(item.id) { services.preview.open(item.id) }
            val file = (content as? PreviewContent.File)?.file
            val tooLarge = file != null && file.length() > MAX_DOCX_BYTES
            val bytes = if (file == null || tooLarge) null else withContext(Dispatchers.IO) {
                runCatching { file.readBytes() }.getOrNull()
            }
            runCatching { services.preview.close(item.id) }
            when {
                file == null -> DocxState.Unreadable
                tooLarge -> DocxState.TooLarge
                bytes == null -> DocxState.Unreadable
                else -> DocxState.Converting(bytes)
            }
        } catch (ce: CancellationException) {
            runCatching { services.preview.close(item.id) }
            throw ce
        } catch (_: Exception) {
            runCatching { services.preview.close(item.id) }
            DocxState.Unreadable
        }
    }

    val pages = (state as? DocxState.Ready)?.pages
    val page by remember(pages) {
        derivedStateOf {
            val last = ((pages?.size ?: 1) - 1).coerceAtLeast(0)
            listState.firstVisibleItemIndex.coerceIn(0, last)
        }
    }

    AScreen(
        modifier = modifier,
        bar = {
            OfficeBar(
                title = item.name,
                onBack = onBack,
                onEdit = { askEdit = true },
                onShare = { router.present(Route.Share(item.id)) },
                onActions = { actions = true },
            )
        },
        scroll = null,
    ) {
        NewerVersionBanner(version = newer, onShow = onShowNewer)
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when (val s = state) {
                DocxState.Loading -> OfficeSkeleton()
                is DocxState.Converting -> {
                    OfficeSkeleton()
                    DocxConverter(bytes = s.bytes, onDocx = { html ->
                        if (html == null) {
                            state = DocxState.Unreadable
                        } else {
                            scope.launch {
                                val cleaned = withContext(Dispatchers.Default) { DocxHtml.clean(html) }
                                if (DocxHtml.isEmpty(cleaned)) {
                                    state = DocxState.Empty
                                } else {
                                    val laid = withContext(Dispatchers.Default) { DocxHtml.pages(cleaned) }
                                    state = if (laid.isEmpty()) DocxState.Empty else DocxState.Ready(laid)
                                }
                            }
                        }
                    })
                }
                DocxState.Empty -> OfficeMessage(
                    icon = AkIcon.Doc,
                    title = stringResource(R.string.office_empty),
                    text = "",
                )
                DocxState.TooLarge -> OfficeMessage(
                    icon = AkIcon.Warn,
                    title = stringResource(R.string.office_too_large_title),
                    text = stringResource(R.string.office_too_large_text, item.name),
                    actions = { OpenElsewhereButton { askOpen = true } },
                )
                DocxState.Unreadable -> OfficeMessage(
                    icon = AkIcon.Warn,
                    title = stringResource(R.string.office_unreadable_title),
                    text = stringResource(R.string.office_unreadable_text),
                    actions = { OpenElsewhereButton { askOpen = true } },
                )
                is DocxState.Ready -> {
                    val count = s.pages.size
                    Column(Modifier.fillMaxSize()) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.weight(1f).fillMaxWidth().background(c.tile),
                            contentPadding = PaddingValues(top = AkSize.gutter, bottom = 8.dp),
                        ) {
                            itemsIndexed(s.pages, key = { i, _ -> i }) { _, html ->
                                Box(Modifier.fillMaxWidth().padding(horizontal = AkSize.gutter, vertical = 4.dp)) {
                                    OfficeHtmlPaper(html, onGone = { state = DocxState.Unreadable })
                                }
                            }
                        }
                        Text(
                            text = stringResource(R.string.office_docx_page, page + 1, count),
                            modifier = Modifier.fillMaxWidth().background(c.tile)
                                .padding(top = 8.dp, bottom = 8.dp + LocalAScreenEnd.current),
                            style = Ak.type.cap,
                            color = c.ink2,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }

    OfficeReadDialogs(
        item = item,
        services = services,
        router = router,
        askEdit = askEdit,
        askOpen = askOpen,
        onAskEdit = { askEdit = it },
        onAskOpen = { askOpen = it },
    )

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

@Composable
private fun OpenElsewhereButton(onClick: () -> Unit) {
    StateButton(
        title = stringResource(R.string.text_open_another_app),
        style = StateButtonStyle.Amber,
        onClick = onClick,
    )
}

/** One sheet of paper: white, slightly lifted, a WebView showing cleaned HTML with script and network off. */
@Composable
private fun OfficeHtmlPaper(html: String, onGone: () -> Unit, modifier: Modifier = Modifier) {
    val fontScale = LocalDensity.current.fontScale
    val shape = RoundedCornerShape(2.dp)
    val web = remember { arrayOfNulls<WebView>(1) }
    DisposableEffect(Unit) {
        onDispose { web[0]?.destroy() }
    }
    Box(
        modifier.fillMaxWidth()
            .shadow(6.dp, shape, clip = false, ambientColor = Color(0x1A000000), spotColor = Color(0x1A000000))
            .background(Color.White, shape),
    ) {
        AndroidView(
            modifier = Modifier.fillMaxWidth().clipToBounds(),
            factory = { ctx -> officeDisplayView(ctx, onGone).also { web[0] = it } },
            update = { view ->
                view.settings.textZoom = (100 * fontScale).roundToInt().coerceIn(100, 300)
                if (view.tag != html) {
                    view.tag = html
                    view.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
                }
            },
        )
    }
}

/** The display WebView: no script, no network, no file access, no bridge; pinch zoom and long-press selection on. */
private fun officeDisplayView(context: android.content.Context, onGone: () -> Unit): WebView = WebView(context).apply {
    settings.javaScriptEnabled = false
    settings.domStorageEnabled = false
    settings.databaseEnabled = false
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    @Suppress("DEPRECATION") settings.allowFileAccessFromFileURLs = false
    @Suppress("DEPRECATION") settings.allowUniversalAccessFromFileURLs = false
    settings.blockNetworkLoads = true
    settings.cacheMode = WebSettings.LOAD_NO_CACHE
    settings.setSupportZoom(true)
    settings.builtInZoomControls = true
    settings.displayZoomControls = false
    settings.useWideViewPort = true
    settings.loadWithOverviewMode = true
    settings.setSupportMultipleWindows(false)
    settings.javaScriptCanOpenWindowsAutomatically = false
    settings.mediaPlaybackRequiresUserGesture = true
    setBackgroundColor(android.graphics.Color.WHITE)
    isNestedScrollingEnabled = true
    isVerticalScrollBarEnabled = false
    isHorizontalScrollBarEnabled = false
    overScrollMode = WebView.OVER_SCROLL_NEVER
    webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? =
            officeBlocked(request)
        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            onGone()
            view?.destroy()
            return true
        }
    }
}
