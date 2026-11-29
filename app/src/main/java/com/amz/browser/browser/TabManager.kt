package com.amz.browser.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.lifecycle.ViewModel
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.amz.browser.data.AppSettings
import com.amz.browser.data.PersistedTab
import com.amz.browser.shield.BlocklistManager
import com.amz.browser.shield.ShieldInjector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.URI
import java.util.UUID

data class BrowserTab(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "Start Page",
    val url: String = "",
    val isPrivate: Boolean = false,
    val desktopMode: Boolean = false,
    val readerMode: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val progress: Int = 0,
    val thumbnail: Bitmap? = null,
    val webView: WebView? = null
)

class TabManagerViewModel : ViewModel() {

    companion object {
        private const val PRIVATE_PROFILE_NAME = "amz-private"

        private fun hostOf(value: String?): String? =
            value?.let { runCatching { URI(it).host?.lowercase() }.getOrNull() }
    }

    private val _tabs = MutableStateFlow(listOf(BrowserTab()))
    val tabs: StateFlow<List<BrowserTab>> = _tabs.asStateFlow()

    private val _activeTabId = MutableStateFlow(_tabs.value.first().id)
    val activeTabId: StateFlow<String> = _activeTabId.asStateFlow()

    // Restoration must happen at most once. Without this guard, writing the
    // restored tabs triggers saveTabs -> DataStore re-emission -> restore again,
    // which produces an unbounded full-page recomposition loop.
    private var restoredOnce = false

    private val multiProfileSupported = runCatching {
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    }.getOrDefault(false)

    // Attached WebViews are destroyed only after AndroidView releases them.
    private val viewsAwaitingRelease = mutableSetOf<WebView>()
    private var privateProfileClearPending = false

    fun privateModeLimited(): Boolean = !multiProfileSupported

    fun restoreTabsIfFresh(saved: List<PersistedTab>) {
        if (restoredOnce || saved.isEmpty()) return
        if (_tabs.value.size == 1 && _tabs.value.first().url.isEmpty() && _tabs.value.first().webView == null) {
            restoredOnce = true
            val restored = saved.map { BrowserTab(id = it.id, title = it.title, url = it.url) }
            _tabs.value = restored
            _activeTabId.value = restored.last().id
        }
    }

    private fun shieldEnabled(settings: AppSettings, pageUrl: String?): Boolean {
        if (!settings.adShield) return false
        val host = hostOf(pageUrl) ?: return true
        return !settings.shieldDisabledHosts.contains(host)
    }

