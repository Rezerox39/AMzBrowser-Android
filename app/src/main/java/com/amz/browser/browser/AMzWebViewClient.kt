package com.amz.browser.browser

import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.amz.browser.data.AppSettings
import com.amz.browser.shield.BlocklistManager
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

class AMzWebViewClient(
    private val blocklist: BlocklistManager,
    private val settingsProvider: () -> AppSettings,
    private val onAdBlocked: () -> Unit,
    private val onRedirectBlocked: (String, Boolean) -> Unit,
    private val onExternalScheme: (String, Boolean) -> Boolean,
    private val onPageStartedCallback: (String) -> Unit,
    private val onPageFinishedCallback: (String, String, Int) -> Unit,
    private val onVisitedHistoryCallback: (String, Boolean, Boolean) -> Unit = { _, _, _ -> },
    private val onRendererGone: (WebView) -> Unit = {}
) : WebViewClient() {

    @Volatile
    private var currentMainHost: String? = null

    private val pageBlockedCount = AtomicInteger()

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?
    ): WebResourceResponse? {
        if (request == null || !shieldEnabled(view?.url)) return null
        val url = request.url.toString()
        if (!request.isForMainFrame && blocklist.shouldBlock(url)) {
            pageBlockedCount.incrementAndGet()
            onAdBlocked()
            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
        }
        return super.shouldInterceptRequest(view, request)
    }

    override fun shouldOverrideUrlLoading(
        view: WebView?,
        request: WebResourceRequest?
    ): Boolean {
        if (request == null) return false
        val uri = request.url
        val scheme = uri.scheme?.lowercase().orEmpty()
        val urlString = uri.toString()

        // External schemes are never handed back to WebView. The host-side
        // handler decides whether a user gesture permits launching an app.
        if (scheme in EXTERNAL_SCHEMES) {
            return onExternalScheme(urlString, request.hasGesture())
        }

        val settings = settingsProvider()
        if (settings.httpsOnly && request.isForMainFrame && scheme == "http" && !isLocalHost(uri)) {
            val secureUrl = uri.buildUpon().scheme("https").build().toString()
            if (secureUrl != urlString) {
                view?.loadUrl(secureUrl)
                return true
            }
        }

        if (shieldEnabled(view?.url) && request.isForMainFrame && !request.hasGesture() && request.isRedirect) {
            val nextHost = uri.host?.lowercase()
            if (currentMainHost != null && nextHost != null && nextHost != currentMainHost) {
                onRedirectBlocked(urlString, request.hasGesture())
                return true
            }
        }

        if (request.isForMainFrame) currentMainHost = uri.host?.lowercase()
        return false
    }

    override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
        // Never proceed past a certificate error; WebView shows its own error page.
        handler?.cancel()
    }

    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
        if (view == null) return false
        onRendererGone(view)
        return true
    }

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        pageBlockedCount.set(0)
        currentMainHost = hostOf(url)
        if (url != null) onPageStartedCallback(url)
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        currentMainHost = hostOf(url) ?: currentMainHost
        if (url != null) {
            onPageFinishedCallback(url, view?.title.orEmpty().ifBlank { url }, pageBlockedCount.get())
        }
    }

    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
        super.doUpdateVisitedHistory(view, url, isReload)
        // Same-document URL changes (hash/history.pushState) do not fire
        // onPageStarted, so refresh the host and navigation flags here too.
        if (!url.isNullOrBlank()) {
            currentMainHost = hostOf(url) ?: currentMainHost
            onVisitedHistoryCallback(url, view?.canGoBack() == true, view?.canGoForward() == true)
        }
    }

    private fun shieldEnabled(pageUrl: String?): Boolean {
        val settings = settingsProvider()
        if (!settings.adShield) return false
        val host = hostOf(pageUrl) ?: return true
        return !settings.shieldDisabledHosts.contains(host)
    }

    companion object {
        private val EXTERNAL_SCHEMES = setOf("intent", "market", "tel", "mailto", "sms", "geo")

        private fun hostOf(value: String?): String? =
            value?.let { runCatching { URI(it).host?.lowercase() }.getOrNull() }

        private fun isLocalHost(uri: Uri): Boolean {
            val host = uri.host?.lowercase() ?: return false
            return host == "localhost" || host == "127.0.0.1" || host.endsWith(".localhost")
        }
    }
}
