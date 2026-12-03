package com.amz.browser

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.ProfileStore
import androidx.webkit.ScriptHandler
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.amz.browser.browser.BrowserChromeClient
import com.amz.browser.browser.BrowserHost
import com.amz.browser.browser.BrowserWebViewClient
import com.amz.browser.download.DownloadController
import com.amz.browser.download.DownloadHost
import com.amz.browser.download.engine.DownloadSnapshot
import com.amz.browser.download.engine.DownloadStatus
import com.amz.browser.rust.BrowserState
import com.amz.browser.rust.RustApi
import com.amz.browser.rust.RustSettings
import com.amz.browser.rust.RustTab
import com.amz.browser.shield.ShieldScript
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : ComponentActivity(), BrowserHost {

    private class HostTab(val id: String) {
        var webView: WebView? = null
        var shieldHandler: ScriptHandler? = null
        var loaded = false
        var lastUrl: String = ""
        var lastTitle: String = ""
    }

    private lateinit var state: BrowserState
    private val hostTabs = LinkedHashMap<String, HostTab>()
    private var activeId = ""
    private var downloadController: DownloadController? = null

    private var root: FrameLayout? = null
    private var appLayout: LinearLayout? = null
    private var toolbar: LinearLayout? = null
    private var bottomBar: LinearLayout? = null
    private var contentFrame: FrameLayout? = null
    private var homeView: ScrollView? = null
    private var progressBar: ProgressBar? = null
    private var omnibox: AutoCompleteTextView? = null
    private var tabsButton: TextView? = null
    private var backButton: TextView? = null
    private var forwardButton: TextView? = null
    private var reloadButton: TextView? = null
    private var shieldButton: TextView? = null
    private var menuButton: TextView? = null

    private var dark = true
    private var suppressOmnibox = false
    private var pendingSuggestion: Runnable? = null
    private var suggestionGeneration = AtomicInteger(0)
    private val uiHandler = Handler(Looper.getMainLooper())
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var downloadDialogJob: Job? = null
    private var activePanel: AlertDialog? = null

    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
    private var fullscreenView: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null

    private val singleFilePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        deliverFileResult(uri?.let { arrayOf(it) })
    }
    private val multiFilePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        deliverFileResult(uris?.takeIf { it.isNotEmpty() }?.toTypedArray())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashReporter.install(applicationContext)
        installSplashScreen()
        super.onCreate(savedInstanceState)
        try {
            state = RustApi.initialize(applicationContext)
        } catch (failure: Throwable) {
            showFatal(failure)
            return
        }
        dark = resolveDark(state.settings)
        downloadController = DownloadHost.get(applicationContext)
        buildUi()
        restoreSession(intent?.dataString)
        // A previous process may have died with private tabs open. Rust never
        // persists private tabs, so any leftover private profile is stale.
        clearPrivateProfileIfUnused()
        warmShield()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        webUrlOrNull(intent.dataString)?.let { openUrl(it) }
    }

    override fun onPause() {
        activeWebView()?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        activeWebView()?.onResume()
    }

    override fun onDestroy() {
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = null
        pendingSuggestion?.let { uiHandler.removeCallbacks(it) }
        downloadDialogJob?.cancel()
        dismissPanel()
        // Downloads are process-scoped; keep them alive across recreation.
        uiScope.cancel()
        fullscreenView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        hostTabs.values.forEach { destroyWebView(it) }
        hostTabs.clear()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UI

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(colorBg()) }
        appLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colorBg())
        }
        root!!.addView(appLayout, FrameLayout.LayoutParams(MATCH, MATCH))

        toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setBackgroundColor(colorSurface())
        }
        tabsButton = textButton("1", 15f).apply {
            contentDescription = "Tabs"
            minWidth = dp(42)
            setOnClickListener { showTabs() }
        }
        backButton = textButton("‹", 28f).apply {
            contentDescription = "Back"
            setOnClickListener { goBack() }
        }
        forwardButton = textButton("›", 28f).apply {
            contentDescription = "Forward"
            setOnClickListener { goForward() }
        }
        omnibox = AutoCompleteTextView(this).apply {
            hint = "Search or enter address"
            setSingleLine(true)
            textSize = 15f
            setTextColor(colorText())
            setHintTextColor(colorTextSecondary())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = rounded(colorSurfaceRaised(), 22f)
            setDropDownBackgroundDrawable(rounded(colorSurfaceRaised(), 12f))
            threshold = 2
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                    submitOmnibox()
                    true
                } else {
                    false
                }
            }
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    selectAll()
                }
            }
        }
        val suggestions = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, mutableListOf<String>())
        omnibox!!.setAdapter(suggestions)
        omnibox!!.setOnItemClickListener { _, _, position, _ ->
            val text = suggestions.getItem(position)
            if (!text.isNullOrBlank()) {
                setOmniboxText(text)
                resolveAndLoad(text)
            }
        }
        omnibox!!.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!suppressOmnibox) scheduleSuggestions(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        reloadButton = textButton("⟳", 22f).apply {
            contentDescription = "Reload"
            setOnClickListener { reload() }
        }
        menuButton = textButton("⋮", 26f).apply {
            contentDescription = "Menu"
            setOnClickListener { showMenu() }
        }

        toolbar!!.addView(tabsButton, LinearLayout.LayoutParams(dp(42), dp(42)))
        toolbar!!.addView(backButton, LinearLayout.LayoutParams(dp(38), dp(42)))
        toolbar!!.addView(forwardButton, LinearLayout.LayoutParams(dp(38), dp(42)))
        toolbar!!.addView(omnibox, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(4); marginEnd = dp(4) })
        toolbar!!.addView(reloadButton, LinearLayout.LayoutParams(dp(38), dp(42)))
        toolbar!!.addView(menuButton, LinearLayout.LayoutParams(dp(38), dp(42)))
        appLayout!!.addView(toolbar, LinearLayout.LayoutParams(MATCH, dp(56)))

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            progressTintList = android.content.res.ColorStateList.valueOf(colorAccent())
        }
        appLayout!!.addView(progressBar, LinearLayout.LayoutParams(MATCH, dp(2)))

        contentFrame = FrameLayout(this).apply { setBackgroundColor(colorBg()) }
        appLayout!!.addView(contentFrame, LinearLayout.LayoutParams(MATCH, 0, 1f))

        homeView = ScrollView(this).apply { isFillViewport = true; visibility = View.GONE }
        contentFrame!!.addView(homeView, FrameLayout.LayoutParams(MATCH, MATCH))

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setBackgroundColor(colorSurface())
        }
        val homeButton = bottomButton("Home") { goHome() }
        shieldButton = bottomButton("Shield") { showShield() }
        val bottomTabs = bottomButton("Tabs") { showTabs() }
        val bookmarksButton = bottomButton("Bookmarks") { showBookmarks() }
        val downloadsButton = bottomButton("Downloads") { showDownloads() }
        listOf(homeButton, shieldButton!!, bottomTabs, bookmarksButton, downloadsButton).forEach {
            bottomBar!!.addView(it, LinearLayout.LayoutParams(0, dp(50), 1f))
        }
        appLayout!!.addView(bottomBar, LinearLayout.LayoutParams(MATCH, dp(56)))

        setContentView(root)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        appLayout?.let { layout ->
            ViewCompat.setOnApplyWindowInsetsListener(layout) { view, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                view.setPadding(
                    bars.left,
                    bars.top,
                    bars.right,
                    maxOf(bars.bottom, ime.bottom),
                )
                insets
            }
        }
        applySystemBars()
        refreshChrome()
    }

    private fun restoreSession(initialUrl: String?) {
        state.tabs.forEach { tab -> hostTabs.getOrPut(tab.id) { HostTab(tab.id) } }
        activeId = state.activeTabId.ifBlank { state.tabs.firstOrNull()?.id.orEmpty() }
        val safeUrl = webUrlOrNull(initialUrl)
        if (safeUrl == null) {
            showActiveTab()
        } else {
            openUrl(safeUrl)
        }
        refreshChrome()
    }

    /**
     * Keeps the start page and the active WebView in the content frame. The
     * start page must be re-added after every switch because removeAllViews()
     * detaches it; otherwise going Home leaves an empty frame.
     */
    private fun present(view: View) {
        val frame = contentFrame ?: return
        frame.removeAllViews()
        val home = homeView
        if (home != null) {
            (home.parent as? ViewGroup)?.removeView(home)
            frame.addView(home, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        if (view !== home) {
            (view.parent as? ViewGroup)?.removeView(view)
            frame.addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
        }
    }

    /** Blank and about:blank both mean the start page, never a real document. */
    private fun startPageUrl(url: String?): String =
        if (url.isNullOrBlank() || url == "about:blank") "" else url

    private fun showActiveTab() {
        val tab = currentTab() ?: return
        activeId = tab.id
        val hostTab = hostTabs.getOrPut(tab.id) { HostTab(tab.id) }
        val url = startPageUrl(hostTab.lastUrl.ifBlank { tab.url })
        if (url.isBlank()) {
            homeView?.let { present(it) }
            hostTab.webView?.visibility = View.GONE
            homeView?.visibility = View.VISIBLE
            refreshHome()
            setOmniboxText("")
            progressBar?.visibility = View.GONE
        } else {
            val webView = ensureWebView(tab)
            if (webView != null) {
                present(webView)
            }
            homeView?.visibility = View.GONE
            webView?.visibility = View.VISIBLE
            if (webView != null) {
                if (!hostTab.loaded) {
                    hostTab.loaded = true
                    hostTab.lastUrl = url
                    webView.loadUrl(url)
                }
                setOmniboxText(webView.url ?: url)
            }
        }
        refreshChrome()
    }

    private fun ensureWebView(tab: RustTab): WebView? {
        val hostTab = hostTabs.getOrPut(tab.id) { HostTab(tab.id) }
        hostTab.webView?.let { return it }
        val webView = WebView(this)
        hostTab.webView = webView
        attachProfile(webView, tab.isPrivate)
        webView.setBackgroundColor(colorBg())
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
            allowContentAccess = false
            safeBrowsingEnabled = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            textZoom = state.settings.textZoom
            val desktop = tab.desktopMode
            useWideViewPort = desktop
            loadWithOverviewMode = desktop
            userAgentString = if (desktop) DESKTOP_USER_AGENT else WebSettings.getDefaultUserAgent(this@MainActivity)
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            runCatching { WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, dark) }
        }
        hostTab.shieldHandler = attachShield(webView, tab.id)
        webView.webViewClient = BrowserWebViewClient(this, tab.id)
        webView.webChromeClient = BrowserChromeClient(this, tab.id)
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            downloadController?.enqueue(url, userAgent, contentDisposition, mimeType)
        }
        hostTab.lastUrl = startPageUrl(tab.url)
        hostTab.lastTitle = tab.title
        return webView
    }

    /**
     * Private tabs use a dedicated WebView profile when the installed WebView
     * supports it. That keeps cookies and site storage out of the normal profile.
     */
    private fun attachProfile(webView: WebView, isPrivate: Boolean) {
        if (!isPrivate) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        runCatching {
            ProfileStore.getInstance().getOrCreateProfile(PRIVATE_PROFILE)
            WebViewCompat.setProfile(webView, PRIVATE_PROFILE)
        }
    }

    private fun clearPrivateProfileIfUnused() {
        if (state.tabs.any { it.isPrivate }) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        runCatching {
            val store = ProfileStore.getInstance()
            store.getProfile(PRIVATE_PROFILE)?.let { profile ->
                profile.cookieManager.removeAllCookies(null)
                profile.webStorage.deleteAllData()
            }
            store.deleteProfile(PRIVATE_PROFILE)
        }
    }

    private fun clearWebsiteData() {
        hostTabs.values.forEach { hostTab ->
            hostTab.webView?.let { webView ->
                runCatching {
                    webView.clearCache(true)
                    webView.clearFormData()
                    webView.clearHistory()
                }
            }
        }
        runCatching {
            CookieManager.getInstance().removeAllCookies(null)
            android.webkit.WebStorage.getInstance().deleteAllData()
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            runCatching {
                ProfileStore.getInstance().getProfile(PRIVATE_PROFILE)?.let { profile ->
                    profile.cookieManager.removeAllCookies(null)
                    profile.webStorage.deleteAllData()
                }
            }
        }
    }

    private fun attachShield(webView: WebView, tabId: String): ScriptHandler? {
        val hostTab = hostTabs[tabId] ?: return null
        hostTab.shieldHandler?.let { previous -> runCatching { previous.remove() } }
        hostTab.shieldHandler = null
        if (!state.settings.adShield) return null
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return null
        val handler = runCatching {
            WebViewCompat.addDocumentStartJavaScript(
                webView,
                ShieldScript.documentStart(state.settings.shieldDisabledHosts),
                setOf("*"),
            )
        }.getOrNull()
        hostTab.shieldHandler = handler
        return handler
    }

    private fun refreshShieldScripts() {
        hostTabs.values.forEach { hostTab ->
            hostTab.webView?.let { attachShield(it, hostTab.id) }
        }
    }

    private fun buildHomeContent() {
        val scroll = homeView ?: return
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(28), dp(22), dp(36))
        }
        content.addView(TextView(this).apply {
            text = state.settings.userName.trim().let { name ->
                if (name.isEmpty()) "AMz Browser" else "Hi, $name"
            }
            textSize = 30f
            setTextColor(colorText())
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        content.addView(TextView(this).apply {
            text = if (currentTab()?.isPrivate == true) {
                "Private tab · history is not recorded"
            } else {
                "Rust core · Android WebView renderer"
            }
            textSize = 12f
            setTextColor(colorTextSecondary())
            setPadding(0, dp(2), 0, dp(20))
        })
        content.addView(TextView(this).apply {
            text = if (state.settings.adShield) {
                "Ad Shield is on · ${state.shieldStats.adsBlocked} ads blocked"
            } else {
                "Ad Shield is off"
            }
            textSize = 13f
            setTextColor(colorTextSecondary())
            setPadding(0, 0, 0, dp(18))
        })

        val links = listOf(
            "Google" to "https://www.google.com",
            "Wikipedia" to "https://www.wikipedia.org",
            "GitHub" to "https://github.com",
            "YouTube" to "https://www.youtube.com",
            "Hacker News" to "https://news.ycombinator.com",
            "OpenStreetMap" to "https://www.openstreetmap.org",
        )
        var row: LinearLayout? = null
        links.forEachIndexed { index, pair ->
            if (index % 2 == 0) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 0, 0, dp(8))
                }
                content.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
            }
            val button = TextView(this).apply {
                text = pair.first
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(colorText())
                background = rounded(colorSurfaceRaised(), 14f)
                setPadding(dp(10), dp(13), dp(10), dp(13))
                contentDescription = "Open ${pair.first}"
                setOnClickListener { openUrl(pair.second) }
            }
            row?.addView(button, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                marginEnd = if (index % 2 == 0) dp(4) else 0
                marginStart = if (index % 2 == 0) 0 else dp(4)
            })
        }

        if (state.history.isNotEmpty()) {
            content.addView(sectionLabel("Recent"))
            state.history.take(4).forEach { entry ->
                content.addView(linkRow(entry.title, entry.url) { openUrl(entry.url) })
            }
        }
        if (state.bookmarks.isNotEmpty()) {
            content.addView(sectionLabel("Bookmarks"))
            state.bookmarks.take(4).forEach { entry ->
                content.addView(linkRow(entry.title, entry.url) { openUrl(entry.url) })
            }
        }
        scroll.removeAllViews()
        scroll.addView(content)
    }

    private fun refreshHome() {
        if (homeView?.visibility == View.VISIBLE) buildHomeContent()
    }

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(colorTextSecondary())
        setPadding(0, dp(18), 0, dp(6))
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun linkRow(title: String, subtitle: String, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(colorSurfaceRaised(), 12f)
            setOnClickListener { onClick() }
        }
        row.addView(TextView(this).apply {
            text = title.ifBlank { subtitle }
            textSize = 14f
            setTextColor(colorText())
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        row.addView(TextView(this).apply {
            text = subtitle
            textSize = 11f
            setTextColor(colorTextSecondary())
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        })
        return row
    }

    private fun refreshChrome() {
        tabsButton?.text = state.tabs.size.toString()
        val webView = activeWebView()
        backButton?.apply {
            isEnabled = webView?.canGoBack() == true
            alpha = if (isEnabled) 1f else 0.35f
        }
        forwardButton?.apply {
            isEnabled = webView?.canGoForward() == true
            alpha = if (isEnabled) 1f else 0.35f
        }
        shieldButton?.text = if (state.settings.adShield) "Shield" else "Shield off"
        if (omnibox?.hasFocus() != true) {
            val url = webView?.url ?: currentTab()?.url.orEmpty()
            setOmniboxText(if (url == "about:blank") "" else url)
        }
    }

    private fun setOmniboxText(value: String) {
        val field = omnibox ?: return
        suppressOmnibox = true
        field.setText(value)
        field.setSelection(field.text.length)
        suppressOmnibox = false
    }

    private fun submitOmnibox() {
        val text = omnibox?.text?.toString().orEmpty().trim()
        if (text.isEmpty()) return
        omnibox?.clearFocus()
        omnibox?.dismissDropDown()
        hideKeyboard()
        resolveAndLoad(text)
    }

    private fun resolveAndLoad(input: String) {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return
        val lower = trimmed.lowercase(Locale.US)
        if (EXTERNAL_SCHEMES.any { lower.startsWith("$it:") }) {
            openExternal(trimmed, true)
            return
        }
        val resolved = runCatching { RustApi.resolve(trimmed, state.settings) }.getOrNull() ?: return
        if (resolved.url.isNotBlank()) openUrl(resolved.url)
    }

    private fun scheduleSuggestions(query: String) {
        pendingSuggestion?.let { uiHandler.removeCallbacks(it) }
        val generation = suggestionGeneration.incrementAndGet()
        if (!state.settings.searchSuggestions || query.trim().length < 2) {
            clearSuggestions()
            return
        }
        val runnable = Runnable {
            val current = query.trim()
            Thread {
                val suggestions = runCatching {
                    RustApi.suggest(current, state.settings.searchEngine)
                }.getOrDefault(emptyList())
                if (generation != suggestionGeneration.get()) return@Thread
                runOnUiThread {
                    if (!uiAlive()) return@runOnUiThread
                    val field = omnibox ?: return@runOnUiThread
                    if (!field.hasFocus()) return@runOnUiThread
                    if (field.text.toString().trim() != current) return@runOnUiThread
                    val adapter = field.adapter as? ArrayAdapter<String> ?: return@runOnUiThread
                    adapter.clear()
                    adapter.addAll(suggestions)
                    adapter.notifyDataSetChanged()
                    if (suggestions.isNotEmpty()) {
                        runCatching { field.showDropDown() }
                    }
                }
            }.start()
        }
        pendingSuggestion = runnable
        uiHandler.postDelayed(runnable, 220)
    }

    private fun clearSuggestions() {
        val adapter = omnibox?.adapter as? ArrayAdapter<String> ?: return
        adapter.clear()
        adapter.notifyDataSetChanged()
    }

    // --------------------------------------------------------- navigation

    private fun goBack() {
        val webView = activeWebView() ?: return
        if (webView.canGoBack()) webView.goBack()
    }

    private fun goForward() {
        val webView = activeWebView() ?: return
        if (webView.canGoForward()) webView.goForward()
    }

    private fun reload() {
        val webView = activeWebView()
        if (webView?.url.isNullOrBlank()) {
            goHome()
        } else {
            webView.reload()
        }
    }

    private fun goHome() {
        val tab = currentTab() ?: return
        RustApi.tabUpdate(tab.id, title = "Start Page", url = "", save = true)
        hostTabs[tab.id]?.let { hostTab ->
            hostTab.loaded = false
            hostTab.lastUrl = ""
            hostTab.lastTitle = "Start Page"
            destroyWebView(hostTab)
        }
        refreshState()
        showActiveTab()
    }

    override fun onBackPressed() {
        if (fullscreenView != null) {
            hideFullscreen()
            return
        }
        val webView = activeWebView()
        if (webView?.canGoBack() == true) {
            webView.goBack()
            return
        }
        if (state.tabs.size > 1) {
            closeTab(activeId)
            return
        }
        super.onBackPressed()
    }

    private fun openUrl(url: String) {
        val scheme = runCatching { Uri.parse(url).scheme?.lowercase(Locale.US) }.getOrNull()
        if (scheme != "http" && scheme != "https" && scheme != "about") {
            toast("Unsupported link")
            return
        }
        val tab = currentTab() ?: return
        val hostTab = hostTabs.getOrPut(tab.id) { HostTab(tab.id) }
        RustApi.tabUpdate(tab.id, url = url, save = true)
        val webView = ensureWebView(tab) ?: return
        hostTab.lastUrl = url
        hostTab.loaded = true
        present(webView)
        homeView?.visibility = View.GONE
        webView.visibility = View.VISIBLE
        webView.loadUrl(url)
        setOmniboxText(url)
        refreshState()
        refreshChrome()
    }

    private fun openNewTab(url: String = "", private: Boolean = false): String {
        val next = RustApi.tabNew("", private)
        state = next
        if (state.settings.desktopMode) {
            RustApi.tabUpdate(state.activeTabId, desktop = true, save = true)
            state = RustApi.state()
        }
        state.tabs.forEach { tab -> hostTabs.getOrPut(tab.id) { HostTab(tab.id) } }
        activeId = state.activeTabId
        showActiveTab()
        if (private && !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            toast("This WebView shares private tabs with normal storage")
        }
        if (url.isNotBlank()) openUrl(url)
        refreshChrome()
        return activeId
    }

    private fun closeTab(id: String) {
        val wasActive = id == activeId
        hostTabs.remove(id)?.let { destroyWebView(it) }
        state = RustApi.tabClose(id)
        state.tabs.forEach { tab -> hostTabs.getOrPut(tab.id) { HostTab(tab.id) } }
        activeId = state.activeTabId
        clearPrivateProfileIfUnused()
        if (wasActive) {
            showActiveTab()
        } else {
            refreshChrome()
        }
    }

    private fun selectTab(id: String) {
        if (id == activeId) return
        hostTabs[activeId]?.webView?.visibility = View.GONE
        state = RustApi.tabSelect(id)
        activeId = state.activeTabId
        showActiveTab()
    }

    override fun recoverTab(tabId: String) {
        val hostTab = hostTabs[tabId] ?: return
        destroyWebView(hostTab)
        if (tabId == activeId) showActiveTab()
        toast("Page renderer recovered")
    }

    private fun destroyWebView(hostTab: HostTab) {
        val webView = hostTab.webView ?: return
        hostTab.shieldHandler?.let { runCatching { it.remove() } }
        hostTab.shieldHandler = null
        (webView.parent as? ViewGroup)?.removeView(webView)
        runCatching {
            webView.stopLoading()
            webView.clearHistory()
            webView.removeAllViews()
            webView.destroy()
        }
        hostTab.webView = null
        hostTab.loaded = false
    }

    private fun activeWebView(): WebView? = hostTabs[activeId]?.webView

    private fun currentTab(): RustTab? = state.tabs.firstOrNull { it.id == activeId }

    private fun refreshState() {
        state = RustApi.state()
        state.tabs.forEach { tab -> hostTabs.getOrPut(tab.id) { HostTab(tab.id) } }
    }

    // --------------------------------------------------------- BrowserHost

    override fun onPageStarted(tabId: String, url: String) {
        // about:blank only appears while a WebView is torn down; never let it
        // replace the saved tab URL or the start page.
        if (startPageUrl(url).isEmpty()) return
        val hostTab = hostTabs.getOrPut(tabId) { HostTab(tabId) }
        hostTab.lastUrl = url
        hostTab.loaded = true
        RustApi.tabUpdate(tabId, url = url, save = false)
        resetReaderMode(tabId)
        if (tabId == activeId) {
            progressBar?.apply {
                visibility = View.VISIBLE
                progress = 8
            }
            if (omnibox?.hasFocus() != true) setOmniboxText(url)
        }
    }

    /** v1.0.16 treated Reader mode as a per-document mode. */
    private fun resetReaderMode(tabId: String) {
        val tab = state.tabs.firstOrNull { it.id == tabId } ?: return
        if (!tab.readerMode) return
        RustApi.tabUpdate(tabId, reader = false, save = false)
        state = state.copy(
            tabs = state.tabs.map { if (it.id == tabId) it.copy(readerMode = false) else it }
        )
    }

    override fun onPageFinished(tabId: String, url: String, title: String, blockedCount: Int) {
        if (startPageUrl(url).isEmpty()) return
        val hostTab = hostTabs.getOrPut(tabId) { HostTab(tabId) }
        hostTab.lastUrl = url
        hostTab.lastTitle = title
        hostTab.loaded = true
        val tab = state.tabs.firstOrNull { it.id == tabId }
        RustApi.tabUpdate(tabId, title = title, url = url, save = true)
        if (tab?.isPrivate != true) {
            runCatching { RustApi.recordHistory(title, url) }
        }
        if (blockedCount > 0) {
            runCatching { RustApi.shieldInc(ads = blockedCount) }
        }
        refreshState()
        if (tabId == activeId) {
            progressBar?.visibility = View.GONE
            if (omnibox?.hasFocus() != true) setOmniboxText(url)
            refreshChrome()
            refreshHome()
        }
    }

    override fun onVisitedHistory(
        tabId: String,
        url: String,
        canGoBack: Boolean,
        canGoForward: Boolean,
    ) {
        if (startPageUrl(url).isEmpty()) return
        hostTabs[tabId]?.lastUrl = url
        RustApi.tabUpdate(tabId, url = url, save = false)
        if (tabId == activeId) {
            if (omnibox?.hasFocus() != true) setOmniboxText(url)
            refreshChrome()
        }
    }

    override fun onProgress(tabId: String, progress: Int) {
        if (tabId != activeId) return
        progressBar?.apply {
            if (progress >= 100) {
                visibility = View.GONE
            } else {
                visibility = View.VISIBLE
                this.progress = progress
            }
        }
    }

    override fun onTitle(tabId: String, title: String) {
        hostTabs[tabId]?.lastTitle = title
        RustApi.tabUpdate(tabId, title = title, save = false)
        if (tabId == activeId) refreshChrome()
    }

    override fun openExternal(url: String, hasGesture: Boolean) {
        if (!hasGesture) {
            toast("External link blocked")
            return
        }
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme == "intent") {
            val intent = runCatching { Intent.parseUri(url, Intent.URI_INTENT_SCHEME) }.getOrNull()
            if (intent == null) {
                toast("No app can open this link")
                return
            }
            runCatching { startActivity(intent) }.onFailure {
                val fallback = intent.getStringExtra("browser_fallback_url")
                if (!fallback.isNullOrBlank()) {
                    openUrl(fallback)
                } else {
                    toast("No app can open this link")
                }
            }
            return
        }
        if (scheme == "market") {
            val packageName = uri.getQueryParameter("id")
            val intent = if (!packageName.isNullOrBlank()) {
                Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$packageName"))
            } else {
                Intent(Intent.ACTION_VIEW, uri)
            }
            runCatching { startActivity(intent) }.onFailure { toast("No app can open this link") }
            return
        }
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
            .onFailure { toast("No app can open this link") }
    }

    override fun showRedirectBlocked(tabId: String, url: String) {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle("Redirect blocked")
            .setMessage("Ad Shield stopped a cross-site redirect.\n\n$url")
            .setPositiveButton("Allow") { _, _ -> openUrl(url) }
            .setNegativeButton("Keep blocked", null)
            .show()
    }

    override fun createWindow(tabId: String, isUserGesture: Boolean, resultMsg: Message): Boolean {
        if (!isUserGesture) {
            if (state.settings.adShield) {
                runCatching { RustApi.shieldInc(popups = 1) }
            }
            toast("Popup blocked")
            return false
        }
        val tab = state.tabs.firstOrNull { it.id == tabId }
        openNewTab(private = tab?.isPrivate == true)
        val webView = activeWebView() ?: return false
        val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
        transport.webView = webView
        resultMsg.sendToTarget()
        return true
    }

    override fun requestFileChooser(
        callback: ValueCallback<Array<Uri>>?,
        acceptTypes: Array<String>,
        allowMultiple: Boolean,
    ) {
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = callback
        val types = acceptTypes.ifEmpty { arrayOf("*/*") }
        runCatching {
            if (allowMultiple) multiFilePicker.launch(types) else singleFilePicker.launch(types)
        }.onFailure {
            pendingFileCallback?.onReceiveValue(null)
            pendingFileCallback = null
            toast("File chooser unavailable")
        }
    }

    private fun deliverFileResult(uris: Array<Uri>?) {
        pendingFileCallback?.onReceiveValue(uris?.takeIf { it.isNotEmpty() })
        pendingFileCallback = null
    }

    override fun showFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (fullscreenView != null) hideFullscreen()
        fullscreenView = view
        fullscreenCallback = callback
        toolbar?.visibility = View.GONE
        progressBar?.visibility = View.GONE
        bottomBar?.visibility = View.GONE
        root?.addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
    }

    override fun hideFullscreen() {
        val view = fullscreenView ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        fullscreenView = null
        toolbar?.visibility = View.VISIBLE
        bottomBar?.visibility = View.VISIBLE
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.decorView.systemUiVisibility = if (dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        val callback = fullscreenCallback
        fullscreenCallback = null
        runCatching { callback?.onCustomViewHidden() }
    }

    override fun closeWindow(tabId: String) {
        closeTab(tabId)
    }

    // --------------------------------------------------------- panels

    private fun showMenu() {
        val url = currentUrl()
        val bookmarkLabel = if (state.bookmarks.any { it.url == url }) "Remove bookmark" else "Add bookmark"
        val items = arrayOf(
            "New tab",
            "New private tab",
            "Tabs",
            "Bookmarks",
            "History",
            "Downloads",
            "Find in page",
            bookmarkLabel,
            "Reader mode",
            "Desktop mode for this tab",
            "Share",
            "Shield",
            "Settings",
            "Close tab",
        )
        showPanel(AlertDialog.Builder(this)
            .setTitle(currentTitle())
            .setItems(items) { _, index ->
                dismissPanel()
                when (index) {
                    0 -> openNewTab()
                    1 -> openNewTab(private = true)
                    2 -> showTabs()
                    3 -> showBookmarks()
                    4 -> showHistory()
                    5 -> showDownloads()
                    6 -> showFind()
                    7 -> toggleBookmark()
                    8 -> toggleReader()
                    9 -> toggleDesktop()
                    10 -> shareCurrent()
                    11 -> showShield()
                    12 -> showSettings()
                    13 -> closeTab(activeId)
                }
            }
            .setNegativeButton("Cancel", null)
        )
    }

    private fun showTabs() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        state.tabs.forEach { tab ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(10), dp(8), dp(10))
                background = rounded(if (tab.id == activeId) colorSurfaceRaised() else colorSurface(), 12f)
            }
            val label = TextView(this).apply {
                text = (if (tab.isPrivate) "Private · " else "") + tab.title.ifBlank {
                    tab.url.ifBlank { "Start Page" }
                }
                textSize = 14f
                setTextColor(if (tab.id == activeId) colorAccent() else colorText())
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setOnClickListener { selectTab(tab.id) }
            }
            row.addView(label, LinearLayout.LayoutParams(0, WRAP, 1f))
            val close = textButton("×", 20f).apply {
                contentDescription = "Close tab"
                setOnClickListener { closeTab(tab.id) }
            }
            row.addView(close, LinearLayout.LayoutParams(dp(38), dp(36)))
            container.addView(row, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(6) })
        }
        val newTab = Button(this).apply {
            text = "New tab"
            setOnClickListener {
                openNewTab()
            }
        }
        container.addView(newTab, LinearLayout.LayoutParams(MATCH, dp(44)).apply { topMargin = dp(6) })
        val privateTab = Button(this).apply {
            text = "New private tab"
            setOnClickListener { openNewTab(private = true) }
        }
        container.addView(privateTab, LinearLayout.LayoutParams(MATCH, dp(44)).apply { topMargin = dp(4) })
        showPanel(AlertDialog.Builder(this)
            .setTitle("Tabs")
            .setView(ScrollView(this).apply { addView(container) })
            .setNegativeButton("Close", null)
        )
    }

    private fun showBookmarks() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        if (state.bookmarks.isEmpty()) {
            container.addView(emptyLabel("No bookmarks yet"))
        } else {
            state.bookmarks.forEach { entry ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
                val label = linkRow(entry.title, entry.url) { openUrl(entry.url) }
                row.addView(label, LinearLayout.LayoutParams(0, WRAP, 1f))
                val remove = textButton("×", 20f).apply {
                    contentDescription = "Remove bookmark"
                    setOnClickListener {
                        RustApi.removeBookmark(entry.url)
                        refreshState()
                        toast("Bookmark removed")
                        showBookmarks()
                    }
                }
                row.addView(remove, LinearLayout.LayoutParams(dp(38), dp(44)))
                container.addView(row)
            }
        }
        val add = Button(this).apply {
            text = if (state.bookmarks.any { it.url == currentUrl() }) "Remove this bookmark" else "Bookmark this page"
            isEnabled = currentUrl().isNotBlank()
            setOnClickListener {
                toggleBookmark()
                showBookmarks()
            }
        }
        container.addView(add, LinearLayout.LayoutParams(MATCH, dp(44)).apply { topMargin = dp(8) })
        val clear = Button(this).apply {
            text = "Clear bookmarks"
            setOnClickListener {
                confirm("Clear bookmarks?", "This removes every saved bookmark.") {
                    RustApi.clearBookmarks()
                    refreshState()
                    showBookmarks()
                }
            }
        }
        container.addView(clear, LinearLayout.LayoutParams(MATCH, dp(44)))
        showPanel(AlertDialog.Builder(this)
            .setTitle("Bookmarks")
            .setView(ScrollView(this).apply { addView(container) })
            .setNegativeButton("Close", null)
        )
    }

    private fun showHistory() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        if (state.history.isEmpty()) {
            container.addView(emptyLabel("No history yet"))
        } else {
            state.history.forEach { entry ->
                container.addView(linkRow(entry.title, entry.url) { openUrl(entry.url) })
            }
        }
        val clear = Button(this).apply {
            text = "Clear history"
            isEnabled = state.history.isNotEmpty()
            setOnClickListener {
                confirm("Clear history?", "Browsing history will be removed.") {
                    RustApi.clearHistory()
                    refreshState()
                    showHistory()
                }
            }
        }
        container.addView(clear, LinearLayout.LayoutParams(MATCH, dp(44)).apply { topMargin = dp(8) })
        showPanel(AlertDialog.Builder(this)
            .setTitle("History")
            .setView(ScrollView(this).apply { addView(container) })
            .setNegativeButton("Close", null)
        )
    }

    private fun showDownloads() {
        val controller = downloadController ?: return
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Downloads")
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton("Clear finished") { _, _ -> controller.clearCompleted() }
            .setNegativeButton("Close", null)
            .create()
        downloadDialogJob?.cancel()
        downloadDialogJob = uiScope.launch {
            controller.snapshots.collect { snapshots ->
                container.removeAllViews()
                if (snapshots.isEmpty()) {
                    container.addView(emptyLabel("No downloads yet"))
                } else {
                    snapshots.values
                        .sortedWith(compareByDescending<DownloadSnapshot> { it.status.ordinal }.thenBy { it.id })
                        .forEach { snapshot -> container.addView(downloadRow(snapshot)) }
                }
            }
        }
        dialog.setOnDismissListener {
            downloadDialogJob?.cancel()
            downloadDialogJob = null
            if (activePanel === dialog) activePanel = null
        }
        activePanel?.dismiss()
        activePanel = dialog
        dialog.show()
    }

    private fun downloadRow(snapshot: DownloadSnapshot): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = rounded(colorSurfaceRaised(), 12f)
        }
        row.addView(TextView(this).apply {
            text = snapshot.fileName.ifBlank { snapshot.url }
            textSize = 13f
            setTextColor(colorText())
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        row.addView(TextView(this).apply {
            text = downloadDetail(snapshot)
            textSize = 11f
            setTextColor(colorTextSecondary())
            maxLines = 2
        })
        row.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = (snapshot.overallFraction * 1000).toInt().coerceIn(0, 1000)
            progressTintList = android.content.res.ColorStateList.valueOf(colorAccent())
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        when {
            snapshot.status == DownloadStatus.Paused -> actions.addView(smallButton("Resume") {
                downloadController?.resume(snapshot.id)
            })
            snapshot.status.isActive -> actions.addView(smallButton("Pause") {
                downloadController?.pause(snapshot.id)
            })
        }
        if (!snapshot.status.isTerminal) {
            actions.addView(smallButton("Cancel") { downloadController?.cancel(snapshot.id) })
        }
        row.addView(actions)
        return row
    }

    private fun downloadDetail(snapshot: DownloadSnapshot): String {
        val percent = (snapshot.overallFraction * 100).toInt().coerceIn(0, 100)
        return when {
            snapshot.error != null -> snapshot.error!!.message.orEmpty()
            snapshot.status == DownloadStatus.Finalizing -> snapshot.finalizeStep?.label ?: "Finalizing"
            snapshot.status == DownloadStatus.Completed -> "Saved to Downloads"
            snapshot.status == DownloadStatus.Paused -> "Paused · $percent%"
            snapshot.bytesPerSecond > 0 ->
                "${percent}% · ${formatBytes(snapshot.bytesPerSecond)}/s · ${snapshot.segmentCount} segments"
            else -> "${snapshot.status.name.lowercase(Locale.US)} · $percent%"
        }
    }

    private fun showShield() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val stats = TextView(this).apply {
            text = shieldStatsText()
            textSize = 14f
            setTextColor(colorText())
        }
        container.addView(stats)
        val hosts = TextView(this).apply {
            text = "${state.blocklistSize} hosts in the local blocklist"
            textSize = 12f
            setTextColor(colorTextSecondary())
            setPadding(0, dp(8), 0, dp(8))
        }
        container.addView(hosts)
        val shieldSwitch = Switch(this).apply {
            text = "Ad Shield"
            isChecked = state.settings.adShield
            setOnCheckedChangeListener { _, checked ->
                updateSetting("adShield", checked)
                refreshShieldScripts()
            }
        }
        container.addView(shieldSwitch)
        val host = hostOf(currentUrl())
        if (host != null) {
            val disabled = state.settings.shieldDisabledHosts.contains(host)
            val siteSwitch = Switch(this).apply {
                text = "Shield off for $host"
                isChecked = disabled
                setOnCheckedChangeListener { _, checked ->
                    val next = state.settings.shieldDisabledHosts.toMutableSet()
                    if (checked) next += host else next -= host
                    updateSetting("shieldDisabledHosts", next.toList())
                    refreshShieldScripts()
                }
            }
            container.addView(siteSwitch)
        }
        val refresh = Button(this).apply {
            text = "Update blocklists now"
            setOnClickListener {
                toast("Updating blocklist…")
                Thread {
                    val result = runCatching { RustApi.refreshShield() }.getOrNull()
                    runOnUiThread {
                        if (!uiAlive()) return@runOnUiThread
                        if (result?.refreshed == true) {
                            refreshState()
                            stats.text = shieldStatsText()
                            hosts.text = "${state.blocklistSize} hosts in the local blocklist"
                            toast("Shield list updated (${result.count} hosts)")
                        } else {
                            toast(result?.reason?.takeIf { it.isNotBlank() } ?: "Shield list update failed")
                        }
                    }
                }.start()
            }
        }
        container.addView(refresh, LinearLayout.LayoutParams(MATCH, dp(44)).apply { topMargin = dp(8) })
        showPanel(AlertDialog.Builder(this)
            .setTitle("Shield report")
            .setView(container)
            .setNegativeButton("Close", null)
        )
    }

    private fun shieldStatsText(): String =
        "${state.shieldStats.adsBlocked} ads blocked\n" +
            "${state.shieldStats.popupsStopped} popups stopped\n" +
            "${state.shieldStats.redirectsStopped} redirects stopped"

    private fun showSettings() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        container.addView(sectionLabel("Browsing"))
        container.addView(settingSwitch("Ad Shield", state.settings.adShield) { checked ->
            updateSetting("adShield", checked)
            refreshShieldScripts()
        })
        container.addView(settingSwitch("HTTPS-Only", state.settings.httpsOnly) { checked ->
            updateSetting("httpsOnly", checked)
        })
        container.addView(settingSwitch("Search suggestions", state.settings.searchSuggestions) { checked ->
            updateSetting("searchSuggestions", checked)
        })
        val engine = Button(this).apply {
            text = "Search engine: ${engineLabel(state.settings.searchEngine)}"
            setOnClickListener {
                val next = when (state.settings.searchEngine) {
                    "GOOGLE" -> "DUCKDUCKGO"
                    "DUCKDUCKGO" -> "BING"
                    else -> "GOOGLE"
                }
                updateSetting("searchEngine", next)
                text = "Search engine: ${engineLabel(next)}"
            }
        }
        container.addView(engine, LinearLayout.LayoutParams(MATCH, dp(44)))
        val zoomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val zoomLabel = TextView(this).apply {
            text = "Text size: ${state.settings.textZoom}%"
            textSize = 13f
            setTextColor(colorText())
            setPadding(0, dp(8), 0, dp(8))
        }
        zoomRow.addView(zoomLabel, LinearLayout.LayoutParams(0, WRAP, 1f))
        zoomRow.addView(smallButton("−") {
            val next = (state.settings.textZoom - 10).coerceAtLeast(50)
            updateSetting("textZoom", next)
            zoomLabel.text = "Text size: $next%"
            applyTextZoom()
        })
        zoomRow.addView(smallButton("+") {
            val next = (state.settings.textZoom + 10).coerceAtMost(200)
            updateSetting("textZoom", next)
            zoomLabel.text = "Text size: $next%"
            applyTextZoom()
        })
        container.addView(zoomRow)
        container.addView(settingSwitch("Desktop mode for new tabs", state.settings.desktopMode) { checked ->
            updateSetting("desktopMode", checked)
        })

        container.addView(sectionLabel("Appearance"))
        val displayName = Button(this).apply {
            text = "Display name: ${state.settings.userName.ifBlank { "not set" }}"
            setOnClickListener {
                val input = EditText(this@MainActivity).apply {
                    setSingleLine(true)
                    setText(state.settings.userName)
                    setHint("Your name")
                    setTextColor(colorText())
                    setHintTextColor(colorTextSecondary())
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Display name")
                    .setView(input)
                    .setPositiveButton("Save") { _, _ ->
                        updateSetting("userName", input.text.toString().trim())
                        refreshHome()
                        toast("Display name saved")
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        container.addView(displayName, LinearLayout.LayoutParams(MATCH, dp(44)))
        val theme = Button(this).apply {
            text = "Theme: ${themeLabel(state.settings.themeMode)}"
            setOnClickListener {
                val next = when (state.settings.themeMode) {
                    "AUTO" -> "LIGHT"
                    "LIGHT" -> "DARK"
                    else -> "AUTO"
                }
                updateSetting("themeMode", next)
                toast("Theme changed")
                recreate()
            }
        }
        container.addView(theme, LinearLayout.LayoutParams(MATCH, dp(44)))

        container.addView(sectionLabel("Privacy"))
        val clear = Button(this).apply {
            text = "Clear browsing data"
            setOnClickListener {
                confirm("Clear browsing data?", "History, bookmarks and Shield counters will be removed.") {
                    RustApi.clearBrowsingData()
                    clearWebsiteData()
                    refreshState()
                    refreshHome()
                    toast("Browsing data cleared")
                }
            }
        }
        container.addView(clear, LinearLayout.LayoutParams(MATCH, dp(44)))

        container.addView(sectionLabel("About"))
        container.addView(TextView(this).apply {
            text = "AMz Browser 2.0.0-rust.1\nRust core + Android WebView\nNo ads, analytics or extra permissions."
            textSize = 12f
            setTextColor(colorTextSecondary())
            setPadding(0, 0, 0, dp(8))
        })
        showPanel(AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(ScrollView(this).apply { addView(container) })
            .setNegativeButton("Close", null)
        )
    }

    private fun showFind() {
        val webView = activeWebView() ?: return
        val input = EditText(this).apply {
            hint = "Find in page"
            setSingleLine(true)
            setTextColor(colorText())
            setHintTextColor(colorTextSecondary())
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        row.addView(input)
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        buttons.addView(smallButton("Find") {
            val query = input.text.toString()
            if (query.isNotBlank()) webView.findAllAsync(query)
        })
        buttons.addView(smallButton("Previous") {
            if (input.text.isNotBlank()) webView.findNext(false)
        })
        buttons.addView(smallButton("Next") {
            if (input.text.isNotBlank()) webView.findNext(true)
        })
        buttons.addView(smallButton("Clear") { webView.clearMatches() })
        row.addView(buttons)
        showPanel(AlertDialog.Builder(this)
            .setTitle("Find in page")
            .setView(row)
            .setNegativeButton("Close", null)
        )
    }

    private fun toggleBookmark() {
        val url = currentUrl()
        if (url.isBlank()) {
            toast("Open a page first")
            return
        }
        val added = RustApi.toggleBookmark(currentTitle(), url)
        refreshState()
        toast(if (added) "Bookmark added" else "Bookmark removed")
        refreshHome()
    }

    private fun toggleReader() {
        val webView = activeWebView() ?: return
        webView.evaluateJavascript(ShieldScript.READER) { value ->
            val enabled = value?.contains("enabled") == true
            val tab = currentTab() ?: return@evaluateJavascript
            RustApi.tabUpdate(tab.id, reader = enabled, save = true)
            refreshState()
            toast(if (enabled) "Reader mode on" else "Reader mode off")
        }
    }

    private fun toggleDesktop() {
        val tab = currentTab() ?: return
        val next = !tab.desktopMode
        RustApi.tabUpdate(tab.id, desktop = next, save = true)
        hostTabs[tab.id]?.let { hostTab ->
            destroyWebView(hostTab)
            hostTab.loaded = false
        }
        refreshState()
        showActiveTab()
        toast(if (next) "Desktop mode on" else "Mobile mode on")
    }

    private fun shareCurrent() {
        val url = currentUrl()
        if (url.isBlank()) {
            toast("Open a page first")
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
        }
        runCatching { startActivity(Intent.createChooser(intent, "Share link")) }
            .onFailure { toast("No app can share this link") }
    }

    // --------------------------------------------------------- helpers

    private fun updateSetting(key: String, value: Any) {
        val settings: RustSettings = runCatching { RustApi.setSetting(key, value) }.getOrElse {
            toast("Setting could not be saved")
            return
        }
        state = state.copy(settings = settings)
        refreshChrome()
    }

    private fun applyTextZoom() {
        hostTabs.values.forEach { hostTab ->
            hostTab.webView?.settings?.textZoom = state.settings.textZoom
        }
    }

    /**
     * Only one browser panel is visible at a time. Panels reopen themselves
     * after mutations (remove bookmark, clear history), so replacing the old
     * dialog prevents stale copies from stacking underneath the new one.
     */
    private fun showPanel(builder: AlertDialog.Builder): AlertDialog {
        activePanel?.dismiss()
        val dialog = builder.create()
        activePanel = dialog
        dialog.setOnDismissListener { if (activePanel === dialog) activePanel = null }
        dialog.show()
        return dialog
    }

    private fun dismissPanel() {
        val dialog = activePanel
        activePanel = null
        dialog?.dismiss()
    }

    private fun confirm(title: String, message: String, action: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Continue") { _, _ -> action() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun currentUrl(): String =
        activeWebView()?.url?.takeIf { it.isNotBlank() && it != "about:blank" }
            ?: currentTab()?.url.orEmpty()

    /** Only web links may enter the WebView from outside the app. */
    private fun webUrlOrNull(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val scheme = runCatching { Uri.parse(raw).scheme?.lowercase(Locale.US) }.getOrNull()
        return if (scheme == "http" || scheme == "https") raw else null
    }

    private fun currentTitle(): String =
        activeWebView()?.title?.takeIf { it.isNotBlank() }
            ?: currentTab()?.title?.takeIf { it.isNotBlank() }
            ?: "AMz Browser"

    private fun engineLabel(engine: String): String = when (engine) {
        "DUCKDUCKGO" -> "DuckDuckGo"
        "BING" -> "Bing"
        else -> "Google"
    }

    private fun themeLabel(theme: String): String = when (theme) {
        "LIGHT" -> "Light"
        "DARK" -> "Dark"
        else -> "Auto"
    }

    private fun warmShield() {
        if (!shieldWarmStarted.compareAndSet(false, true)) return
        Thread {
            runCatching { RustApi.refreshShield() }
            runOnUiThread {
                if (!uiAlive()) return@runOnUiThread
                refreshState()
                refreshHome()
            }
        }.start()
    }

    private fun showFatal(failure: Throwable) {
        val text = TextView(this).apply {
            setPadding(dp(24), dp(48), dp(24), dp(24))
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.BLACK)
            this.text = "AMz Browser could not start its Rust core.\n\n" +
                (failure.message ?: failure.javaClass.simpleName) +
                "\n\nPlease reinstall the APK."
        }
        setContentView(text)
    }

    private fun applySystemBars() {
        window.statusBarColor = if (dark) colorBg() else colorSurface()
        window.navigationBarColor = colorSurface()
        var flags = window.decorView.systemUiVisibility
        flags = if (dark) {
            flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        } else {
            flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags = if (dark) {
                flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            } else {
                flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
        }
        window.decorView.systemUiVisibility = flags
    }

    private fun resolveDark(settings: RustSettings): Boolean = when (settings.themeMode) {
        "DARK" -> true
        "LIGHT" -> false
        else -> (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    private fun uiAlive(): Boolean = !isFinishing && !isDestroyed

    private fun toast(message: String) {
        runOnUiThread {
            if (!uiAlive()) return@runOnUiThread
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun hideKeyboard() {
        runCatching {
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow((omnibox ?: return).windowToken, 0)
        }
    }

    private fun textButton(label: String, size: Float): TextView = TextView(this).apply {
        text = label
        textSize = size
        gravity = Gravity.CENTER
        setTextColor(colorText())
        background = rounded(Color.TRANSPARENT, 12f)
        setPadding(dp(4), 0, dp(4), 0)
    }

    private fun bottomButton(label: String, action: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 12f
        gravity = Gravity.CENTER
        setTextColor(colorTextSecondary())
        background = rounded(Color.TRANSPARENT, 12f)
        setOnClickListener { action() }
    }

    private fun smallButton(label: String, action: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 12f
        setOnClickListener { action() }
        setPadding(dp(8), 0, dp(8), 0)
    }

    private fun settingSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit): Switch =
        Switch(this).apply {
            text = label
            textSize = 14f
            setTextColor(colorText())
            isChecked = checked
            setOnCheckedChangeListener { _, value -> onChange(value) }
        }

    private fun emptyLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(colorTextSecondary())
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(24), dp(12), dp(24))
    }

    private fun hostOf(url: String): String? = BrowserWebViewClient.hostOf(url)

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_073_741_824 -> String.format(Locale.US, "%.2f GB", bytes / 1_073_741_824.0)
        bytes >= 1_048_576 -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun rounded(color: Int, radiusDp: Float): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp.toInt()).toFloat()
        setColor(color)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun colorBg(): Int = if (dark) 0xFF070B12.toInt() else 0xFFF4F7FB.toInt()

    private fun colorSurface(): Int = if (dark) 0xFF0D1522.toInt() else 0xFFFFFFFF.toInt()

    private fun colorSurfaceRaised(): Int = if (dark) 0xFF172233.toInt() else 0xFFEAF0F7.toInt()

    private fun colorText(): Int = if (dark) 0xFFF5F7FA.toInt() else 0xFF111827.toInt()

    private fun colorTextSecondary(): Int = if (dark) 0xFF9AA7B8.toInt() else 0xFF5B6B80.toInt()

    private fun colorAccent(): Int {
        val configured = state.settings.accentHex.toInt()
        return if (configured != 0) configured else 0xFF0A84FF.toInt()
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private const val PRIVATE_PROFILE = "amz-private"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val EXTERNAL_SCHEMES = setOf("intent", "market", "tel", "mailto", "sms", "geo")
        private val shieldWarmStarted = AtomicBoolean(false)
    }
}