    fun ensureWebView(
        tabId: String,
        context: Context,
        isDarkTheme: Boolean,
        textZoom: Int,
        settingsProvider: () -> AppSettings,
        onAdBlocked: () -> Unit,
        onPopupBlocked: () -> Unit,
        onRedirectBlocked: (String, Boolean) -> Unit,
        onExternalScheme: (String, Boolean) -> Boolean,
        onPageFinished: (tabId: String, url: String, title: String, blockedCount: Int, isPrivate: Boolean) -> Unit,
        onRequestFileChooser: (ValueCallback<Array<Uri>>, Array<String>, Boolean) -> Unit,
        onShowCustomFullscreen: (View, WebChromeClient.CustomViewCallback) -> Unit,
        onHideCustomFullscreen: () -> Unit
    ): WebView {
        val existing = _tabs.value.find { it.id == tabId }?.webView
        if (existing != null) return existing

        val tab = _tabs.value.find { it.id == tabId }
        val blocklist = BlocklistManager.getInstance(context)
        // WebView reports progress several times per percent. Every write here
        // replaces the tab list and recomposes the whole browser, so publish
        // coarse steps and let 100 through immediately.
        var lastProgress = -1

        val client = AMzWebViewClient(
            blocklist = blocklist,
            settingsProvider = settingsProvider,
            onAdBlocked = onAdBlocked,
            onRedirectBlocked = onRedirectBlocked,
            onExternalScheme = onExternalScheme,
            onPageStartedCallback = { url ->
                lastProgress = 15
                updateTab(tabId) {
                    it.copy(
                        url = url,
                        progress = 15,
                        // Reader DOM is replaced by the script; a new document
                        // always starts in normal mode.
                        readerMode = false
                    )
                }
            },
            onVisitedHistoryCallback = { url, canGoBack, canGoForward ->
                updateTab(tabId) { current ->
                    if (current.url == url && current.canGoBack == canGoBack &&
                        current.canGoForward == canGoForward
                    ) {
                        current
                    } else {
                        current.copy(
                            url = url,
                            canGoBack = canGoBack,
                            canGoForward = canGoForward,
                            readerMode = false
                        )
                    }
                }
            },
            onPageFinishedCallback = { url, title, blocked ->
                val wv = _tabs.value.find { it.id == tabId }?.webView
                updateTab(tabId) {
                    it.copy(
                        url = url,
                        title = title,
                        progress = 100,
                        canGoBack = wv?.canGoBack() == true,
                        canGoForward = wv?.canGoForward() == true
                    )
                }
                onPageFinished(tabId, url, title, blocked, tab?.isPrivate == true)
            },
            onRendererGone = { deadView -> handleRendererGone(deadView) }
        )

        val chrome = AMzChromeClient(
            isAdShieldEnabled = { shieldEnabled(settingsProvider(), it?.url) },
            onProgressChangedCallback = { progress ->
                val significant = progress == 100 || progress < lastProgress ||
                    progress - lastProgress >= 5
                if (significant) {
                    lastProgress = progress
                    updateTab(tabId) { it.copy(progress = progress) }
                }
            },
            onPopupBlocked = onPopupBlocked,
            onOpenNewTabRequest = { msg ->
                val newId = openNewTab(isPrivate = tab?.isPrivate == true)
                val transport = msg.obj as? WebView.WebViewTransport
                val newWv = ensureWebView(
                    tabId = newId,
                    context = context,
                    isDarkTheme = isDarkTheme,
                    textZoom = textZoom,
                    settingsProvider = settingsProvider,
                    onAdBlocked = onAdBlocked,
                    onPopupBlocked = onPopupBlocked,
                    onRedirectBlocked = onRedirectBlocked,
                    onExternalScheme = onExternalScheme,
                    onPageFinished = onPageFinished,
                    onRequestFileChooser = onRequestFileChooser,
                    onShowCustomFullscreen = onShowCustomFullscreen,
                    onHideCustomFullscreen = onHideCustomFullscreen
                )
                transport?.webView = newWv
                msg.sendToTarget()
            },
            onShowCustomFullscreen = onShowCustomFullscreen,
            onHideCustomFullscreen = onHideCustomFullscreen,
            onRequestFileChooser = onRequestFileChooser
        )

        val settings = settingsProvider()
        val created = WebViewFactory.create(
            context = context,
            isDarkTheme = isDarkTheme,
            textZoomPercent = textZoom,
            desktopMode = tab?.desktopMode == true,
            adShieldEnabled = shieldEnabled(settings, tab?.url),
            shieldDisabledHosts = settings.shieldDisabledHosts,
            webViewClient = client,
            chromeClient = chrome
        )

        if (tab?.isPrivate == true && multiProfileSupported) {
            runCatching {
                ProfileStore.getInstance().getOrCreateProfile(PRIVATE_PROFILE_NAME)
                WebViewCompat.setProfile(created, PRIVATE_PROFILE_NAME)
            }
        }

        updateTab(tabId) { it.copy(webView = created) }
        // Loading is owned by the UI through ensureActiveWebView(), which checks
        // webView.url first. Loading here as well caused duplicate navigations.
        return created
    }

    fun updateWebViewContext(context: Context) {
        _tabs.value.forEach { tab ->
            (tab.webView as? AMzWebView)?.setActivityContext(context)
        }
        viewsAwaitingRelease.forEach { view ->
            (view as? AMzWebView)?.setActivityContext(context)
        }
    }

    fun captureThumbnail(tabId: String) {
        val wv = _tabs.value.find { it.id == tabId }?.webView ?: return
        if (wv.width <= 0 || wv.height <= 0) return
        runCatching {
            val bmp = Bitmap.createBitmap(
                (wv.width / 3).coerceAtLeast(120),
                (wv.height / 3).coerceAtLeast(160),
                Bitmap.Config.RGB_565
            )
            val canvas = Canvas(bmp)
            canvas.scale(bmp.width.toFloat() / wv.width, bmp.height.toFloat() / wv.height)
            wv.draw(canvas)
            updateTab(tabId) { it.copy(thumbnail = bmp) }
        }
    }

