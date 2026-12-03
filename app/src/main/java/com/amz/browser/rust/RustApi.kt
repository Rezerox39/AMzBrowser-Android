package com.amz.browser.rust

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class RustSettings(
    val userName: String,
    val setupDone: Boolean,
    val themeMode: String,
    val accentHex: Long,
    val glassBlur: Boolean,
    val gyroTilt: Boolean,
    val animSpeed: String,
    val adShield: Boolean,
    val httpsOnly: Boolean,
    val searchEngine: String,
    val textZoom: Int,
    val cardResultsBeta: Boolean,
    val searchSuggestions: Boolean,
    val desktopMode: Boolean,
    val shieldDisabledHosts: Set<String>,
)

data class RustBookmark(val title: String, val url: String, val createdAt: Long)

data class RustHistory(val title: String, val url: String, val visitedAt: Long)

data class RustTab(
    val id: String,
    val title: String,
    val url: String,
    val isPrivate: Boolean,
    val desktopMode: Boolean,
    val readerMode: Boolean,
    val createdAt: Long,
)

data class RustShieldStats(val adsBlocked: Long, val popupsStopped: Long, val redirectsStopped: Long)

data class BrowserState(
    val settings: RustSettings,
    val bookmarks: List<RustBookmark>,
    val history: List<RustHistory>,
    val tabs: List<RustTab>,
    val activeTabId: String,
    val shieldStats: RustShieldStats,
    val blocklistSize: Int,
    val shieldUpdatedAt: Long,
)

data class ResolveResult(val url: String, val isSearch: Boolean)

data class NavigationDecision(
    val action: String,
    val url: String,
    val reason: String,
    val hasGesture: Boolean,
)

class RustApiException(message: String) : IllegalStateException(message)

/**
 * Typed facade over the Rust core. No Android UI or WebView types cross this
 * boundary; every call is a compact JSON command.
 */
object RustApi {

    @Volatile
    private var initialized = false

    @Synchronized
    fun initialize(context: Context): BrowserState {
        val dataDir = File(context.filesDir, "rust-core").apply { mkdirs() }
        val stateFile = File(dataDir, "browser-state.json")
        // A v1.0.16 install has the old DataStore snapshot but no Rust state.
        val legacy = if (stateFile.exists()) null else LegacyImport.read(context)
        val blocklist = context.assets.open("blocklist_hosts.txt").bufferedReader().use { it.readText() }
        val response = raw(
            JSONObject()
                .put("cmd", "init")
                .put("dataDir", dataDir.absolutePath)
                .put("blocklist", blocklist)
        )
        ensureOk(response)
        initialized = true
        if (legacy != null) {
            runCatching { LegacyImport.apply(legacy) }
            return runCatching { state() }.getOrElse { parseState(response) }
        }
        return parseState(response)
    }

    fun state(): BrowserState = parseState(ensureOk(raw(JSONObject().put("cmd", "state"))))

    fun resolve(input: String, settings: RustSettings): ResolveResult {
        val response = ensureOk(
            raw(
                JSONObject()
                    .put("cmd", "resolve")
                    .put("input", input)
                    .put("engine", settings.searchEngine)
                    .put("httpsOnly", settings.httpsOnly)
            )
        )
        return ResolveResult(response.optString("url"), response.optBoolean("search"))
    }

    fun navigation(
        url: String,
        isMain: Boolean,
        hasGesture: Boolean,
        isRedirect: Boolean,
        currentHost: String?,
        pageUrl: String?,
    ): NavigationDecision {
        val response = ensureOk(
            raw(
                JSONObject()
                    .put("cmd", "navigation")
                    .put("url", url)
                    .put("isMain", isMain)
                    .put("hasGesture", hasGesture)
                    .put("isRedirect", isRedirect)
                    .put("currentHost", currentHost.orEmpty())
                    .put("pageUrl", pageUrl.orEmpty())
            )
        )
        return NavigationDecision(
            action = response.optString("action", "allow"),
            url = response.optString("url", url),
            reason = response.optString("reason"),
            hasGesture = response.optBoolean("hasGesture", hasGesture),
        )
    }

    fun shieldRequest(url: String, pageUrl: String?): Boolean {
        val response = ensureOk(
            raw(
                JSONObject()
                    .put("cmd", "shieldRequest")
                    .put("url", url)
                    .put("pageUrl", pageUrl.orEmpty())
            )
        )
        return response.optBoolean("block")
    }

