package io.beebeeb.drive.areas.office

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume

internal const val MAX_DOCX_BYTES = 20L * 1024 * 1024
private const val MAX_UNPACKED = 200L * 1024L * 1024L
private const val CONVERT_TIMEOUT_MS = 30_000L
private const val POLL_MS = 100L

/** Nothing a page asks for ever leaves the phone: only inline data is let through. */
internal fun officeBlocked(request: WebResourceRequest?): WebResourceResponse? {
    val scheme = request?.url?.scheme?.lowercase().orEmpty()
    if (scheme == "data") return null
    return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
}

/**
 * The page's one call out: the document's bytes, base64. It can do nothing else, and it is removed as soon as the
 * conversion is done.
 */
internal class DocxBytesBridge(private val bytes: ByteArray) {
    @JavascriptInterface
    fun bytes(): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
}

/**
 * Runs mammoth over the document's bytes inside an invisible WebView that has the network off, no file access and no
 * bridge but [DocxBytesBridge.bytes]. The HTML it makes comes back through the title-less poll, left window object;
 * it is cleaned before anything is shown.
 */
@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
internal fun DocxConverter(bytes: ByteArray, onDocx: (String?) -> Unit) {
    val context = LocalContext.current
    val page = remember(bytes) { if (unpackedTooLarge(bytes)) null else converterPage(context) }
    val bridge = remember(bytes) { DocxBytesBridge(bytes) }
    var web by remember(bytes) { mutableStateOf<WebView?>(null) }
    val tell by rememberUpdatedState(onDocx)

    AndroidView(
        modifier = Modifier.size(1.dp),
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = false
                settings.databaseEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                @Suppress("DEPRECATION") settings.allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION") settings.allowUniversalAccessFromFileURLs = false
                settings.blockNetworkLoads = true
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                settings.setSupportZoom(false)
                settings.builtInZoomControls = false
                settings.setSupportMultipleWindows(false)
                settings.javaScriptCanOpenWindowsAutomatically = false
                settings.mediaPlaybackRequiresUserGesture = true
                layoutParams = ViewGroup.LayoutParams(1, 1)
                addJavascriptInterface(bridge, "DocxBridge")
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? =
                        officeBlocked(request)
                    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                        tell(null)
                        web = null
                        view?.destroy()
                        return true
                    }
                }
                if (page != null) loadDataWithBaseURL(null, page, "text/html", "utf-8", null)
            }.also { web = it }
        },
    )

    LaunchedEffect(web, page) {
        val view = web ?: return@LaunchedEffect
        if (page == null) {
            tell(null)
            return@LaunchedEffect
        }
        val result = withTimeoutOrNull(CONVERT_TIMEOUT_MS) { awaitDocx(view) }
        tell(result)
    }

    DisposableEffect(web) {
        val view = web
        onDispose {
            if (view != null) {
                view.removeJavascriptInterface("DocxBridge")
                view.stopLoading()
                view.destroy()
            }
        }
    }
}

/** True when the archive unpacks to more than 200 MB; a zip's declared sizes are not trusted. */
private fun unpackedTooLarge(bytes: ByteArray): Boolean = runCatching {
    var total = 0L
    val buffer = ByteArray(64 * 1024)
    ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
        while (total <= MAX_UNPACKED && zip.nextEntry != null) {
            while (true) {
                val n = zip.read(buffer)
                if (n < 0) break
                total += n
                if (total > MAX_UNPACKED) break
            }
        }
    }
    total > MAX_UNPACKED
}.getOrDefault(false)

private fun converterPage(context: Context): String? = runCatching {
    val mammoth = context.assets.open("office/mammoth.browser.min.js").bufferedReader().use { it.readText() }
    val driver = context.assets.open("office/docx-convert.js").bufferedReader().use { it.readText() }
    buildString {
        append("<!doctype html><html><head><meta charset=\"utf-8\"></head><body><script>")
        append(inlineScript(mammoth))
        append("</script><script>")
        append(inlineScript(driver))
        append("</script></body></html>")
    }
}.getOrNull()

private fun inlineScript(js: String): String = js.replace("</script", "<\\/script", ignoreCase = true)

private const val MAX_HTML_CHARS = 24_000_000
private const val CHUNK = 250_000

private suspend fun awaitDocx(view: WebView): String? {
    while (true) {
        delay(POLL_MS)
        val statusRaw = view.evaluateJs(
            "JSON.stringify({k: window.__officeKind || '', n: window.__officeKind === 'ok' ? String(window.__officeResult || '').length : 0})"
        ) ?: continue
        val status = runCatching { JSONObject(statusRaw) }.getOrNull()
            ?: unwrapJsonString(statusRaw)?.let { s -> runCatching { JSONObject(s) }.getOrNull() }
            ?: continue
        when (status.optString("k")) {
            "ok", "err" -> return readDocx(view, status)
            else -> continue
        }
    }
}

private suspend fun readDocx(view: WebView, status: JSONObject): String? {
    return when (status.optString("k")) {
        "ok" -> {
            val length = status.optInt("n", 0)
            if (length < 0 || length > MAX_HTML_CHARS) return null
            val out = StringBuilder(length)
            var at = 0
            while (at < length) {
                val end = minOf(at + CHUNK, length)
                val partRaw = view.evaluateJs("window.__officeResult.substring($at, $end)") ?: return null
                val part = unwrapJsonString(partRaw) ?: return null
                out.append(part)
                at = end
            }
            out.toString()
        }
        "err" -> null
        else -> null
    }
}

private fun unwrapJsonString(raw: String): String? =
    runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()

private suspend fun WebView.evaluateJs(script: String): String? = suspendCancellableCoroutine { cont ->
    evaluateJavascript(script) { value -> if (cont.isActive) cont.resume(value) }
}
