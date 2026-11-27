package com.ikohub.claude.viz

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream

/**
 * A sandboxed WebView for one visual page. Walls (each enough on its own for "no network"):
 * - `shouldInterceptRequest` answers EVERY request: the page itself and allowlisted bundled libs from assets,
 *   403 with an empty body for everything else (never null, so nothing reaches the network stack);
 * - `blockNetworkLoads`, CSP (`connect-src/frame-src/... 'none'`) as response header + first `<meta>`, plus
 *   `sandbox allow-scripts` (opaque origin) on model pages, and the lockdown script before any model markup;
 * - navigation: `shouldOverrideUrlLoading` refuses everything (the app's own `loadUrl` doesn't pass through it);
 *   no multiple windows / popups, no permission grants, no file chooser, no JS dialogs, downloads ignored.
 * No `addJavascriptInterface`; the app only reads `window.__viz` back through `evaluateJavascript`.
 * Storage: DOM storage off, file/content access off, cookies refused for this view, cache LOAD_NO_CACHE.
 * Renderer gone (runaway page crashed it, or the system killed the shared renderer): the client claims the event
 * (otherwise Android kills the whole app), detaches and destroys that WebView, and calls `onGone` so the card shows
 * the code fallback with [RENDERER_GONE].
 */
internal class VizPage(val html: String, val libs: Set<String>, val sandboxed: Boolean) {
    val hash: String = VizPolicy.fnv(html)
    val url: String = VizPolicy.pageUrl(hash)
}

@SuppressLint("SetJavaScriptEnabled")
internal fun sandboxedWebView(
    context: Context,
    page: VizPage,
    background: Int,
    interactive: Boolean,
    onGone: () -> Unit = {},
): WebView {
    val web = WebView(context)
    web.setBackgroundColor(background)
    web.isVerticalScrollBarEnabled = interactive
    web.isHorizontalScrollBarEnabled = false
    if (!interactive) {
        web.isFocusable = false
        web.isFocusableInTouchMode = false
        web.overScrollMode = View.OVER_SCROLL_NEVER
    }
    web.settings.apply {
        javaScriptEnabled = true
        javaScriptCanOpenWindowsAutomatically = false
        setSupportMultipleWindows(false)
        allowFileAccess = false
        allowContentAccess = false
        domStorageEnabled = false
        @Suppress("DEPRECATION")
        databaseEnabled = false
        setGeolocationEnabled(false)
        blockNetworkLoads = true
        cacheMode = WebSettings.LOAD_NO_CACHE
        mediaPlaybackRequiresUserGesture = true
        safeBrowsingEnabled = false // only our fake host is ever loaded; no lookups leave the phone
        setSupportZoom(interactive)
        builtInZoomControls = interactive
        displayZoomControls = false
        loadsImagesAutomatically = true
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
    }
    android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)
    web.setDownloadListener { _, _, _, _, _ -> }
    web.webViewClient = VizClient(context, page, onGone)
    web.webChromeClient = VizChrome
    return web
}

/** Note shown over the code fallback when a visual's renderer process went away. */
internal const val RENDERER_GONE = "renderer stopped"

/** Marks a WebView whose renderer is gone: it is destroyed and must not be touched again. */
private const val GONE_TAG = "viz-renderer-gone"

internal fun isGone(view: WebView): Boolean = view.tag == GONE_TAG

/** Releases a WebView unless its renderer already went away (then it is destroyed already). */
internal fun releaseWebView(view: WebView) {
    if (isGone(view)) return
    view.stopLoading()
    view.destroy()
}

private class VizClient(context: Context, private val page: VizPage, private val onGone: () -> Unit) : WebViewClient() {
    private val assets = context.applicationContext.assets

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        if (isGone(view)) return true
        view.tag = GONE_TAG
        runCatching { (view.parent as? ViewGroup)?.removeView(view) }
        runCatching { view.destroy() }
        onGone()
        return true
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
        val url = request.url.toString()
        val method = request.method ?: "GET"
        val resource = if (method == "GET") VizPolicy.resolve(url, page.hash, page.libs) else null
        return when (resource) {
            null -> refused()
            VizPolicy.Resource.Page -> response("text/html", page.html.toByteArray(Charsets.UTF_8), resource)
            is VizPolicy.Resource.Lib -> {
                val bytes = try { assets.open(resource.asset).use { it.readBytes() } } catch (e: Exception) { null }
                if (bytes == null) refused() else response("text/javascript", bytes, resource)
            }
        }
    }

    private fun response(mime: String, bytes: ByteArray, resource: VizPolicy.Resource) =
        WebResourceResponse(mime, "utf-8", 200, "OK", VizPolicy.headers(resource, page.sandboxed), ByteArrayInputStream(bytes))

    private fun refused() =
        WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", VizPolicy.headers(VizPolicy.Resource.Page, true),
            ByteArrayInputStream(ByteArray(0)))

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        !VizPolicy.allowsNavigation(request.url.toString())

    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
        // Belt and braces: if anything other than our page ever starts loading, stop and blank it.
        if (url != page.url) view.stopLoading()
    }
}

private object VizChrome : WebChromeClient() {
    override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?) = false
    override fun onPermissionRequest(request: PermissionRequest) = request.deny()
    override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback) =
        callback.invoke(origin, false, false)
    override fun onShowFileChooser(view: WebView?, cb: ValueCallback<Array<Uri>>?, p: FileChooserParams?): Boolean {
        cb?.onReceiveValue(null)
        return true
    }
    override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult): Boolean { result.cancel(); return true }
    override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult): Boolean { result.cancel(); return true }
    override fun onJsPrompt(view: WebView?, url: String?, message: String?, d: String?, result: JsPromptResult): Boolean { result.cancel(); return true }
    override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult): Boolean { result.confirm(); return true }
    override fun onConsoleMessage(consoleMessage: ConsoleMessage?) = true
}