    fun shieldInc(ads: Int = 0, popups: Int = 0, redirects: Int = 0): RustShieldStats {
        val response = ensureOk(
            raw(
                JSONObject()
                    .put("cmd", "shieldInc")
                    .put("ads", ads)
                    .put("popups", popups)
                    .put("redirects", redirects)
            )
        )
        return parseShieldStats(response.getJSONObject("shieldStats"))
    }

    fun recordHistory(title: String, url: String) {
        ensureOk(
            raw(
                JSONObject()
                    .put("cmd", "recordHistory")
                    .put("title", title)
                    .put("url", url)
            )
        )
    }

    fun toggleBookmark(title: String, url: String): Boolean {
        val response = ensureOk(
            raw(
                JSONObject()
                    .put("cmd", "toggleBookmark")
                    .put("title", title)
                    .put("url", url)
            )
        )
        return response.optBoolean("added")
    }

    fun removeBookmark(url: String) {
        ensureOk(raw(JSONObject().put("cmd", "removeBookmark").put("url", url)))
    }

    fun clearHistory() {
        ensureOk(raw(JSONObject().put("cmd", "clearHistory")))
    }

    fun clearBookmarks() {
        ensureOk(raw(JSONObject().put("cmd", "clearBookmarks")))
    }

    fun clearBrowsingData(): BrowserState =
        parseState(ensureOk(raw(JSONObject().put("cmd", "clearBrowsingData"))))

    fun tabNew(url: String = "", private: Boolean = false): BrowserState {
        val response = ensureOk(
            raw(
                JSONObject()
                    .put("cmd", "tabNew")
                    .put("url", url)
                    .put("private", private)
            )
        )
        return stateAfterTabMutation(response)
    }

    fun tabClose(id: String): BrowserState {
        val response = ensureOk(
            raw(JSONObject().put("cmd", "tabClose").put("id", id))
        )
        return stateAfterTabMutation(response)
    }

    fun tabSelect(id: String): BrowserState {
        val response = ensureOk(
            raw(JSONObject().put("cmd", "tabSelect").put("id", id))
        )
        return stateAfterTabMutation(response)
    }

    fun tabUpdate(
        id: String,
        title: String? = null,
        url: String? = null,
        desktop: Boolean? = null,
        reader: Boolean? = null,
        save: Boolean = true,
    ) {
        val request = JSONObject().put("cmd", "tabUpdate").put("id", id).put("save", save)
        if (title != null) request.put("title", title)
        if (url != null) request.put("url", url)
        if (desktop != null) request.put("desktop", desktop)
        if (reader != null) request.put("reader", reader)
        ensureOk(raw(request))
    }

    fun setSetting(key: String, value: Any): RustSettings {
        val response = ensureOk(
            raw(
                JSONObject()
                    .put("cmd", "setSetting")
                    .put("key", key)
                    .put("value", value)
            )
        )
        return parseSettings(response.getJSONObject("settings"))
    }

    /** One-shot import of a v1.0.16 snapshot; see [LegacyImport]. */
    fun importLegacy(
        settings: JSONObject,
        bookmarks: JSONArray,
        history: JSONArray,
        tabs: JSONArray,
        ads: Int,
        popups: Int,
        redirects: Int,
    ): BrowserState {
        val request = JSONObject()
            .put("cmd", "importLegacy")
            .put("settings", settings)
            .put("ads", ads)
            .put("popups", popups)
            .put("redirects", redirects)
        if (bookmarks.length() > 0) request.put("bookmarks", bookmarks)
        if (history.length() > 0) request.put("history", history)
        if (tabs.length() > 0) request.put("tabs", tabs)
        return parseState(ensureOk(raw(request)))
    }

