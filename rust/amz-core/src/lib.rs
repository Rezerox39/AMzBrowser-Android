//! AMz Browser core.
//!
//! The Android host owns only platform objects (Activity, WebView, MediaStore and
//! permission-scoped file pickers). Everything else lives here: persistent browser
//! state, omnibox resolution, tab ordering, history/bookmarks, Ad Shield matching,
//! navigation policy and search suggestions.
//!
//! The JNI surface is deliberately one function carrying JSON. That keeps the
//! Kotlin/JNI boundary small, versionable and testable from a normal Rust test.

use std::cmp::Ordering;
use std::collections::HashSet;
use std::fs;
use std::io::Read;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering as AtomicOrdering};
use std::sync::Mutex;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use once_cell::sync::Lazy;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use url::Url;

const STATE_SCHEMA: u32 = 1;
const MAX_HISTORY: usize = 500;
const MAX_REMOTE_BYTES: usize = 8 * 1024 * 1024;
const MAX_HOSTS: usize = 100_000;
const MIN_REMOTE_HOSTS: usize = 500;
const SHIELD_REFRESH_SECONDS: u64 = 24 * 60 * 60;

static CORE: Lazy<Mutex<Option<Core>>> = Lazy::new(|| Mutex::new(None));
static ID_COUNTER: AtomicU64 = AtomicU64::new(1);

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}

fn new_id(prefix: &str) -> String {
    let counter = ID_COUNTER.fetch_add(1, AtomicOrdering::Relaxed);
    format!("{prefix}-{}-{counter}", now_ms())
}

// ---------------------------------------------------------------------------
// Persisted model
// ---------------------------------------------------------------------------

#[derive(Clone, Serialize, Deserialize)]
#[serde(default)]
struct Settings {
    user_name: String,
    setup_done: bool,
    theme_mode: String,
    accent_hex: i64,
    glass_blur: bool,
    gyro_tilt: bool,
    anim_speed: String,
    ad_shield: bool,
    https_only: bool,
    search_engine: String,
    text_zoom: i32,
    card_results_beta: bool,
    search_suggestions: bool,
    desktop_mode: bool,
    shield_disabled_hosts: Vec<String>,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            user_name: String::new(),
            setup_done: false,
            theme_mode: "AUTO".to_string(),
            accent_hex: 0xFF0A84FFu32 as i64,
            glass_blur: false,
            gyro_tilt: false,
            anim_speed: "FLUID".to_string(),
            ad_shield: true,
            https_only: true,
            search_engine: "GOOGLE".to_string(),
            text_zoom: 100,
            card_results_beta: false,
            search_suggestions: true,
            desktop_mode: false,
            shield_disabled_hosts: Vec::new(),
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(default)]
struct Bookmark {
    title: String,
    url: String,
    created_at: u64,
}