    fun updateTab(id: String, transform: (BrowserTab) -> BrowserTab) {
        _tabs.value = _tabs.value.map { if (it.id == id) transform(it) else it }
    }

    fun openNewTab(isPrivate: Boolean = false): String {
        val next = BrowserTab(
            title = if (isPrivate) "Private Tab" else "Start Page",
            isPrivate = isPrivate
        )
        _tabs.value = _tabs.value + next
        _activeTabId.value = next.id
        return next.id
    }

    /** Returns one tab to a clean Start Page without affecting other tabs. */
    fun resetTab(id: String) {
        val target = _tabs.value.find { it.id == id } ?: return
        val webView = target.webView
        if (webView != null) {
            if (webView.parent != null) {
                // AndroidView.onRelease destroys it after Compose detaches it.
                viewsAwaitingRelease += webView
            } else {
                destroyWebView(webView)
            }
        }
        _tabs.value = _tabs.value.map {
            if (it.id == id) BrowserTab(id = it.id, isPrivate = it.isPrivate) else it
        }
    }

    fun selectTab(id: String) {
        captureThumbnail(_activeTabId.value)
        if (_tabs.value.any { it.id == id }) {
            _activeTabId.value = id
        }
    }

    fun closeTab(id: String) {
        val target = _tabs.value.find { it.id == id }
        val webView = target?.webView
        val wasLastPrivate = target?.isPrivate == true && _tabs.value.count { it.isPrivate } == 1

        if (webView != null) {
            if (webView.parent != null) {
                // Compose still owns the view. Destroy it in AndroidView.onRelease.
                viewsAwaitingRelease += webView
                if (wasLastPrivate) privateProfileClearPending = true
            } else {
                destroyWebView(webView)
            }
        }

        val remaining = _tabs.value.filterNot { it.id == id }
        if (wasLastPrivate && multiProfileSupported && webView?.parent == null) {
            clearPrivateProfile()
        }

        if (remaining.isEmpty()) {
            val fresh = BrowserTab()
            _tabs.value = listOf(fresh)
            _activeTabId.value = fresh.id
        } else {
            _tabs.value = remaining
            if (_activeTabId.value == id) {
                _activeTabId.value = remaining.last().id
            }
        }
    }

    /** Called by AndroidView.onRelease after Compose detaches the WebView. */
    fun releaseWebView(webView: WebView) {
        if (!viewsAwaitingRelease.remove(webView)) return
        destroyWebView(webView)
        if (privateProfileClearPending) {
            privateProfileClearPending = false
            clearPrivateProfile()
        }
    }

    private fun destroyWebView(webView: WebView) {
        ShieldInjector.detachDocumentStartShield(webView)
        runCatching {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        viewsAwaitingRelease -= webView
    }

    private fun handleRendererGone(view: WebView) {
        val tab = _tabs.value.firstOrNull { it.webView === view } ?: return
        val url = view.url.orEmpty()
        destroyWebView(view)
        updateTab(tab.id) {
            it.copy(
                webView = null,
                url = url,
                progress = 0,
                canGoBack = false,
                canGoForward = false
            )
        }
    }

    private fun clearPrivateProfile() {
        if (!multiProfileSupported) return
        runCatching {
            val profile = ProfileStore.getInstance().getOrCreateProfile(PRIVATE_PROFILE_NAME)
            profile.webStorage.deleteAllData()
            // Await the removal callback before flushing, and never touch the
            // default profile's cookies or storage.
            profile.cookieManager.removeAllCookies { profile.cookieManager.flush() }
        }
    }

    fun toPersistedTabs(): List<PersistedTab> =
        _tabs.value.filterNot { it.isPrivate }.map { PersistedTab(it.id, it.title, it.url) }

    override fun onCleared() {
        (_tabs.value.mapNotNull { it.webView } + viewsAwaitingRelease).distinct().forEach {
            destroyWebView(it)
        }
        if (multiProfileSupported) clearPrivateProfile()
        super.onCleared()
    }
}
