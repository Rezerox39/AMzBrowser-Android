package com.amz.browser.browser

import android.net.Uri
import android.net.http.SslError
import android.os.Message
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.amz.browser.rust.RustApi
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

interface BrowserHost {
    fun onPageStarted(tabId: String, url: String)
    fun onPageFinished(tabId: String, url: String, title: String, blockedCount: Int)
    fun onVisitedHistory(tabId: String, url: String, canGoBack: Boolean, canGoForward: Boolean)
    fun onProgress(tabId: String, progress: Int)
    fun onTitle(tabId: String, title: String)
    fun openExternal(url: String, hasGesture: Boolean)
    fun showRedirectBlocked(tabId: String, url: String)
    fun recoverTab(tabId: String)
    fun createWindow(tabId: String, isUserGesture: Boolean, resultMsg: Message): Boolean
    fun requestFileChooser(
        callback: ValueCallback<Array<Uri>>?,
        acceptTypes: Array<String>,
        allowMultiple: Boolean,
    )
    fun showFullscreen(view: View, callback: WebChromeClient.CustomViewCallback)
    fun hideFullscreen()
    fun closeWindow(tabId: String)
}

class BrowserWebViewClient(
    private val host: BrowserHost,
    private val tabId: String,
) : WebViewClient() {

    private var currentHost: String? = null
    private val blockedThisPage = AtomicInteger(0)

    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
        if (view == null || request == null) return false
        val url = request.url.toString()
        val decision = RustApi.navigation(
            url = url,
            isMain = request.isForMainFrame,
            hasGesture = request.hasGesture(),
            isRedirect = request.isRedirect,
            currentHost = currentHost,
            pageUrl = view.url,
        )
        when (decision.action) {
            "block" -> {
                host.showRedirectBlocked(tabId, url)
                return true
            }
            "load" -> {
                view.loadUrl(decision.url)
                return true
            }
            "external" -> {
                host.openExternal(decision.url, request.hasGesture())
                return true
            }
        }
        if (request.isForMainFrame) currentHost = hostOf(url)
        return false
    }

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?,
    ): WebResourceResponse? {
        if (view == null || request == null || request.isForMainFrame) return null
        val pageUrl = view.url ?: return null
        val blocked = runCatching {
            RustApi.shieldRequest(request.url.toString(), pageUrl)
        }.getOrDefault(false)
        if (!blocked) return null
        blockedThisPage.incrementAndGet()
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            ByteArrayInputStream(ByteArray(0)),
        )
    }

    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
        super.onPageStarted(view, url, favicon)
        if (url == null) return
        blockedThisPage.set(0)
        currentHost = hostOf(url)
        host.onPageStarted(tabId, url)
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        if (url == null) return
        currentHost = hostOf(url) ?: currentHost
        val title = view?.title?.takeIf { it.isNotBlank() } ?: url
        host.onPageFinished(tabId, url, title, blockedThisPage.getAndSet(0))
    }

    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
        super.doUpdateVisitedHistory(view, url, isReload)
        if (url.isNullOrBlank()) return
        currentHost = hostOf(url) ?: currentHost
        host.onVisitedHistory(tabId, url, view?.canGoBack() == true, view?.canGoForward() == true)
    }

    override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
        // Never continue through a certificate error.
        handler?.cancel()
    }

    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
        if (view == null) return false
        host.recoverTab(tabId)
        return true
    }

    companion object {
        fun hostOf(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                URI(raw).host?.lowercase()
            }.getOrNull()
        }
    }
}

class BrowserChromeClient(
    private val host: BrowserHost,
    private val tabId: String,
) : WebChromeClient() {

    override fun onProgressChanged(view: WebView?, newProgress: Int) {
        host.onProgress(tabId, newProgress)
    }

    override fun onReceivedTitle(view: WebView?, title: String?) {
        if (!title.isNullOrBlank()) host.onTitle(tabId, title)
    }

    override fun onCreateWindow(
        view: WebView?,
        isDialog: Boolean,
        isUserGesture: Boolean,
        resultMsg: Message?,
    ): Boolean {
        if (resultMsg == null) return false
        return host.createWindow(tabId, isUserGesture, resultMsg)
    }

    override fun onShowFileChooser(
        webView: WebView?,
        filePathCallback: ValueCallback<Array<Uri>>?,
        fileChooserParams: FileChooserParams?,
    ): Boolean {
        val types = fileChooserParams?.acceptTypes?.filter { it.isNotBlank() }?.toTypedArray()
            ?: emptyArray()
        host.requestFileChooser(
            callback = filePathCallback,
            acceptTypes = types,
            allowMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE,
        )
        return true
    }

    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
        if (view == null || callback == null) return
        host.showFullscreen(view, callback)
    }

    override fun onHideCustomView() {
        host.hideFullscreen()
    }

    override fun onCloseWindow(window: WebView?) {
        host.closeWindow(tabId)
    }

    override fun onPermissionRequest(request: android.webkit.PermissionRequest?) {
        request?.deny()
    }

    override fun onGeolocationPermissionsShowPrompt(
        origin: String?,
        callback: android.webkit.GeolocationPermissions.Callback?,
    ) {
        callback?.invoke(origin, false, false)
    }
}