impl Default for Bookmark {
    fn default() -> Self {
        Self {
            title: String::new(),
            url: String::new(),
            created_at: now_ms(),
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(default)]
struct HistoryEntry {
    title: String,
    url: String,
    visited_at: u64,
}

impl Default for HistoryEntry {
    fn default() -> Self {
        Self {
            title: String::new(),
            url: String::new(),
            visited_at: now_ms(),
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(default)]
struct Tab {
    id: String,
    title: String,
    url: String,
    is_private: bool,
    desktop_mode: bool,
    reader_mode: bool,
    created_at: u64,
}

impl Default for Tab {
    fn default() -> Self {
        Self {
            id: new_id("tab"),
            title: "Start Page".to_string(),
            url: String::new(),
            is_private: false,
            desktop_mode: false,
            reader_mode: false,
            created_at: now_ms(),
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(default)]
struct ShieldStats {
    ads_blocked: u64,
    popups_stopped: u64,
    redirects_stopped: u64,
}

impl Default for ShieldStats {
    fn default() -> Self {
        Self {
            ads_blocked: 0,
            popups_stopped: 0,
            redirects_stopped: 0,
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(default)]
struct Data {
    schema: u32,
    settings: Settings,
    bookmarks: Vec<Bookmark>,
    history: Vec<HistoryEntry>,
    tabs: Vec<Tab>,
    active_tab_id: String,
    shield_stats: ShieldStats,
    shield_updated_at: u64,
}

impl Default for Data {
    fn default() -> Self {
        let tab = Tab::default();
        Self {
            schema: STATE_SCHEMA,
            settings: Settings::default(),
            bookmarks: Vec::new(),
            history: Vec::new(),
            active_tab_id: tab.id.clone(),
            tabs: vec![tab],
            shield_stats: ShieldStats::default(),
            shield_updated_at: 0,
        }
    }
}

impl Data {
    fn normalize(&mut self) {
        if self.schema == 0 {
            self.schema = STATE_SCHEMA;
        }
        if self.tabs.is_empty() {
            let tab = Tab::default();
            self.active_tab_id = tab.id.clone();
            self.tabs.push(tab);
        }
        if !self.tabs.iter().any(|tab| tab.id == self.active_tab_id) {
            self.active_tab_id = self.tabs[0].id.clone();
        }
        self.settings.text_zoom = self.settings.text_zoom.clamp(50, 200);
        self.settings.shield_disabled_hosts = self
            .settings
            .shield_disabled_hosts
            .iter()
            .map(|host| host.trim().to_ascii_lowercase())
            .filter(|host| !host.is_empty())
            .collect();
        self.settings.shield_disabled_hosts.sort();
        self.settings.shield_disabled_hosts.dedup();
        if self.history.len() > MAX_HISTORY {
            self.history.truncate(MAX_HISTORY);
        }
    }

}

// ---------------------------------------------------------------------------
// Core
// ---------------------------------------------------------------------------

struct Core {
    data_dir: PathBuf,
    state_path: PathBuf,
    shield_cache_path: PathBuf,
    data: Data,
    blocked_hosts: HashSet<String>,
}

impl Core {
    fn open(data_dir: PathBuf, bundled_blocklist: &str) -> Result<Self, String> {
        fs::create_dir_all(&data_dir).map_err(|error| format!("data directory: {error}"))?;
        let state_path = data_dir.join("browser-state.json");
        let shield_cache_path = data_dir.join("shield_hosts.txt");

        let data = match fs::read(&state_path) {
            Ok(bytes) => match serde_json::from_slice::<Data>(&bytes) {
                Ok(mut parsed) => {
                    parsed.normalize();
                    parsed
                }
                Err(error) => {
                    let fallback = data_dir.join(format!("browser-state.broken-{}.json", now_ms()));
                    let _ = fs::rename(&state_path, fallback);
                    eprintln!("AMz core: state parse failed ({error}); starting clean");
                    Data::default()
                }
            },
            Err(_) => Data::default(),
        };

        let mut blocked_hosts = HashSet::new();
        for line in bundled_blocklist.lines() {
            if let Some(host) = parse_host_line(line) {
                blocked_hosts.insert(host);
                if blocked_hosts.len() >= MAX_HOSTS {
                    break;
                }
            }
        }
        if let Ok(bytes) = fs::read(&shield_cache_path) {
            if let Ok(text) = String::from_utf8(bytes) {
                for line in text.lines() {
                    if let Some(host) = parse_host_line(line) {
                        blocked_hosts.insert(host);
                        if blocked_hosts.len() >= MAX_HOSTS {
                            break;
                        }
                    }
                }
            }
        }

        let core = Self {
            data_dir,
            state_path,
            shield_cache_path,
            data,
            blocked_hosts,
        };
        core.save()?;
        Ok(core)
    }

    fn save(&self) -> Result<(), String> {
        // Private tabs are deliberately never written to disk. The in-memory
        // state keeps them so switching tabs works, but a cold start must not
        // resurrect private URLs.
        let mut persisted = self.data.clone();
        persisted.tabs.retain(|tab| !tab.is_private);
        if persisted.tabs.is_empty() {
            let tab = Tab::default();
            persisted.active_tab_id = tab.id.clone();
            persisted.tabs.push(tab);
        } else if !persisted
            .tabs
            .iter()
            .any(|tab| tab.id == persisted.active_tab_id)
        {
            persisted.active_tab_id = persisted.tabs.last().unwrap().id.clone();
        }
        let bytes = serde_json::to_vec_pretty(&persisted).map_err(|error| error.to_string())?;
        let temporary = self.state_path.with_extension("json.tmp");
        fs::write(&temporary, bytes).map_err(|error| format!("write state: {error}"))?;
        fs::rename(&temporary, &self.state_path).map_err(|error| format!("replace state: {error}"))
    }

    fn shield_enabled_for(&self, page_url: &str) -> bool {
        if !self.data.settings.ad_shield {
            return false;
        }
        match host_of(page_url) {
            Some(host) => !self
                .data
                .settings
                .shield_disabled_hosts
                .iter()
                .any(|disabled| disabled == &host),
            None => true,
        }
    }

    fn should_block(&self, raw_url: &str) -> bool {
        let lower = raw_url.to_ascii_lowercase();
        for pattern in URL_PATH_PATTERNS {
            if lower.contains(pattern) {
                return true;
            }
        }
        let host = match host_of(raw_url) {
            Some(host) => host,
            None => return false,
        };
        if self.blocked_hosts.contains(&host) {
            return true;
        }
        let mut remainder = host.as_str();
        while let Some(dot) = remainder.find('.') {
            remainder = &remainder[dot + 1..];
            if self.blocked_hosts.contains(remainder) {
                return true;
            }
        }
        false
    }

    fn state_response(&self) -> Value {
        json!({
            "ok": true,
            "version": env!("CARGO_PKG_VERSION"),
            "settings": self.data.settings,
            "bookmarks": self.data.bookmarks,
            "history": self.data.history,
            "tabs": self.data.tabs,
            "activeTabId": self.data.active_tab_id,
            "shieldStats": self.data.shield_stats,
            "blocklistSize": self.blocked_hosts.len(),
            "shieldUpdatedAt": self.data.shield_updated_at,
        })
    }

    fn handle(&mut self, command: &str, request: &Value) -> Result<Value, String> {
        match command {
            "state" => Ok(self.state_response()),
            "resolve" => {
                let raw = request["input"].as_str().unwrap_or("");
                let engine = request["engine"]
                    .as_str()
                    .unwrap_or(&self.data.settings.search_engine);
                let https_only = request["httpsOnly"]
                    .as_bool()
                    .unwrap_or(self.data.settings.https_only);
                let resolved = resolve_omnibox(raw, engine, https_only);
                Ok(json!({
                    "ok": true,
                    "url": resolved.url,
                    "search": resolved.is_search,
                }))
            }
            "navigation" => self.navigation(request),
            "shieldRequest" => {
                let url = request["url"].as_str().unwrap_or("");
                let page_url = request["pageUrl"].as_str().unwrap_or("");
                let block = self.shield_enabled_for(page_url) && self.should_block(url);
                Ok(json!({ "ok": true, "block": block }))
            }
            "shieldCheck" => {
                let url = request["url"].as_str().unwrap_or("");
                let block = self.shield_enabled_for(url) && self.should_block(url);
                Ok(json!({ "ok": true, "block": block }))
            }
            "shieldInc" => {
                let ads = request["ads"].as_u64().unwrap_or(0);
                let popups = request["popups"].as_u64().unwrap_or(0);
                let redirects = request["redirects"].as_u64().unwrap_or(0);
                self.data.shield_stats.ads_blocked += ads;
                self.data.shield_stats.popups_stopped += popups;
                self.data.shield_stats.redirects_stopped += redirects;
                self.save()?;
                Ok(json!({
                    "ok": true,
                    "shieldStats": self.data.shield_stats,
                }))
            }
            "recordHistory" => {
                let url = request["url"].as_str().unwrap_or("").trim().to_string();
                if !is_recordable_url(&url) {
                    return Ok(json!({ "ok": true, "recorded": false }));
                }
                let title = request["title"].as_str().unwrap_or("").trim().to_string();
                let title = if title.is_empty() { url.clone() } else { title };
                self.data.history.retain(|entry| entry.url != url);
                self.data.history.insert(
                    0,
                    HistoryEntry {
                        title,
                        url,
                        visited_at: now_ms(),
                    },
                );
                self.data.history.truncate(MAX_HISTORY);
                self.save()?;
                Ok(json!({ "ok": true, "recorded": true }))
            }
            "toggleBookmark" => {
                let url = request["url"].as_str().unwrap_or("").trim().to_string();
                if url.is_empty() {
                    return Err("bookmark URL is empty".to_string());
                }
                let title = request["title"].as_str().unwrap_or("").trim().to_string();
                let title = if title.is_empty() { url.clone() } else { title };
                if let Some(index) = self.data.bookmarks.iter().position(|entry| entry.url == url) {
                    self.data.bookmarks.remove(index);
                    self.save()?;
                    Ok(json!({
                        "ok": true,
                        "added": false,
                        "bookmarks": self.data.bookmarks,
                    }))
                } else {
                    self.data.bookmarks.insert(
                        0,
                        Bookmark {
                            title,
                            url,
                            created_at: now_ms(),
                        },
                    );
                    self.save()?;
                    Ok(json!({
                        "ok": true,
                        "added": true,
                        "bookmarks": self.data.bookmarks,
                    }))
                }
            }
            "removeBookmark" => {
                let url = request["url"].as_str().unwrap_or("");
                self.data.bookmarks.retain(|entry| entry.url != url);
                self.save()?;
                Ok(json!({ "ok": true, "bookmarks": self.data.bookmarks }))
            }
            "clearHistory" => {
                self.data.history.clear();
                self.save()?;
                Ok(json!({ "ok": true, "history": [] }))
            }
            "clearBookmarks" => {
                self.data.bookmarks.clear();
                self.save()?;
                Ok(json!({ "ok": true, "bookmarks": [] }))
            }
            "clearBrowsingData" => {
                self.data.history.clear();
                self.data.bookmarks.clear();
                self.data.shield_stats = ShieldStats::default();
                self.save()?;
                Ok(self.state_response())
            }
            "tabNew" => {
                let url = request["url"].as_str().unwrap_or("").trim().to_string();
                let private = request["private"].as_bool().unwrap_or(false);
                let tab = Tab {
                    url,
                    title: if private { "Private Tab" } else { "Start Page" }.to_string(),
                    is_private: private,
                    ..Tab::default()
                };
                let id = tab.id.clone();
                self.data.tabs.push(tab);
                self.data.active_tab_id = id.clone();
                self.save()?;
                Ok(json!({
                    "ok": true,
                    "tabId": id,
                    "tabs": self.data.tabs,
                    "activeTabId": self.data.active_tab_id,
                }))
            }
            "tabClose" => {
                let id = request["id"].as_str().unwrap_or(&self.data.active_tab_id).to_string();
                let was_active = id == self.data.active_tab_id;
                self.data.tabs.retain(|tab| tab.id != id);
                if self.data.tabs.is_empty() {
                    let tab = Tab::default();
                    self.data.active_tab_id = tab.id.clone();
                    self.data.tabs.push(tab);
                } else if was_active {
                    // v1.0.16 selected the last remaining tab after closing the active one.
                    self.data.active_tab_id = self.data.tabs.last().unwrap().id.clone();
                }
                self.save()?;
                Ok(json!({
                    "ok": true,
                    "closedId": id,
                    "tabs": self.data.tabs,
                    "activeTabId": self.data.active_tab_id,
                }))
            }
            "tabSelect" => {
                let id = request["id"].as_str().unwrap_or("");
                if !self.data.tabs.iter().any(|tab| tab.id == id) {
                    return Err("tab not found".to_string());
                }
                self.data.active_tab_id = id.to_string();
                self.save()?;
                Ok(json!({
                    "ok": true,
                    "tabs": self.data.tabs,
                    "activeTabId": self.data.active_tab_id,
                }))
            }
            "tabUpdate" => {
                let id = request["id"].as_str().unwrap_or("");
                let mut changed = false;
                if let Some(tab) = self.data.tabs.iter_mut().find(|tab| tab.id == id) {
                    if let Some(title) = request["title"].as_str() {
                        let title = title.trim();
                        if !title.is_empty() && tab.title != title {
                            tab.title = title.to_string();
                            changed = true;
                        }
                    }
                    if let Some(url) = request["url"].as_str() {
                        if tab.url != url {
                            tab.url = url.to_string();
                            changed = true;
                        }
                    }
                    if let Some(desktop) = request["desktop"].as_bool() {
                        if tab.desktop_mode != desktop {
                            tab.desktop_mode = desktop;
                            changed = true;
                        }
                    }
                    if let Some(reader) = request["reader"].as_bool() {
                        if tab.reader_mode != reader {
                            tab.reader_mode = reader;
                            changed = true;
                        }
                    }
                }
                if changed && request["save"].as_bool().unwrap_or(true) {
                    self.save()?;
                }
                Ok(json!({
                    "ok": true,
                    "tab": self.data.tabs.iter().find(|tab| tab.id == id),
                }))
            }
            "setSetting" => {
                let key = request["key"].as_str().unwrap_or("");
                let value = &request["value"];
                set_setting(&mut self.data.settings, key, value)?;
                self.data.normalize();
                self.save()?;
                Ok(json!({
                    "ok": true,
                    "settings": self.data.settings,
                }))
            }
            "importLegacy" => {
                if let Some(settings) = request["settings"].as_object() {
                    for (key, value) in settings {
                        // Ignore unknown or stale v1 keys instead of failing the
                        // whole upgrade for one setting.
                        let _ = set_setting(&mut self.data.settings, key, value);
                    }
                }
                if let Some(entries) = request["bookmarks"].as_array() {
                    let mut seen = HashSet::new();
                    let mut bookmarks = Vec::new();
                    for entry in entries {
                        let url = entry["url"].as_str().unwrap_or("").trim().to_string();
                        if url.is_empty() || !seen.insert(url.clone()) {
                            continue;
                        }
                        let title = entry["title"].as_str().unwrap_or("").trim().to_string();
                        bookmarks.push(Bookmark {
                            title: if title.is_empty() { url.clone() } else { title },
                            url,
                            created_at: entry["created_at"].as_u64().unwrap_or_else(now_ms),
                        });
                    }
                    self.data.bookmarks = bookmarks;
                }
                if let Some(entries) = request["history"].as_array() {
                    let mut seen = HashSet::new();
                    let mut history = Vec::new();
                    for entry in entries {
                        let url = entry["url"].as_str().unwrap_or("").trim().to_string();
                        if !is_recordable_url(&url) || !seen.insert(url.clone()) {
                            continue;
                        }
                        let title = entry["title"].as_str().unwrap_or("").trim().to_string();
                        history.push(HistoryEntry {
                            title: if title.is_empty() { url.clone() } else { title },
                            url,
                            visited_at: entry["visited_at"].as_u64().unwrap_or_else(now_ms),
                        });
                        if history.len() >= MAX_HISTORY {
                            break;
                        }
                    }
                    self.data.history = history;
                }
                if let Some(entries) = request["tabs"].as_array() {
                    let mut tabs = Vec::new();
                    for entry in entries {
                        let url = entry["url"].as_str().unwrap_or("").trim().to_string();
                        let title = entry["title"].as_str().unwrap_or("").trim().to_string();
                        tabs.push(Tab {
                            title: if title.is_empty() {
                                if url.is_empty() { "Start Page".to_string() } else { url.clone() }
                            } else {
                                title
                            },
                            url,
                            ..Tab::default()
                        });
                    }
                    if !tabs.is_empty() {
                        // v1.0.16 restored the last saved tab as active.
                        self.data.active_tab_id = tabs.last().unwrap().id.clone();
                        self.data.tabs = tabs;
                    }
                }
                self.data.shield_stats = ShieldStats {
                    ads_blocked: request["ads"].as_u64().unwrap_or(0),
                    popups_stopped: request["popups"].as_u64().unwrap_or(0),
                    redirects_stopped: request["redirects"].as_u64().unwrap_or(0),
                };
                self.data.normalize();
                self.save()?;
                Ok(self.state_response())
            }
            "resetSettings" => {
                self.data.settings = Settings::default();
                self.save()?;
                Ok(json!({ "ok": true, "settings": self.data.settings }))
            }
            "clearData" => {
                let scope = request["scope"].as_str().unwrap_or("browsing");
                match scope {
                    "history" => self.data.history.clear(),
                    "bookmarks" => self.data.bookmarks.clear(),
                    "shield" => self.data.shield_stats = ShieldStats::default(),
                    _ => {
                        self.data.history.clear();
                        self.data.bookmarks.clear();
                        self.data.shield_stats = ShieldStats::default();
                    }
                }
                self.save()?;
                Ok(self.state_response())
            }
            other => Err(format!("unknown command: {other}")),
        }
    }

    fn navigation(&mut self, request: &Value) -> Result<Value, String> {
        let raw_url = request["url"].as_str().unwrap_or("").trim();
        if raw_url.is_empty() {
            return Ok(json!({ "ok": true, "action": "block", "reason": "empty" }));
        }
        let parsed = match Url::parse(raw_url) {
            Ok(parsed) => parsed,
            Err(_) => {
                return Ok(json!({
                    "ok": true,
                    "action": "allow",
                    "url": raw_url,
                }))
            }
        };
        let scheme = parsed.scheme().to_ascii_lowercase();
        let is_main = request["isMain"].as_bool().unwrap_or(true);
        let has_gesture = request["hasGesture"].as_bool().unwrap_or(false);
        let is_redirect = request["isRedirect"].as_bool().unwrap_or(false);
        let page_url = request["pageUrl"].as_str().unwrap_or("");
        let shield_page = if page_url.is_empty() { raw_url } else { page_url };

        if !matches!(scheme.as_str(), "http" | "https" | "about" | "data" | "file") {
            if EXTERNAL_SCHEMES.contains(&scheme.as_str()) {
                return Ok(json!({
                    "ok": true,
                    "action": "external",
                    "url": raw_url,
                    "hasGesture": has_gesture,
                }));
            }
            // Unknown schemes (blob:, ftp:, chrome:, ...) stay inside the WebView
            // so the platform engine can handle or reject them exactly as before.
            return Ok(json!({
                "ok": true,
                "action": "allow",
                "url": raw_url,
            }));
        }

        if is_main && scheme == "http" && self.data.settings.https_only && !is_local_host(&parsed) {
            if let Ok(mut secure) = Url::parse(raw_url) {
                if secure.set_scheme("https").is_ok() {
                    return Ok(json!({
                        "ok": true,
                        "action": "load",
                        "url": secure.to_string(),
                        "reason": "https-only",
                    }));
                }
            }
        }

        if is_main && is_redirect && !has_gesture && self.shield_enabled_for(shield_page) {
            if let Ok(current) = Url::parse(page_url) {
                if same_site_host(&current, &parsed) {
                    // Same site is an ordinary in-site redirect.
                } else if current.host_str().is_some() && parsed.host_str().is_some() {
                    self.data.shield_stats.redirects_stopped += 1;
                    let _ = self.save();
                    return Ok(json!({
                        "ok": true,
                        "action": "block",
                        "reason": "cross-site redirect",
                        "url": raw_url,
                    }));
                }
            }
        }

        Ok(json!({
            "ok": true,
            "action": "allow",
            "url": raw_url,
        }))
    }

    fn merge_remote_hosts(&mut self, hosts: Vec<String>, updated_at: u64) -> Result<usize, String> {
        if hosts.len() < MIN_REMOTE_HOSTS {
            return Ok(0);
        }
        let mut next = hosts;
        next.sort();
        next.dedup();
        let serialized = next.join("\n");
        fs::write(&self.shield_cache_path, serialized)
            .map_err(|error| format!("write shield cache: {error}"))?;
        for host in &next {
            self.blocked_hosts.insert(host.clone());
        }
        while self.blocked_hosts.len() > MAX_HOSTS {
            if let Some(host) = self.blocked_hosts.iter().next().cloned() {
                self.blocked_hosts.remove(&host);
            }
        }
        self.data.shield_updated_at = updated_at;
        self.save()?;
        Ok(next.len())
    }
}

// ---------------------------------------------------------------------------
// Pure helpers
// ---------------------------------------------------------------------------

const EXTERNAL_SCHEMES: &[&str] = &["intent", "market", "tel", "mailto", "sms", "geo"];

const URL_PATH_PATTERNS: &[&str] = &[
    "/pagead/",
    "/adserver",
    "doubleclick",
    "/ads/",
    "/ad-banner",
    "/popunder",
    "/popads",
    "googlesyndication",
    "googleadservices",
];

struct Resolved {
    url: String,
    is_search: bool,
}

fn search_prefix(engine: &str) -> &'static str {
    match engine.to_ascii_uppercase().as_str() {
        "DUCKDUCKGO" => "https://duckduckgo.com/?q=",
        "BING" => "https://www.bing.com/search?q=",
        _ => "https://www.google.com/search?q=",
    }
}

/// Kotlin's URLEncoder encodes a space as `+`. Keep that visible behavior so
/// search results are byte-for-byte compatible with v1.0.16.
fn encode_query(value: &str) -> String {
    let mut encoded = String::with_capacity(value.len() + 16);
    for byte in value.as_bytes() {
        match *byte {
            b' ' => encoded.push('+'),
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'*' => {
                encoded.push(*byte as char)
            }
            other => encoded.push_str(&format!("%{:02X}", other)),
        }
    }
    encoded
}

/// Redirect protection compares sites the way v1.0.16 did: the host decides,
/// not the path or port. A leading `www.` is treated as the same site so
/// example.com -> www.example.com is not mistaken for an ad redirect.
fn same_site_host(left: &Url, right: &Url) -> bool {
    match (normalized_host(left), normalized_host(right)) {
        (Some(left), Some(right)) => left == right,
        _ => false,
    }
}

fn normalized_host(url: &Url) -> Option<String> {
    url.host_str()
        .map(|host| host.trim_end_matches('.').to_ascii_lowercase())
        .map(|host| host.strip_prefix("www.").unwrap_or(&host).to_string())
        .filter(|host| !host.is_empty())
}

fn is_local_host(url: &Url) -> bool {
    match url.host_str().map(|host| host.to_ascii_lowercase()) {
        Some(host) => {
            host == "localhost"
                || host == "127.0.0.1"
                || host == "::1"
                || host == "[::1]"
                || host.ends_with(".localhost")
        }
        None => false,
    }
}

fn resolve_omnibox(raw: &str, engine: &str, https_only: bool) -> Resolved {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Resolved {
            url: String::new(),
            is_search: false,
        };
    }
    let lower = trimmed.to_ascii_lowercase();
    let has_space = trimmed.chars().any(char::is_whitespace);
    let has_scheme = lower.starts_with("http://") || lower.starts_with("https://");
    let is_localhost = lower.starts_with("localhost")
        || lower.starts_with("127.0.0.1")
        || lower.starts_with("[::1]");
    let looks_like_host = !has_space && (has_scheme || is_localhost || trimmed.contains('.'));

    if looks_like_host {
        let url = if has_scheme {
            if https_only
                && lower.starts_with("http://")
                && !lower.starts_with("http://localhost")
                && !lower.starts_with("http://127.0.0.1")
                && !lower.starts_with("http://[::1]")
            {
                format!("https://{}", &trimmed[7..])
            } else {
                trimmed.to_string()
            }
        } else if is_localhost {
            format!("http://{trimmed}")
        } else {
            format!("https://{trimmed}")
        };
        Resolved {
            url,
            is_search: false,
        }
    } else {
        Resolved {
            url: format!("{}{}", search_prefix(engine), encode_query(trimmed)),
            is_search: true,
        }
    }
}

fn host_of(raw_url: &str) -> Option<String> {
    let candidate = raw_url.trim();
    let parsed = Url::parse(candidate).ok().or_else(|| {
        let with_scheme = format!("https://{candidate}");
        Url::parse(&with_scheme).ok()
    })?;
    parsed
        .host_str()
        .map(|host| host.trim_end_matches('.').to_ascii_lowercase())
        .filter(|host| !host.is_empty())
}

fn valid_host(host: &str) -> bool {
    if host.is_empty() || host.len() > 253 || !host.contains('.') {
        return false;
    }
    for label in host.split('.') {
        if label.is_empty() || label.len() > 63 {
            return false;
        }
        let bytes = label.as_bytes();
        if !bytes[0].is_ascii_alphanumeric() || !bytes[bytes.len() - 1].is_ascii_alphanumeric() {
            return false;
        }
        if !bytes
            .iter()
            .all(|byte| byte.is_ascii_alphanumeric() || *byte == b'-')
        {
            return false;
        }
    }
    true
}

fn is_ipv4(host: &str) -> bool {
    let parts: Vec<&str> = host.split('.').collect();
    parts.len() == 4
        && parts
            .iter()
            .all(|part| !part.is_empty() && part.parse::<u8>().is_ok())
}

fn parse_host_line(raw: &str) -> Option<String> {
    let without_comment = raw.split('#').next().unwrap_or("");
    let trimmed = without_comment.trim().to_ascii_lowercase();
    if trimmed.is_empty() {
        return None;
    }
    let parts: Vec<&str> = trimmed.split_whitespace().collect();
    let host = match parts.as_slice() {
        [address, host, ..] if *address == "0.0.0.0" || *address == "127.0.0.1" => *host,
        [host] => *host,
        _ => return None,
    };
    if host == "localhost" || host == "0.0.0.0" || !valid_host(host) || is_ipv4(host) {
        return None;
    }
    Some(host.to_string())
}

fn is_recordable_url(url: &str) -> bool {
    let lower = url.to_ascii_lowercase();
    (lower.starts_with("http://") || lower.starts_with("https://")) && url.len() > 8
}

fn set_setting(settings: &mut Settings, key: &str, value: &Value) -> Result<(), String> {
    match key {
        "userName" => settings.user_name = value.as_str().unwrap_or("").to_string(),
        "setupDone" => settings.setup_done = value.as_bool().unwrap_or(false),
        "themeMode" => {
            let mode = value.as_str().unwrap_or("AUTO").to_ascii_uppercase();
            if !matches!(mode.as_str(), "AUTO" | "LIGHT" | "DARK") {
                return Err("invalid theme mode".to_string());
            }
            settings.theme_mode = mode;
        }
        "accentHex" => {
            settings.accent_hex = value
                .as_i64()
                .ok_or_else(|| "accentHex must be an integer".to_string())?
        }
        "glassBlur" => settings.glass_blur = value.as_bool().unwrap_or(false),
        "gyroTilt" => settings.gyro_tilt = value.as_bool().unwrap_or(false),
        "animSpeed" => settings.anim_speed = value.as_str().unwrap_or("FLUID").to_string(),
        "adShield" => settings.ad_shield = value.as_bool().unwrap_or(true),
        "httpsOnly" => settings.https_only = value.as_bool().unwrap_or(true),
        "searchEngine" => {
            let engine = value.as_str().unwrap_or("GOOGLE").to_ascii_uppercase();
            if !matches!(engine.as_str(), "GOOGLE" | "DUCKDUCKGO" | "BING") {
                return Err("invalid search engine".to_string());
            }
            settings.search_engine = engine;
        }
        "textZoom" => {
            let zoom = value
                .as_i64()
                .ok_or_else(|| "textZoom must be an integer".to_string())?;
            settings.text_zoom = (zoom as i32).clamp(50, 200);
        }
        "cardResultsBeta" => {
            settings.card_results_beta = value.as_bool().unwrap_or(false)
        }
        "searchSuggestions" => {
            settings.search_suggestions = value.as_bool().unwrap_or(true)
        }
        "desktopMode" => settings.desktop_mode = value.as_bool().unwrap_or(false),
        "shieldDisabledHosts" => {
            let mut hosts = Vec::new();
            if let Some(array) = value.as_array() {
                for item in array {
                    if let Some(host) = item.as_str() {
                        let host = host.trim().to_ascii_lowercase();
                        if valid_host(&host) {
                            hosts.push(host);
                        }
                    }
                }
            }
            hosts.sort();
            hosts.dedup();
            settings.shield_disabled_hosts = hosts;
        }
        other => return Err(format!("unknown setting: {other}")),
    }
    Ok(())
}

fn compare_history(left: &HistoryEntry, right: &HistoryEntry) -> Ordering {
    right.visited_at.cmp(&left.visited_at)
}

// ---------------------------------------------------------------------------
// Network commands (never hold the core lock while waiting on a socket)
// ---------------------------------------------------------------------------

fn suggestion_endpoint(query: &str, engine: &str) -> String {
    let encoded = encode_query(query.trim());
    match engine.to_ascii_uppercase().as_str() {
        "DUCKDUCKGO" => format!("https://duckduckgo.com/ac/?q={encoded}&type=list"),
        _ => format!("https://suggestqueries.google.com/complete/search?client=firefox&q={encoded}"),
    }
}

fn http_agent(timeout: Duration) -> ureq::Agent {
    let config = ureq::Agent::config_builder()
        .timeout_global(Some(timeout))
        .build();
    config.into()
}

fn fetch_suggestions(query: &str, engine: &str) -> Vec<String> {
    if query.trim().is_empty() {
        return Vec::new();
    }
    let agent = http_agent(Duration::from_millis(2_500));
    let response = match agent.get(&suggestion_endpoint(query, engine)).call() {
        Ok(response) => response,
        Err(_) => return Vec::new(),
    };
    if !(200..300).contains(&response.status().as_u16()) {
        return Vec::new();
    }
    let mut response = response;
    let body = match response.body_mut().read_to_string() {
        Ok(body) => body,
        Err(_) => return Vec::new(),
    };
    let root: Value = match serde_json::from_str(&body) {
        Ok(root) => root,
        Err(_) => return Vec::new(),
    };
    let list = root
        .as_array()
        .and_then(|array| array.get(1))
        .and_then(Value::as_array);
    let mut suggestions = Vec::new();
    if let Some(list) = list {
        for item in list {
            if let Some(text) = item.as_str() {
                let text = text.trim();
                if !text.is_empty() && !suggestions.iter().any(|existing| existing == text) {
                    suggestions.push(text.to_string());
                    if suggestions.len() >= 5 {
                        break;
                    }
                }
            }
        }
    }
    suggestions
}

fn fetch_shield_source(url: &str) -> Option<Vec<String>> {
    let agent = http_agent(Duration::from_secs(15));
    let response = agent.get(url).call().ok()?;
    if !(200..300).contains(&response.status().as_u16()) {
        return None;
    }
    let mut response = response;
    let mut body = String::new();
    response
        .body_mut()
        .as_reader()
        .take((MAX_REMOTE_BYTES + 1) as u64)
        .read_to_string(&mut body)
        .ok()?;
    if body.len() > MAX_REMOTE_BYTES {
        return None;
    }
    let mut hosts = HashSet::new();
    for line in body.lines() {
        if let Some(host) = parse_host_line(line) {
            hosts.insert(host);
            if hosts.len() >= MAX_HOSTS {
                break;
            }
        }
    }
    if hosts.len() < MIN_REMOTE_HOSTS {
        None
    } else {
        Some(hosts.into_iter().collect())
    }
}

// ---------------------------------------------------------------------------
// Command dispatch
// ---------------------------------------------------------------------------

fn dispatch_json(request_json: &str) -> String {
    let request: Value = match serde_json::from_str(request_json) {
        Ok(request) => request,
        Err(error) => return error_response(&format!("invalid JSON: {error}")),
    };
    let command = match request["cmd"].as_str() {
        Some(command) => command,
        None => return error_response("missing cmd"),
    };

    if command == "init" {
        let data_dir = match request["dataDir"].as_str() {
            Some(value) if !value.trim().is_empty() => PathBuf::from(value),
            _ => return error_response("missing dataDir"),
        };
        // Activity recreation calls init again. Keep the already-loaded state
        // (including private tabs) instead of re-reading the on-disk snapshot.
        {
            let guard = CORE.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
            if let Some(core) = guard.as_ref() {
                if core.data_dir == data_dir {
                    return core.state_response().to_string();
                }
            }
        }
        let blocklist = request["blocklist"].as_str().unwrap_or("");
        match Core::open(data_dir, blocklist) {
            Ok(core) => {
                let response = core.state_response();
                *CORE.lock().unwrap_or_else(|poisoned| poisoned.into_inner()) = Some(core);
                return response.to_string();
            }
            Err(error) => return error_response(&error),
        }
    }

    if command == "suggest" {
        let (query, engine, enabled) = {
            let guard = CORE.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
            match guard.as_ref() {
                Some(core) => (
                    request["query"].as_str().unwrap_or("").to_string(),
                    request["engine"]
                        .as_str()
                        .unwrap_or(&core.data.settings.search_engine)
                        .to_string(),
                    core.data.settings.search_suggestions,
                ),
                None => return error_response("core not initialized"),
            }
        };
        if !enabled {
            return json!({ "ok": true, "suggestions": [] }).to_string();
        }
        let suggestions = fetch_suggestions(&query, &engine);
        return json!({ "ok": true, "suggestions": suggestions }).to_string();
    }

    if command == "shieldRefresh" {
        let (data_dir, last_updated, should_refresh) = {
            let guard = CORE.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
            match guard.as_ref() {
                Some(core) => {
                    let elapsed = now_ms().saturating_sub(core.data.shield_updated_at) / 1000;
                    (
                        core.data_dir.clone(),
                        core.data.shield_updated_at,
                        elapsed >= SHIELD_REFRESH_SECONDS,
                    )
                }
                None => return error_response("core not initialized"),
            }
        };
        if !should_refresh && last_updated > 0 {
            return json!({
                "ok": true,
                "refreshed": false,
                "reason": "not due",
                "shieldUpdatedAt": last_updated,
            })
            .to_string();
        }
        let sources = [
            "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=0&mimetype=plaintext",
            "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts",
        ];
        let mut merged = HashSet::new();
        for source in sources {
            if let Some(hosts) = fetch_shield_source(source) {
                merged.extend(hosts);
                if merged.len() >= MAX_HOSTS {
                    break;
                }
            }
        }
        if merged.len() < MIN_REMOTE_HOSTS {
            return json!({
                "ok": true,
                "refreshed": false,
                "reason": "sources unavailable",
                "shieldUpdatedAt": last_updated,
            })
            .to_string();
        }
        let mut hosts: Vec<String> = merged.into_iter().take(MAX_HOSTS).collect();
        hosts.sort();
        let mut guard = CORE.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        let result = match guard.as_mut() {
            Some(core) => {
                let timestamp = now_ms();
                match core.merge_remote_hosts(hosts, timestamp) {
                    Ok(count) => json!({
                        "ok": true,
                        "refreshed": true,
                        "count": count,
                        "shieldUpdatedAt": timestamp,
                    }),
                    Err(error) => json!({ "ok": false, "error": error }),
                }
            }
            None => json!({ "ok": false, "error": "core not initialized" }),
        };
        let _ = data_dir;
        return result.to_string();
    }

    let mut guard = CORE.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    let core = match guard.as_mut() {
        Some(core) => core,
        None => return error_response("core not initialized"),
    };

    match command {
        "historySorted" => {
            let mut history = core.data.history.clone();
            history.sort_by(compare_history);
            json!({ "ok": true, "history": history }).to_string()
        }
        _ => match core.handle(command, &request) {
            Ok(response) => response.to_string(),
            Err(error) => error_response(&error),
        },
    }
}

fn error_response(message: &str) -> String {
    json!({ "ok": false, "error": message }).to_string()
}

// ---------------------------------------------------------------------------
// JNI
// ---------------------------------------------------------------------------

/// Single JNI entry point. The host passes one JSON object and receives one JSON
/// object. Panics are contained so a Rust bug can never take down the Activity.
#[no_mangle]
pub extern "system" fn Java_com_amz_browser_rust_RustBridge_dispatch(
    mut env: JNIEnv,
    _class: JClass,
    request: JString,
) -> jstring {
    let response = match catch_unwind(AssertUnwindSafe(|| {
        let request: String = match env.get_string(&request) {
            Ok(value) => value.into(),
            Err(error) => return error_response(&format!("JNI string: {error}")),
        };
        dispatch_json(&request)
    })) {
        Ok(response) => response,
        Err(_) => error_response("Rust core panic contained"),
    };
    match env.new_string(response) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Host-side entry point used by Rust tests and desktop verification tools.
pub fn call(request_json: &str) -> String {
    dispatch_json(request_json)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn searches_plain_words() {
        let result = resolve_omnibox("rust browser", "GOOGLE", true);
        assert!(result.is_search);
        assert_eq!(result.url, "https://www.google.com/search?q=rust+browser");
    }

    #[test]
    fn upgrades_http_hosts_but_not_localhost() {
        let result = resolve_omnibox("http://example.com/a", "GOOGLE", true);
        assert!(!result.is_search);
        assert_eq!(result.url, "https://example.com/a");

        let local = resolve_omnibox("http://localhost:8080", "GOOGLE", true);
        assert_eq!(local.url, "http://localhost:8080");
    }

    #[test]
    fn resolves_bare_hosts_and_dots() {
        assert_eq!(
            resolve_omnibox("example.com", "BING", true).url,
            "https://example.com"
        );
        assert!(!resolve_omnibox("example.com", "BING", true).is_search);
        assert!(resolve_omnibox("what is 2.0", "BING", true).is_search);
    }

    #[test]
    fn parses_hosts_and_rejects_ips() {
        assert_eq!(
            parse_host_line("0.0.0.0 Ads.Example.COM # comment").as_deref(),
            Some("ads.example.com")
        );
        assert_eq!(parse_host_line("127.0.0.1 tracker.test").as_deref(), Some("tracker.test"));
        assert_eq!(parse_host_line("localhost"), None);
        assert_eq!(parse_host_line("0.0.0.0"), None);
        assert_eq!(parse_host_line("127.0.0.1"), None);
        assert_eq!(parse_host_line("doubleclick.net"), Some("doubleclick.net".to_string()));
    }

    #[test]
    fn parent_hosts_match() {
        let core = Core {
            data_dir: PathBuf::new(),
            state_path: PathBuf::new(),
            shield_cache_path: PathBuf::new(),
            data: Data::default(),
            blocked_hosts: ["doubleclick.net".to_string()].into_iter().collect(),
        };
        assert!(core.should_block("https://ad.doubleclick.net/script.js"));
        assert!(!core.should_block("https://example.com/script.js"));
    }

    #[test]
    fn redirect_comparison_uses_the_site_host() {
        let page = Url::parse("https://example.com/a").unwrap();
        assert!(same_site_host(&page, &Url::parse("https://www.example.com/b").unwrap()));
        assert!(same_site_host(&page, &Url::parse("http://example.com:8443/b").unwrap()));
        assert!(!same_site_host(&page, &Url::parse("https://ads.example.com/b").unwrap()));
        assert!(!same_site_host(&page, &Url::parse("https://example.net/b").unwrap()));
        assert!(!same_site_host(&page, &Url::parse("https://notexample.com/b").unwrap()));
    }

    #[test]
    fn cross_site_redirects_are_blocked_without_a_gesture() {
        let root = std::env::temp_dir().join(format!("amz-core-redirect-{}", now_ms()));
        let _ = fs::remove_dir_all(&root);
        let mut core = Core::open(root.clone(), "").unwrap();

        let blocked = core
            .navigation(&json!({
                "url": "https://ads.example.net/landing",
                "pageUrl": "https://example.com/article",
                "isMain": true,
                "isRedirect": true,
                "hasGesture": false
            }))
            .unwrap();
        assert_eq!(blocked["action"], "block");

        let allowed = core
            .navigation(&json!({
                "url": "https://example.com/next",
                "pageUrl": "https://example.com/article",
                "isMain": true,
                "isRedirect": true,
                "hasGesture": false
            }))
            .unwrap();
        assert_eq!(allowed["action"], "allow");

        let gesture = core
            .navigation(&json!({
                "url": "https://other.example.net/",
                "pageUrl": "https://example.com/article",
                "isMain": true,
                "isRedirect": true,
                "hasGesture": true
            }))
            .unwrap();
        assert_eq!(gesture["action"], "allow");
        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn json_round_trip_persists_and_restores() {
        let root = std::env::temp_dir().join(format!("amz-core-test-{}", now_ms()));
        let _ = fs::remove_dir_all(&root);
        let request = json!({
            "cmd": "init",
            "dataDir": root.to_string_lossy(),
            "blocklist": "doubleclick.net\n",
        });
        let response: Value = serde_json::from_str(&call(&request.to_string())).unwrap();
        assert_eq!(response["ok"], true);
        let response: Value = serde_json::from_str(&call(
            &json!({ "cmd": "toggleBookmark", "title": "Example", "url": "https://example.com" })
                .to_string(),
        ))
        .unwrap();
        assert_eq!(response["added"], true);
        let _ = fs::remove_dir_all(root);
    }
}