    fun suggest(query: String, engine: String): List<String> {
        val response = ensureOk(
            raw(
                JSONObject()
                    .put("cmd", "suggest")
                    .put("query", query)
                    .put("engine", engine)
            )
        )
        val array = response.optJSONArray("suggestions") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val text = array.optString(index).trim()
                if (text.isNotEmpty()) add(text)
            }
        }
    }

    fun refreshShield(): ShieldRefresh {
        val response = ensureOk(raw(JSONObject().put("cmd", "shieldRefresh")))
        return ShieldRefresh(
            refreshed = response.optBoolean("refreshed"),
            count = response.optInt("count"),
            reason = response.optString("reason"),
            updatedAt = response.optLong("shieldUpdatedAt"),
        )
    }

    data class ShieldRefresh(
        val refreshed: Boolean,
        val count: Int,
        val reason: String,
        val updatedAt: Long,
    )

    private fun stateAfterTabMutation(response: JSONObject): BrowserState {
        val state = raw(JSONObject().put("cmd", "state"))
        ensureOk(state)
        return parseState(state)
    }

    private fun raw(request: JSONObject): JSONObject {
        if (!initialized && request.optString("cmd") != "init") {
            throw RustApiException("Rust core is not initialized")
        }
        val text = RustBridge.dispatch(request.toString())
        return try {
            JSONObject(text)
        } catch (failure: Exception) {
            throw RustApiException("Rust core returned invalid JSON: ${failure.message}")
        }
    }

    private fun ensureOk(response: JSONObject): JSONObject {
        if (!response.optBoolean("ok")) {
            throw RustApiException(response.optString("error", "Rust core call failed"))
        }
        return response
    }

    private fun parseState(json: JSONObject): BrowserState {
        val settings = parseSettings(json.getJSONObject("settings"))
        val bookmarks = mutableListOf<RustBookmark>()
        val bookmarkArray = json.optJSONArray("bookmarks") ?: JSONArray()
        for (index in 0 until bookmarkArray.length()) {
            val item = bookmarkArray.optJSONObject(index) ?: continue
            val url = item.optString("url")
            if (url.isNotEmpty()) {
                bookmarks += RustBookmark(
                    title = item.optString("title", url),
                    url = url,
                    createdAt = item.optLong("created_at"),
                )
            }
        }
        val history = mutableListOf<RustHistory>()
        val historyArray = json.optJSONArray("history") ?: JSONArray()
        for (index in 0 until historyArray.length()) {
            val item = historyArray.optJSONObject(index) ?: continue
            val url = item.optString("url")
            if (url.isNotEmpty()) {
                history += RustHistory(
                    title = item.optString("title", url),
                    url = url,
                    visitedAt = item.optLong("visited_at"),
                )
            }
        }
        val tabs = mutableListOf<RustTab>()
        val tabArray = json.optJSONArray("tabs") ?: JSONArray()
        for (index in 0 until tabArray.length()) {
            val item = tabArray.optJSONObject(index) ?: continue
            val id = item.optString("id")
            if (id.isNotEmpty()) {
                tabs += RustTab(
                    id = id,
                    title = item.optString("title", "Start Page"),
                    url = item.optString("url"),
                    isPrivate = item.optBoolean("is_private"),
                    desktopMode = item.optBoolean("desktop_mode"),
                    readerMode = item.optBoolean("reader_mode"),
                    createdAt = item.optLong("created_at"),
                )
            }
        }
        val activeTabId = json.optString("activeTabId").ifEmpty { tabs.firstOrNull()?.id.orEmpty() }
        return BrowserState(
            settings = settings,
            bookmarks = bookmarks,
            history = history,
            tabs = tabs,
            activeTabId = activeTabId,
            shieldStats = parseShieldStats(json.getJSONObject("shieldStats")),
            blocklistSize = json.optInt("blocklistSize"),
            shieldUpdatedAt = json.optLong("shieldUpdatedAt"),
        )
    }

    private fun parseSettings(json: JSONObject): RustSettings {
        val disabled = mutableSetOf<String>()
        val disabledArray = json.optJSONArray("shield_disabled_hosts") ?: JSONArray()
        for (index in 0 until disabledArray.length()) {
            val host = disabledArray.optString(index).trim().lowercase()
            if (host.isNotEmpty()) disabled += host
        }
        return RustSettings(
            userName = json.optString("user_name"),
            setupDone = json.optBoolean("setup_done"),
            themeMode = json.optString("theme_mode", "AUTO"),
            accentHex = json.optLong("accent_hex", 0xFF0A84FFL),
            glassBlur = json.optBoolean("glass_blur"),
            gyroTilt = json.optBoolean("gyro_tilt"),
            animSpeed = json.optString("anim_speed", "FLUID"),
            adShield = json.optBoolean("ad_shield", true),
            httpsOnly = json.optBoolean("https_only", true),
            searchEngine = json.optString("search_engine", "GOOGLE"),
            textZoom = json.optInt("text_zoom", 100),
            cardResultsBeta = json.optBoolean("card_results_beta"),
            searchSuggestions = json.optBoolean("search_suggestions", true),
            desktopMode = json.optBoolean("desktop_mode"),
            shieldDisabledHosts = disabled,
        )
    }

    private fun parseShieldStats(json: JSONObject): RustShieldStats =
        RustShieldStats(
            adsBlocked = json.optLong("ads_blocked"),
            popupsStopped = json.optLong("popups_stopped"),
            redirectsStopped = json.optLong("redirects_stopped"),
        )
}
