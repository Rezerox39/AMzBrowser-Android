package com.amz.browser.rust

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * One-time import of the v1.0.16 DataStore snapshot. The old app stored its
 * settings, bookmarks, history and persisted tabs as JSON strings inside
 * `amz_browser_prefs`. Nothing here deletes that snapshot, so a user can still
 * roll back to 1.0.16 without losing data.
 */
object LegacyImport {

    private const val PREFS_NAME = "amz_browser_prefs"

    private val USER_NAME = stringPreferencesKey("user_name")
    private val SETUP_DONE = booleanPreferencesKey("setup_done")
    private val THEME_MODE = stringPreferencesKey("theme_mode")
    private val ACCENT_HEX = longPreferencesKey("accent_hex")
    private val GLASS_BLUR = booleanPreferencesKey("glass_blur")
    private val GYRO_TILT = booleanPreferencesKey("gyro_tilt")
    private val ANIM_SPEED = stringPreferencesKey("anim_speed")
    private val AD_SHIELD = booleanPreferencesKey("ad_shield")
    private val HTTPS_ONLY = booleanPreferencesKey("https_only")
    private val SEARCH_ENGINE = stringPreferencesKey("search_engine")
    private val TEXT_ZOOM = intPreferencesKey("text_zoom")
    private val CARD_BETA = booleanPreferencesKey("card_results_beta")
    private val SEARCH_SUGGESTIONS = booleanPreferencesKey("search_suggestions")
    private val SHIELD_DISABLED_HOSTS = stringPreferencesKey("shield_disabled_hosts")
    private val ADS_BLOCKED = intPreferencesKey("ads_blocked")
    private val POPUPS_STOPPED = intPreferencesKey("popups_stopped")
    private val REDIRECTS_STOPPED = intPreferencesKey("redirects_stopped")
    private val BOOKMARKS_JSON = stringPreferencesKey("bookmarks_json")
    private val HISTORY_JSON = stringPreferencesKey("history_json")
    private val TABS_JSON = stringPreferencesKey("tabs_json")

    /** @return null when the user never ran v1.0.16 on this device. */
    fun read(context: Context): Preferences? {
        val file = context.preferencesDataStoreFile(PREFS_NAME)
        if (!file.exists()) return null
        return runCatching {
            runBlocking(Dispatchers.IO) {
                PreferenceDataStoreFactory.create(produceFile = { file }).data.first()
            }
        }.getOrNull()
    }

    /**
     * Sends the snapshot to the Rust core as one command. The old lists already
     * use the Rust order (newest first), and the last saved tab was the active
     * tab in v1.0.16, so the payload is translated field-for-field.
     */
    fun apply(prefs: Preferences): BrowserState {
        val settings = JSONObject()
        prefs[USER_NAME]?.let { settings.put("userName", it) }
        prefs[SETUP_DONE]?.let { settings.put("setupDone", it) }
        prefs[THEME_MODE]?.let { settings.put("themeMode", it) }
        prefs[ACCENT_HEX]?.let { settings.put("accentHex", it) }
        prefs[GLASS_BLUR]?.let { settings.put("glassBlur", it) }
        prefs[GYRO_TILT]?.let { settings.put("gyroTilt", it) }
        prefs[ANIM_SPEED]?.let { settings.put("animSpeed", it) }
        prefs[AD_SHIELD]?.let { settings.put("adShield", it) }
        prefs[HTTPS_ONLY]?.let { settings.put("httpsOnly", it) }
        prefs[SEARCH_ENGINE]?.let { settings.put("searchEngine", it) }
        prefs[TEXT_ZOOM]?.let { settings.put("textZoom", it) }
        prefs[CARD_BETA]?.let { settings.put("cardResultsBeta", it) }
        prefs[SEARCH_SUGGESTIONS]?.let { settings.put("searchSuggestions", it) }
        prefs[SHIELD_DISABLED_HOSTS]?.let { raw ->
            val hosts = raw.split(',')
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
            settings.put("shieldDisabledHosts", JSONArray(hosts))
        }

        return RustApi.importLegacy(
            settings = settings,
            bookmarks = entries(prefs[BOOKMARKS_JSON], "created_at", "createdAt"),
            history = entries(prefs[HISTORY_JSON], "visited_at", "visitedAt"),
            tabs = entries(prefs[TABS_JSON], null, null),
            ads = prefs[ADS_BLOCKED] ?: 0,
            popups = prefs[POPUPS_STOPPED] ?: 0,
            redirects = prefs[REDIRECTS_STOPPED] ?: 0,
        )
    }

    /**
     * Old entries were serialized with kotlinx.serialization names such as
     * `createdAt`; the Rust schema uses `created_at`. Accept both so a partial
     * or future snapshot still imports.
     */
    private fun entries(raw: String?, timestamp: String?, camelTimestamp: String?): JSONArray {
        if (raw.isNullOrBlank()) return JSONArray()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return JSONArray()
        val result = JSONArray()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val url = item.optString("url").trim()
            if (url.isEmpty()) continue
            val entry = JSONObject()
                .put("url", url)
                .put("title", item.optString("title").trim())
            if (timestamp != null) {
                val time = when {
                    item.has(timestamp) -> item.optLong(timestamp)
                    camelTimestamp != null && item.has(camelTimestamp) ->
                        item.optLong(camelTimestamp)
                    else -> 0L
                }
                if (time > 0L) entry.put(timestamp, time)
            }
            result.put(entry)
        }
        return result
    }
}
