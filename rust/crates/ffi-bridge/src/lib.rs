use adblock_net::{AdblockEngine, MatchOutcome, ShieldExport};
use anyhow::{bail, Result};
use core_storage::{
    BookmarkRecord, DownloadRecord, ExtensionRecord, HistoryRecord, LibraryItem, PageLibraryState,
    PrivacyConfig, Storage, TabRecord, ThemeConfig,
};
use ext_converter::{
    inspect_xpi, parse_store_input, verify_and_convert_crx, CrxConversionReport,
    StoreInput, XpiInspectReport,
};
use memory_governor::{
    generate_geckoview_config_yaml, plan_low_memory, plan_tab_switch, EngineEffect, RamPreset,
    TabRuntimeMeta,
};
use omnibox_sec::{rank_suggestions, resolve_input, ResolvedNavigation, Suggestion};
use translator::{
    apply_gtx_response, normalize_target_lang, plan_translation, AppliedTranslation,
    PendingBatchItem, TranslateSegment, TranslationCache, TranslationPlan, SUPPORTED_LANGUAGES,
};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::sync::Mutex;

#[derive(Debug, Default, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum SearchEngine {
    #[default]
    DuckDuckGo,
    Google,
    Yandex,
    Bing,
    Brave,
    Startpage,
    Qwant,
    Ecosia,
    Kagi,
    Mojeek,
}

impl SearchEngine {
    fn template(self) -> Option<&'static str> {
        match self {
            Self::DuckDuckGo => None,
            Self::Google => Some("https://www.google.com/search?q=%s"),
            Self::Yandex => Some("https://yandex.ru/search/?text=%s"),
            Self::Bing => Some("https://www.bing.com/search?q=%s"),
            Self::Brave => Some("https://search.brave.com/search?q=%s"),
            Self::Startpage => Some("https://www.startpage.com/sp/search?query=%s"),
            Self::Qwant => Some("https://www.qwant.com/?q=%s"),
            Self::Ecosia => Some("https://www.ecosia.org/search?q=%s"),
            Self::Kagi => Some("https://kagi.com/search?q=%s"),
            Self::Mojeek => Some("https://www.mojeek.com/search?q=%s"),
        }
    }
}

#[derive(Debug, Default, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct BrowserPreferences {
    engine: SearchEngine,
    private_engine: SearchEngine,
    pause_history: bool,
    pinned: HashSet<String>,
}

#[derive(Debug, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case")]
pub enum Command {
    Bootstrap,
    ResolveAndNavigate {
        tab_id: i64,
        raw_input: String,
    },
    RecordNavigation {
        tab_id: i64,
        url: String,
        title: String,
    },
    QuerySuggestions {
        prefix: String,
        limit: Option<usize>,
        include_history: Option<bool>,
    },
    CreateTab {
        is_private: bool,
        #[serde(default)]
        is_popup: bool,
        #[serde(default)]
        initial_url: Option<String>,
    },
    SelectTab {
        tab_id: i64,
    },
    CloseTab {
        tab_id: i64,
    },
    SiteTabCount,
    ListTabs {
        include_private: bool,
        #[serde(default)]
        sites_only: bool,
    },
    SaveTabState {
        tab_id: i64,
        session_state: Option<String>,
        scroll_y: f64,
    },
    MarkTabEvicted {
        tab_id: i64,
    },
    OnTrimMemory,
    GetTheme,
    UpdateTheme {
        config: ThemeConfig,
    },
    SetRamPreset {
        preset: RamPreset,
    },
    Library { reading: bool, query: String },
    GetPageState { url: String },
    SaveNote { id: Option<i64>, text: String },
    SaveReading,
    RemoveLibrary { id: i64 },
    ToggleBookmark {
        url: String,
        title: String,
    },
    ListBookmarks {
        limit: Option<usize>,
    },
    ListHistory {
        query: String,
        limit: Option<usize>,
    },
    GenerateGeckoConfig {
        active_extensions: usize,
    },
    SetTabFlags {
        tab_id: i64,
        is_playing_audio: Option<bool>,
        has_unsaved_draft: Option<bool>,
        keep_awake: Option<bool>,
    },
    CheckAdblock {
        url: String,
        page_url: Option<String>,
        #[serde(default)]
        is_private: bool,
    },
    CheckNavigation {
        url: String,
        trigger_url: Option<String>,
        #[serde(default)]
        is_popup: bool,
        #[serde(default)]
        is_private: bool,
    },
    InspectScript { code: String },
    InstallScript { code: String, source: String, replace: Option<i64> },
    ListScripts { runtime: bool, id: Option<i64> },
    ToggleScript { id: i64, enabled: bool },
    DeleteScript { id: i64 },
    GetShieldState {
        host: Option<String>,
    },
    ToggleShieldGlobal,
    ToggleShieldSite {
        host: String,
    },
    RecordShieldBlocked {
        count: u64,
    },
    ClearHistory,
    GetPreferences,
    SetSearchEngine {
        engine: SearchEngine,
        #[serde(default)]
        is_private: bool,
    },
    PauseHistory { paused: bool },
    PinExtension { ext_id: String, pinned: bool },
    GetPrivacy,
    UpdatePrivacy {
        config: PrivacyConfig,
    },
    CloseAllPrivateTabs,
    ListClosedTabs,
    RestoreClosedTab {
        tab_id: i64,
    },
    AddDownload {
        url: String,
        filename: String,
        mime_type: String,
        size_bytes: i64,
        status: String,
    },
    ListDownloads {
        limit: Option<usize>,
    },
    ClearDownloads,
    ClearAllBrowserData,
    ReloadFilterLists {
        paths: Vec<String>,
    },
    ParseExtensionInput {
        raw: String,
    },
    InspectXpi {
        xpi_path: String,
        expected_sha256: Option<String>,
    },
    VerifyAndConvertCrx {
        crx_path: String,
        out_dir: String,
        store_id: Option<String>,
    },
    UpsertExtension {
        record: ExtensionRecord,
    },
    ListExtensions,
    SetExtensionEnabled {
        ext_id: String,
        enabled: bool,
    },
    RemoveExtension {
        ext_id: String,
    },
    GetTranslateTarget,
    SetTranslateTarget {
        lang: String,
    },
    PlanTranslation {
        target_lang: String,
        segments: Vec<TranslateSegment>,
    },
    ApplyTranslationResponse {
        target_lang: String,
        items: Vec<PendingBatchItem>,
        raw_json: String,
        is_private: bool,
    },
}

#[derive(Debug, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum ResponseData {
    SiteTabCount { count: usize },
    UserScripts { result: serde_json::Value },
    Preferences { preferences: BrowserPreferences },
    Bootstrap {
        active_tab: TabRecord,
        tab_count: usize,
        theme: ThemeConfig,
        privacy: PrivacyConfig,
        preset: RamPreset,
        gecko_config_yaml: String,
        shield_enabled: bool,
        shield_total_blocked: u64,
        shield_rule_count: usize,
        filters_updated_ms: i64,
        closed_tab_count: usize,
        shield_export: Box<ShieldExport>,
    },
    Navigation {
        resolved: ResolvedNavigation,
        effects: Vec<EngineEffect>,
    },
    Suggestions {
        items: Vec<Suggestion>,
    },
    TabChanged {
        active_tab: Option<TabRecord>,
        tab_count: usize,
        effects: Vec<EngineEffect>,
    },
    Tabs {
        items: Vec<TabRecord>,
    },
    Effects {
        effects: Vec<EngineEffect>,
    },
    Theme {
        config: ThemeConfig,
    },
    LibraryItems { items: Vec<LibraryItem> },
    PageState { state: PageLibraryState },
    BookmarkToggled {
        saved: bool,
    },
    Bookmarks {
        items: Vec<BookmarkRecord>,
    },
    History {
        items: Vec<HistoryRecord>,
    },
    ShieldCount {
        total_blocked: u64,
    },
    Privacy {
        config: PrivacyConfig,
    },
    Downloads {
        items: Vec<DownloadRecord>,
    },
    Download {
        item: DownloadRecord,
    },
    GeckoConfig {
        yaml: String,
    },
    AdblockCheck {
        outcome: MatchOutcome,
        total_blocked: u64,
    },
    ShieldState {
        enabled: bool,
        host_whitelisted: bool,
        total_blocked: u64,
        rule_count: usize,
        export: ShieldExport,
    },
    StoreInputParsed {
        parsed: StoreInput,
    },
    XpiInspected {
        report: XpiInspectReport,
    },
    CrxConverted {
        report: CrxConversionReport,
    },
    Extensions {
        items: Vec<ExtensionRecord>,
        gecko_config_yaml: String,
    },
    TranslateTarget {
        lang: String,
        languages: Vec<translator::LanguageInfo>,
    },
    TranslationPlanned {
        plan: TranslationPlan,
    },
    TranslationApplied {
        applied: AppliedTranslation,
    },
    Ok,
}

#[derive(Debug, Serialize)]
struct Envelope {
    ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    data: Option<ResponseData>,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

#[derive(Debug, Default, Clone, Copy)]
struct TabFlags {
    is_playing_audio: bool,
    has_unsaved_draft: bool,
    keep_awake: bool,
}

pub struct QuellCore {
    preferences: BrowserPreferences,
    storage: Storage,
    preset: RamPreset,
    live_tabs: HashSet<i64>,
    tab_flags: HashMap<i64, TabFlags>,
    active_tab_id: Option<i64>,
    /// Private tabs live strictly in RAM with negative IDs (never persisted in SQLite).
    private_tabs: HashMap<i64, TabRecord>,
    next_private_tab_id: i64,
    /// Recently closed non-private tabs (strictly in RAM, max 15).
    closed_tabs: Vec<TabRecord>,
    adblock: AdblockEngine,
    filter_dir: Option<std::path::PathBuf>,
    ext_dir: Option<std::path::PathBuf>,
    shield_enabled: bool,
    shield_whitelist: HashSet<String>,
    private_shield_whitelist: HashSet<String>,
    last_recorded_url: HashMap<i64, String>,
    shield_total_blocked: u64,
    filters_updated_ms: i64,
    translation_cache: TranslationCache,
    translate_target_lang: String,
}

impl QuellCore {
    pub fn open(db_path: &str) -> Result<Self> {
        let storage = Storage::open(db_path)?;
        let preferences = storage
            .get_setting("browser_preferences")?
            .and_then(|json| serde_json::from_str::<BrowserPreferences>(&json).ok())
            .unwrap_or_default();
        let preset = storage
            .get_setting("ram_preset")?
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        let shield_enabled = storage
            .get_setting("shield_enabled")?
            .and_then(|s| serde_json::from_str::<bool>(&s).ok())
            .unwrap_or(true);
        let shield_whitelist: HashSet<String> = storage
            .get_setting("shield_whitelist")?
            .and_then(|s| serde_json::from_str::<Vec<String>>(&s).ok())
            .unwrap_or_default()
            .into_iter()
            .collect();
        let shield_total_blocked = storage
            .get_setting("shield_total_blocked")?
            .and_then(|s| serde_json::from_str::<u64>(&s).ok())
            .unwrap_or(0);
        let filters_updated_ms = storage
            .get_setting("filters_updated_ms")?
            .and_then(|s| serde_json::from_str::<i64>(&s).ok())
            .unwrap_or(0);
        let translate_target_lang = storage
            .get_setting("translate_target_lang")
            .ok()
            .flatten()
            .map(|s| normalize_target_lang(&s))
            .unwrap_or_else(|| "ru".to_string());
        let filter_dir = std::path::Path::new(db_path)
            .parent()
            .map(|p| p.join("filters"));
        let ext_dir = std::path::Path::new(db_path)
            .parent()
            .map(|p| p.join("extensions"));
        Ok(Self {
            preferences,
            storage,
            preset,
            live_tabs: HashSet::new(),
            tab_flags: HashMap::new(),
            active_tab_id: None,
            private_tabs: HashMap::new(),
            next_private_tab_id: -1,
            closed_tabs: Vec::new(),
            adblock: AdblockEngine::new_default(),
            filter_dir,
            ext_dir,
            shield_enabled,
            shield_whitelist,
            private_shield_whitelist: HashSet::new(),
            last_recorded_url: HashMap::new(),
            shield_total_blocked,
            filters_updated_ms,
            translation_cache: TranslationCache::new(),
            translate_target_lang,
        })
    }

    pub fn open_in_memory() -> Result<Self> {
        Ok(Self {
            preferences: BrowserPreferences::default(),
            storage: Storage::open_in_memory()?,
            preset: RamPreset::default(),
            live_tabs: HashSet::new(),
            tab_flags: HashMap::new(),
            active_tab_id: None,
            private_tabs: HashMap::new(),
            next_private_tab_id: -1,
            closed_tabs: Vec::new(),
            adblock: AdblockEngine::new_default(),
            filter_dir: None,
            ext_dir: None,
            shield_enabled: true,
            shield_whitelist: HashSet::new(),
            private_shield_whitelist: HashSet::new(),
            last_recorded_url: HashMap::new(),
            shield_total_blocked: 0,
            filters_updated_ms: 0,
            translation_cache: TranslationCache::new(),
            translate_target_lang: "ru".to_string(),
        })
    }

    pub fn dispatch_json(&mut self, json: &str) -> String {
        let env = match serde_json::from_str::<Command>(json) {
            Ok(cmd) => match self.handle(cmd) {
                Ok(data) => Envelope {
                    ok: true,
                    data: Some(data),
                    error: None,
                },
                Err(e) => Envelope {
                    ok: false,
                    data: None,
                    error: Some(format!("{e:#}")),
                },
            },
            Err(e) => Envelope {
                ok: false,
                data: None,
                error: Some(format!("invalid_command: {e}")),
            },
        };
        serde_json::to_string(&env).unwrap_or_else(|_| r#"{"ok":false,"error":"serialize"}"#.into())
    }

    fn handle(&mut self, cmd: Command) -> Result<ResponseData> {
        match cmd {
            Command::Bootstrap => {
                let active_tab = self.storage.ensure_initial_tab()?;
                self.active_tab_id = Some(active_tab.id);
                if active_tab.url.is_some() {
                    self.live_tabs.insert(active_tab.id);
                }
                let tab_count = self.all_tabs(true)?.len();
                let theme = self.storage.get_theme()?;
                let privacy = self.storage.get_privacy()?;
                let active_user_exts = self.storage.count_enabled_extensions()?;
                let gecko_config_yaml =
                    generate_geckoview_config_yaml(self.preset, active_user_exts);
                let shield_export = self
                    .adblock
                    .export_for_extension(self.shield_enabled, &self.shield_whitelist);
                Ok(ResponseData::Bootstrap {
                    active_tab,
                    tab_count,
                    theme,
                    privacy,
                    preset: self.preset,
                    gecko_config_yaml,
                    shield_enabled: self.shield_enabled,
                    shield_total_blocked: self.shield_total_blocked,
                    shield_rule_count: self.adblock.rule_count(),
                    filters_updated_ms: self.filters_updated_ms,
                    closed_tab_count: self.closed_tabs.len(),
                    shield_export: Box::new(shield_export),
                })
            }
            Command::ResolveAndNavigate { tab_id, raw_input } => {
                let eng = if tab_id < 0 {
                    self.preferences.private_engine
                } else {
                    self.preferences.engine
                };
                let resolved = resolve_input(&raw_input, eng.template());
                let mut effects = Vec::new();
                if let ResolvedNavigation::OpenUrl { ref url }
                | ResolvedNavigation::Search { ref url, .. } = resolved
                {
                    if tab_id < 0 {
                        if let Some(pt) = self.private_tabs.get_mut(&tab_id) {
                            if pt.url.as_deref() != Some(url.as_str()) {
                                pt.session_state = None;
                                pt.scroll_y = 0.0;
                            }
                            pt.url = Some(url.clone());
                            pt.title.clear();
                            pt.last_active_ms = core_storage::now_ms();
                        }
                    } else {
                        self.storage.update_tab_navigation(tab_id, url, "")?;
                    }
                    let metas = self.runtime_metas()?;
                    let exists = if tab_id < 0 {
                        self.private_tabs.contains_key(&tab_id)
                    } else {
                        self.storage.get_tab(tab_id)?.is_some()
                    };
                    if exists {
                        effects = plan_tab_switch(&metas, self.active_tab_id, tab_id, self.preset);
                        self.apply_effects(&effects);
                        self.active_tab_id = Some(tab_id);
                    }
                }
                Ok(ResponseData::Navigation { resolved, effects })
            }
            Command::RecordNavigation { tab_id, url, title } => {
                let clean = omnibox_sec::strip_tracking_params(&url);
                let exists = if tab_id < 0 {
                    if let Some(pt) = self.private_tabs.get_mut(&tab_id) {
                        if !title.is_empty() {
                            pt.title = title;
                        } else if pt.url.as_deref() != Some(clean.as_str()) {
                            pt.title.clear();
                        }
                        if pt.url.as_deref() != Some(clean.as_str()) {
                            pt.session_state = None;
                            pt.scroll_y = 0.0;
                        }
                        pt.url = Some(clean);
                        pt.last_active_ms = core_storage::now_ms();
                        true
                    } else {
                        false
                    }
                } else if self.storage.get_tab(tab_id)?.is_some() {
                    let same_url = self.last_recorded_url.get(&tab_id).map(String::as_str) == Some(clean.as_str());
                    self.storage.update_tab_navigation(tab_id, &clean, &title)?;
                    if !self.preferences.pause_history {
                        if !same_url {
                            self.storage.record_history(&clean, &title)?;
                            self.last_recorded_url.insert(tab_id, clean);
                        } else if !title.is_empty() {
                            self.storage.update_history_title(&clean, &title)?;
                        }
                    }
                    true
                } else {
                    false
                };
                if exists {
                    self.live_tabs.insert(tab_id);
                }
                Ok(ResponseData::Ok)
            }
            Command::QuerySuggestions {
                prefix,
                limit,
                include_history,
            } => {
                let cap = limit.unwrap_or(8);
                let bookmarks: Vec<(String, String)> = self
                    .storage
                    .list_bookmarks(50)?
                    .into_iter()
                    .map(|b| (b.url, b.title))
                    .collect();
                let history: Vec<(String, String)> = if include_history.unwrap_or(true) {
                    self.storage
                        .list_history(&prefix, 50)?
                        .into_iter()
                        .map(|h| (h.url, h.title))
                        .collect()
                } else {
                    Vec::new()
                };
                let items = rank_suggestions(&prefix, &bookmarks, &history, cap);
                Ok(ResponseData::Suggestions { items })
            }
            Command::CreateTab {
                is_private,
                is_popup,
                initial_url,
            } => {
                let prev = self.active_tab_id;
                let init_url = initial_url
                    .map(|u| u.trim().to_string())
                    .filter(|u| !u.is_empty());
                let tab = if is_private {
                    let id = self.next_private_tab_id;
                    self.next_private_tab_id -= 1;
                    for pt in self.private_tabs.values_mut() {
                        pt.is_active = false;
                    }
                    let rec = TabRecord {
                        id,
                        url: init_url,
                        title: String::new(),
                        is_private: true,
                        is_active: true,
                        session_state: None,
                        scroll_y: 0.0,
                        last_active_ms: core_storage::now_ms(),
                    };
                    self.private_tabs.insert(id, rec.clone());
                    rec
                } else {
                    for pt in self.private_tabs.values_mut() {
                        pt.is_active = false;
                    }
                    self.storage.create_tab(init_url.as_deref(), false)?
                };
                let effects = if is_popup {
                    let metas = self.runtime_metas()?;
                    let mut e = plan_tab_switch(&metas, prev, tab.id, self.preset);
                    // Never synchronously EvictAndClose `prev` inside its own onNewSession callback,
                    // and let the caller attach/open the new popup session.
                    e.retain(|eff| match eff {
                        EngineEffect::ActivateOrRestore { tab_id } if *tab_id == tab.id => false,
                        EngineEffect::EvictAndClose { tab_id } if Some(*tab_id) == prev => false,
                        _ => true,
                    });
                    self.apply_effects(&e);
                    self.live_tabs.insert(tab.id);
                    e
                } else if let Some(prev_id) = prev.filter(|p| self.live_tabs.contains(p)) {
                    vec![EngineEffect::Deactivate { tab_id: prev_id }]
                } else {
                    Vec::new()
                };
                self.active_tab_id = Some(tab.id);
                let tab_count = self.tab_count()?;
                Ok(ResponseData::TabChanged {
                    active_tab: Some(tab),
                    tab_count,
                    effects,
                })
            }
            Command::SelectTab { tab_id } => {
                let prev = self.active_tab_id;
                let tab = if tab_id < 0 {
                    let ts = core_storage::now_ms();
                    for (id, pt) in self.private_tabs.iter_mut() {
                        pt.is_active = *id == tab_id;
                        if pt.is_active {
                            pt.last_active_ms = ts;
                        }
                    }
                    self.private_tabs.get(&tab_id).cloned()
                } else {
                    for pt in self.private_tabs.values_mut() {
                        pt.is_active = false;
                    }
                    self.storage.set_active_tab(tab_id)?;
                    self.storage.get_tab(tab_id)?
                };
                let metas = self.runtime_metas()?;
                let effects = if let Some(ref t) = tab {
                    if t.url.is_some() || t.session_state.is_some() {
                        let e = plan_tab_switch(&metas, prev, tab_id, self.preset);
                        self.apply_effects(&e);
                        e
                    } else if let Some(prev_id) = prev.filter(|&p| p != tab_id && self.live_tabs.contains(&p)) {
                        vec![EngineEffect::Deactivate { tab_id: prev_id }]
                    } else {
                        Vec::new()
                    }
                } else {
                    Vec::new()
                };
                if tab.is_some() {
                    self.active_tab_id = Some(tab_id);
                }
                let tab_count = self.tab_count()?;
                Ok(ResponseData::TabChanged {
                    active_tab: tab,
                    tab_count,
                    effects,
                })
            }
            Command::CloseTab { tab_id } => {
                let was_active = self.active_tab_id == Some(tab_id);
                self.live_tabs.remove(&tab_id);
                self.tab_flags.remove(&tab_id);
                self.last_recorded_url.remove(&tab_id);
                let mut effects = vec![EngineEffect::EvictAndClose { tab_id }];
                let next_active = if tab_id < 0 {
                    self.private_tabs.remove(&tab_id);
                    if self.private_tabs.is_empty() {
                        self.private_shield_whitelist.clear();
                    }
                    if was_active {
                        if let Some(next_priv) = self.private_tabs.values().max_by_key(|t| t.last_active_ms).map(|t| t.id) {
                            for (id, pt) in self.private_tabs.iter_mut() {
                                pt.is_active = *id == next_priv;
                            }
                            self.private_tabs.get(&next_priv).cloned()
                        } else {
                            Some(self.storage.ensure_initial_tab()?)
                        }
                    } else {
                        self.current_active_tab()?
                    }
                } else {
                    if let Some(mut existing) = self.storage.get_tab(tab_id)? {
                        if existing.url.as_deref().is_some_and(omnibox_sec::is_site_page) {
                            existing.session_state = None;
                            self.closed_tabs.insert(0, existing);
                            self.closed_tabs.truncate(15);
                        }
                    }
                    let closed_next = self.storage.close_tab(tab_id)?;
                    if was_active {
                        closed_next
                    } else {
                        // Restore active flag on SQLite if the closed tab was inactive while another normal tab was active.
                        if let Some(cur_id) = self.active_tab_id.filter(|&id| id > 0) {
                            let _ = self.storage.set_active_tab(cur_id);
                        }
                        self.current_active_tab()?
                    }
                };
                if was_active {
                    self.active_tab_id = next_active.as_ref().map(|t| t.id);
                    if let Some(ref next) = next_active {
                        if next.url.is_some() || next.session_state.is_some() {
                            effects.push(EngineEffect::ActivateOrRestore { tab_id: next.id });
                            self.live_tabs.insert(next.id);
                        }
                    }
                }
                let tab_count = self.tab_count()?;
                Ok(ResponseData::TabChanged {
                    active_tab: next_active,
                    tab_count,
                    effects,
                })
            }
            Command::SiteTabCount => Ok(ResponseData::SiteTabCount {
                count: self.storage.count_sites(omnibox_sec::is_site_page)?
                    + self.private_tabs.values().filter(|tab| {
                        tab.url.as_deref().is_some_and(omnibox_sec::is_site_page)
                    }).count(),
            }),
            Command::ListTabs { include_private, sites_only } => Ok(ResponseData::Tabs {
                items: if sites_only { self.site_cards(include_private)? } else { self.all_tabs(include_private)? },
            }),
            Command::SaveTabState {
                tab_id,
                session_state,
                scroll_y,
            } => {
                if tab_id < 0 {
                    // Private tab session state stays strictly in RAM
                    if let Some(pt) = self.private_tabs.get_mut(&tab_id) {
                        pt.session_state = session_state;
                        pt.scroll_y = scroll_y;
                    }
                } else {
                    self.storage
                        .save_tab_state(tab_id, session_state.as_deref(), scroll_y)?;
                }
                Ok(ResponseData::Ok)
            }
            Command::MarkTabEvicted { tab_id } => {
                self.live_tabs.remove(&tab_id);
                self.tab_flags.remove(&tab_id);
                Ok(ResponseData::Ok)
            }
            Command::OnTrimMemory => {
                self.translation_cache.clear();
                let metas = self.runtime_metas()?;
                let effects = plan_low_memory(&metas, self.active_tab_id);
                self.apply_effects(&effects);
                Ok(ResponseData::Effects { effects })
            }
            Command::GetTheme => Ok(ResponseData::Theme {
                config: self.storage.get_theme()?,
            }),
            Command::UpdateTheme { config } => {
                self.storage.set_theme(&config)?;
                Ok(ResponseData::Theme { config })
            }
            Command::SetRamPreset { preset } => {
                self.preset = preset;
                self.storage
                    .set_setting("ram_preset", &serde_json::to_string(&preset)?)?;
                let active_user_exts = self.storage.count_enabled_extensions()?;
                Ok(ResponseData::GeckoConfig {
                    yaml: generate_geckoview_config_yaml(preset, active_user_exts),
                })
            }
            Command::Library { reading, query } => Ok(ResponseData::LibraryItems {
                items: self.storage.library(reading, &query)?,
            }),
            Command::GetPageState { url } => {
                let clean = omnibox_sec::strip_tracking_params(&url);
                Ok(ResponseData::PageState {
                    state: self.storage.page_library_state(&clean)?,
                })
            }
            Command::SaveNote { id, text } => {
                self.require_normal_tab()?;
                self.storage.save_note(id, &text)?;
                Ok(ResponseData::Ok)
            }
            Command::SaveReading => {
                let tab = self.require_normal_tab()?;
                self.storage.save_reading(&tab.title, tab.url.as_deref().unwrap_or_default())?;
                Ok(ResponseData::Ok)
            }
            Command::RemoveLibrary { id } => {
                self.require_normal_tab()?;
                self.storage.remove_library(id)?;
                Ok(ResponseData::Ok)
            }
            Command::ToggleBookmark { url, title } => {
                let clean = omnibox_sec::strip_tracking_params(&url);
                Ok(ResponseData::BookmarkToggled {
                    saved: self.storage.toggle_bookmark(&clean, &title)?,
                })
            }
            Command::ListBookmarks { limit } => Ok(ResponseData::Bookmarks {
                items: self.storage.list_bookmarks(limit.unwrap_or(50))?,
            }),
            Command::ListHistory { query, limit } => Ok(ResponseData::History {
                items: self.storage.list_history(&query, limit.unwrap_or(50))?,
            }),
            Command::GenerateGeckoConfig { active_extensions } => Ok(ResponseData::GeckoConfig {
                yaml: generate_geckoview_config_yaml(self.preset, active_extensions),
            }),
            Command::SetTabFlags {
                tab_id,
                is_playing_audio,
                has_unsaved_draft,
                keep_awake,
            } => {
                let exists = if tab_id < 0 {
                    self.private_tabs.contains_key(&tab_id)
                } else {
                    self.storage.get_tab(tab_id)?.is_some()
                };
                if exists {
                    let entry = self.tab_flags.entry(tab_id).or_default();
                    if let Some(a) = is_playing_audio {
                        entry.is_playing_audio = a;
                    }
                    if let Some(d) = has_unsaved_draft {
                        entry.has_unsaved_draft = d;
                    }
                    if let Some(k) = keep_awake {
                        entry.keep_awake = k;
                    }
                }
                Ok(ResponseData::Ok)
            }
            Command::CheckAdblock {
                url,
                page_url,
                is_private,
            } => {
                let effective = self.effective_whitelist(is_private);
                let outcome = if self.shield_enabled {
                    self.adblock.check(&url, page_url.as_deref(), effective)
                } else {
                    MatchOutcome {
                        blocked: false,
                        rule: None,
                    }
                };
                if outcome.blocked && !is_private {
                    self.shield_total_blocked = self.shield_total_blocked.saturating_add(1);
                }
                Ok(ResponseData::AdblockCheck {
                    outcome,
                    total_blocked: self.shield_total_blocked,
                })
            }
            Command::CheckNavigation {
                url,
                trigger_url,
                is_popup,
                is_private,
            } => {
                let effective = self.effective_whitelist(is_private);
                let outcome = if self.shield_enabled {
                    self.adblock.check_navigation(
                        &url,
                        trigger_url.as_deref(),
                        is_popup,
                        effective,
                    )
                } else {
                    MatchOutcome {
                        blocked: false,
                        rule: None,
                    }
                };
                if outcome.blocked && !is_private {
                    self.shield_total_blocked = self.shield_total_blocked.saturating_add(1);
                }
                Ok(ResponseData::AdblockCheck {
                    outcome,
                    total_blocked: self.shield_total_blocked,
                })
            }
            Command::InspectScript { code } => Ok(ResponseData::UserScripts {
                result: self.storage.inspect_script(&code)?,
            }),
            Command::InstallScript { code, source, replace } => Ok(ResponseData::UserScripts {
                result: self.storage.install_script(&code, &source, replace)?.into(),
            }),
            Command::ListScripts { runtime, id } => Ok(ResponseData::UserScripts {
                result: serde_json::Value::Array(self.storage.scripts_for(runtime, id)?),
            }),
            Command::ToggleScript { id, enabled } => {
                self.storage.change_script(id, Some(enabled))?;
                Ok(ResponseData::UserScripts { result: id.into() })
            }
            Command::DeleteScript { id } => {
                self.storage.change_script(id, None)?;
                Ok(ResponseData::UserScripts { result: id.into() })
            }
            Command::GetShieldState { host } => Ok(self.build_shield_state(host.as_deref())),
            Command::ToggleShieldGlobal => {
                self.shield_enabled = !self.shield_enabled;
                self.storage.set_setting(
                    "shield_enabled",
                    if self.shield_enabled { "true" } else { "false" },
                )?;
                self.storage.set_setting(
                    "shield_total_blocked",
                    &self.shield_total_blocked.to_string(),
                )?;
                Ok(self.build_shield_state(None))
            }
            Command::ToggleShieldSite { host } => {
                let clean = normalize_host(&host);
                let is_private = self.active_tab_id.unwrap_or(0) < 0;
                if !clean.is_empty() {
                    if is_private {
                        if let Some(matched) =
                            matching_whitelist_entry(&clean, &self.private_shield_whitelist)
                        {
                            self.private_shield_whitelist.remove(&matched);
                        } else {
                            self.private_shield_whitelist.insert(clean);
                        }
                    } else {
                        if let Some(matched) = matching_whitelist_entry(&clean, &self.shield_whitelist) {
                            self.shield_whitelist.remove(&matched);
                        } else {
                            self.shield_whitelist.insert(clean);
                        }
                        let mut list: Vec<String> = self.shield_whitelist.iter().cloned().collect();
                        list.sort();
                        self.storage
                            .set_setting("shield_whitelist", &serde_json::to_string(&list)?)?;
                        self.storage.set_setting(
                            "shield_total_blocked",
                            &self.shield_total_blocked.to_string(),
                        )?;
                    }
                }
                Ok(self.build_shield_state(Some(&host)))
            }
            Command::RecordShieldBlocked { count } => {
                if count > 0 {
                    self.shield_total_blocked = self.shield_total_blocked.saturating_add(count);
                }
                self.storage.set_setting(
                    "shield_total_blocked",
                    &self.shield_total_blocked.to_string(),
                )?;
                // Lightweight response — avoid rebuilding/serializing full ShieldExport every 400ms on UI thread!
                Ok(ResponseData::ShieldCount {
                    total_blocked: self.shield_total_blocked,
                })
            }
            Command::ClearHistory => {
                self.storage.clear_history()?;
                self.last_recorded_url.clear();
                Ok(ResponseData::Ok)
            }
            Command::GetPreferences => Ok(ResponseData::Preferences {
                preferences: self.preferences.clone(),
            }),
            Command::SetSearchEngine { engine, is_private } => {
                self.update_preferences(|prefs| {
                    if is_private {
                        prefs.private_engine = engine;
                    } else {
                        prefs.engine = engine;
                    }
                })
            }
            Command::PauseHistory { paused } => {
                self.last_recorded_url.clear();
                self.update_preferences(|prefs| prefs.pause_history = paused)
            }
            Command::PinExtension { ext_id, pinned } => {
                if pinned && !self.storage.list_extensions()?.iter().any(|e| e.ext_id == ext_id) {
                    bail!("Unknown extension");
                }
                self.update_preferences(|prefs| {
                    if pinned {
                        prefs.pinned.insert(ext_id);
                    } else {
                        prefs.pinned.remove(&ext_id);
                    }
                })
            }
            Command::GetPrivacy => Ok(ResponseData::Privacy {
                config: self.storage.get_privacy()?,
            }),
            Command::UpdatePrivacy { config } => {
                self.storage.set_privacy(&config)?;
                Ok(ResponseData::Privacy { config })
            }
            Command::CloseAllPrivateTabs => {
                let mut ids: Vec<i64> = self.private_tabs.keys().copied().collect();
                ids.sort();
                let mut effects: Vec<EngineEffect> = Vec::new();
                for id in ids {
                    self.live_tabs.remove(&id);
                    self.tab_flags.remove(&id);
                    self.last_recorded_url.remove(&id);
                    self.private_tabs.remove(&id);
                    effects.push(EngineEffect::EvictAndClose { tab_id: id });
                }
                self.private_shield_whitelist.clear();
                let next_active = self.storage.ensure_initial_tab()?;
                self.active_tab_id = Some(next_active.id);
                if next_active.url.is_some() || next_active.session_state.is_some() {
                    effects.push(EngineEffect::ActivateOrRestore {
                        tab_id: next_active.id,
                    });
                    self.live_tabs.insert(next_active.id);
                }
                let tab_count = self.tab_count()?;
                Ok(ResponseData::TabChanged {
                    active_tab: Some(next_active),
                    tab_count,
                    effects,
                })
            }
            Command::ListClosedTabs => Ok(ResponseData::Tabs {
                items: self.closed_tabs.clone(),
            }),
            Command::RestoreClosedTab { tab_id } => {
                let pos = self.closed_tabs.iter().position(|t| t.id == tab_id);
                let restored_src = match pos {
                    Some(idx) => self.closed_tabs.remove(idx),
                    None => return Ok(ResponseData::TabChanged {
                        active_tab: None,
                        tab_count: self.tab_count()?,
                        effects: Vec::new(),
                    }),
                };
                for pt in self.private_tabs.values_mut() {
                    pt.is_active = false;
                }
                let tab = self
                    .storage
                    .create_tab(restored_src.url.as_deref(), false)?;
                if let Some(ref u) = restored_src.url {
                    self.storage
                        .update_tab_navigation(tab.id, u, &restored_src.title)?;
                }
                let full_tab = self.storage.get_tab(tab.id)?.unwrap_or(tab);
                let prev = self.active_tab_id;
                let metas = self.runtime_metas()?;
                let effects = plan_tab_switch(&metas, prev, full_tab.id, self.preset);
                self.apply_effects(&effects);
                self.active_tab_id = Some(full_tab.id);
                let tab_count = self.tab_count()?;
                Ok(ResponseData::TabChanged {
                    active_tab: Some(full_tab),
                    tab_count,
                    effects,
                })
            }
            Command::AddDownload {
                url,
                filename,
                mime_type,
                size_bytes,
                status,
            } => Ok(ResponseData::Download {
                item: self
                    .storage
                    .add_download(&url, &filename, &mime_type, size_bytes, &status, None)?,
            }),
            Command::ListDownloads { limit } => Ok(ResponseData::Downloads {
                items: self.storage.list_downloads(limit.unwrap_or(50))?,
            }),
            Command::ClearDownloads => {
                self.storage.clear_downloads()?;
                Ok(ResponseData::Ok)
            }
            Command::ClearAllBrowserData => {
                self.storage.clear_history()?;
                self.storage.clear_downloads()?;
                self.closed_tabs.clear();
                self.shield_whitelist.clear();
                self.private_shield_whitelist.clear();
                self.last_recorded_url.clear();
                self.translation_cache.clear();
                self.storage.set_setting("shield_whitelist", "[]")?;
                Ok(ResponseData::Ok)
            }
            Command::ReloadFilterLists { paths } => {
                use std::io::Read;
                const MAX_FILTER_BYTES: u64 = 6 * 1024 * 1024;
                const MAX_TOTAL_BYTES: u64 = 12 * 1024 * 1024;
                let canon_dir = self
                    .filter_dir
                    .as_ref()
                    .and_then(|d| std::fs::canonicalize(d).ok());
                let mut texts = Vec::new();
                let mut total_bytes: u64 = 0;
                for p in paths.into_iter().take(10) {
                    let canon_path = match std::fs::canonicalize(&p) {
                        Ok(c) => c,
                        Err(_) => continue,
                    };
                    if let Some(ref base) = canon_dir {
                        if !canon_path.starts_with(base) {
                            continue;
                        }
                    } else {
                        continue;
                    }
                    let Ok(file) = std::fs::File::open(&canon_path) else {
                        continue;
                    };
                    let Ok(meta) = file.metadata() else {
                        continue;
                    };
                    if !meta.is_file() {
                        continue;
                    }
                    let mut buf = Vec::new();
                    if file.take(MAX_FILTER_BYTES + 1).read_to_end(&mut buf).is_err() {
                        continue;
                    }
                    if buf.len() as u64 > MAX_FILTER_BYTES {
                        continue;
                    }
                    total_bytes = total_bytes.saturating_add(buf.len() as u64);
                    if total_bytes > MAX_TOTAL_BYTES {
                        break;
                    }
                    if let Ok(content) = String::from_utf8(buf) {
                        texts.push(content);
                    }
                }
                if !texts.is_empty() {
                    let refs: Vec<&str> = texts.iter().map(String::as_str).collect();
                    self.adblock = AdblockEngine::from_default_and_extra(&refs);
                    self.filters_updated_ms = core_storage::now_ms();
                    self.storage
                        .set_setting("filters_updated_ms", &self.filters_updated_ms.to_string())?;
                }
                Ok(self.build_shield_state(None))
            }
            Command::ParseExtensionInput { raw } => Ok(ResponseData::StoreInputParsed {
                parsed: parse_store_input(&raw),
            }),
            Command::InspectXpi {
                xpi_path,
                expected_sha256,
            } => {
                let safe_xpi = self.validate_ext_file_path(&xpi_path)?;
                let report = inspect_xpi(&safe_xpi, expected_sha256.as_deref())?;
                Ok(ResponseData::XpiInspected { report })
            }
            Command::VerifyAndConvertCrx { crx_path, out_dir, store_id } => {
                let safe_crx = self.validate_ext_file_path(&crx_path)?;
                let safe_out = self.validate_ext_dir_path(&out_dir)?;
                let report = verify_and_convert_crx(&safe_crx, &safe_out, store_id.as_deref())?;
                Ok(ResponseData::CrxConverted { report })
            }
            Command::UpsertExtension { record } => {
                self.storage.upsert_extension(&record)?;
                self.build_extensions_response()
            }
            Command::ListExtensions => self.build_extensions_response(),
            Command::SetExtensionEnabled { ext_id, enabled } => {
                self.storage.set_extension_enabled(&ext_id, enabled)?;
                self.build_extensions_response()
            }
            Command::RemoveExtension { ext_id } => {
                self.storage.remove_extension(&ext_id)?;
                if self.preferences.pinned.contains(&ext_id) {
                    self.update_preferences(|prefs| { prefs.pinned.remove(&ext_id); })?;
                }
                self.build_extensions_response()
            }
            Command::GetTranslateTarget => Ok(ResponseData::TranslateTarget {
                lang: self.translate_target_lang.clone(),
                languages: SUPPORTED_LANGUAGES.to_vec(),
            }),
            Command::SetTranslateTarget { lang } => {
                let norm = normalize_target_lang(&lang);
                self.translate_target_lang = norm.clone();
                self.storage.set_setting("translate_target_lang", &norm)?;
                Ok(ResponseData::TranslateTarget {
                    lang: norm,
                    languages: SUPPORTED_LANGUAGES.to_vec(),
                })
            }
            Command::PlanTranslation {
                target_lang,
                segments,
            } => {
                let plan = plan_translation(&mut self.translation_cache, &target_lang, &segments);
                Ok(ResponseData::TranslationPlanned { plan })
            }
            Command::ApplyTranslationResponse {
                target_lang,
                items,
                raw_json,
                is_private,
            } => {
                let applied = apply_gtx_response(
                    &mut self.translation_cache,
                    &target_lang,
                    &items,
                    &raw_json,
                    is_private,
                )
                .map_err(|e| anyhow::anyhow!(e))?;
                Ok(ResponseData::TranslationApplied { applied })
            }
        }
    }

    fn build_extensions_response(&self) -> Result<ResponseData> {
        let items = self.storage.list_extensions()?;
        let active_user_exts = items.iter().filter(|e| e.enabled).count();
        let gecko_config_yaml = generate_geckoview_config_yaml(self.preset, active_user_exts);
        Ok(ResponseData::Extensions {
            items,
            gecko_config_yaml,
        })
    }

    fn validate_ext_file_path(&self, raw_path: &str) -> Result<std::path::PathBuf> {
        let Some(ref base) = self.ext_dir else {
            bail!("extensions directory unavailable in in-memory mode");
        };
        std::fs::create_dir_all(base)?;
        let canon_base = std::fs::canonicalize(base)?;
        let canon_file = std::fs::canonicalize(raw_path)?;
        if !canon_file.is_file() || !canon_file.starts_with(&canon_base) {
            bail!("path escapes extensions directory");
        }
        Ok(canon_file)
    }

    fn validate_ext_dir_path(&self, raw_dir: &str) -> Result<std::path::PathBuf> {
        use std::path::Component;
        let Some(ref base) = self.ext_dir else {
            bail!("extensions directory unavailable in in-memory mode");
        };
        std::fs::create_dir_all(base)?;
        let canon_base = std::fs::canonicalize(base)?;
        let target = std::path::PathBuf::from(raw_dir);
        if target
            .components()
            .any(|c| matches!(c, Component::ParentDir))
        {
            bail!("target directory contains '..'");
        }
        // Check containment against nearest existing ancestor BEFORE creating directories
        let mut probe = target.as_path();
        while !probe.exists() {
            probe = probe
                .parent()
                .ok_or_else(|| anyhow::anyhow!("target directory has no valid parent"))?;
        }
        let canon_ancestor = std::fs::canonicalize(probe)?;
        if !canon_ancestor.starts_with(&canon_base) {
            bail!("target directory escapes extensions directory");
        }
        std::fs::create_dir_all(&target)?;
        let canon_target = std::fs::canonicalize(&target)?;
        if canon_target == canon_base || !canon_target.starts_with(&canon_base) {
            bail!("target directory escapes extensions directory");
        }
        Ok(canon_target)
    }

    fn site_cards(&self, include_private: bool) -> Result<Vec<TabRecord>> {
        let mut items = self.storage.tab_summaries()?;
        if include_private {
            let first_private = items.len();
            items.extend(self.private_tabs.values().map(|tab| TabRecord {
                id: tab.id,
                url: tab.url.clone(),
                title: tab.title.clone(),
                is_private: true,
                is_active: tab.is_active,
                session_state: None,
                scroll_y: tab.scroll_y,
                last_active_ms: tab.last_active_ms,
            }));
            items[first_private..].sort_by_key(|t| std::cmp::Reverse(t.id));
        }
        items.retain(|tab| tab.url.as_deref().is_some_and(omnibox_sec::is_site_page));
        Ok(items)
    }

    fn all_tabs(&self, include_private: bool) -> Result<Vec<TabRecord>> {
        let mut items = self.storage.list_tabs(false)?;
        if include_private {
            let mut privs: Vec<TabRecord> = self.private_tabs.values().cloned().collect();
            privs.sort_by_key(|t| std::cmp::Reverse(t.id)); // -1, -2, ...
            items.extend(privs);
        }
        Ok(items)
    }

    fn update_preferences(&mut self, edit: impl FnOnce(&mut BrowserPreferences)) -> Result<ResponseData> {
        let mut next = self.preferences.clone();
        edit(&mut next);
        self.storage.set_setting("browser_preferences", &serde_json::to_string(&next)?)?;
        self.preferences = next.clone();
        Ok(ResponseData::Preferences { preferences: next })
    }

    fn require_normal_tab(&self) -> Result<TabRecord> {
        match self.current_active_tab()? {
            Some(tab) if !tab.is_private => Ok(tab),
            _ => bail!("A non-private tab is required"),
        }
    }

    fn current_active_tab(&self) -> Result<Option<TabRecord>> {
        match self.active_tab_id {
            Some(id) if id < 0 => Ok(self.private_tabs.get(&id).cloned()),
            Some(id) => self.storage.get_tab(id),
            None => Ok(None),
        }
    }

    fn effective_whitelist(&self, is_private: bool) -> &HashSet<String> {
        if is_private {
            &self.private_shield_whitelist
        } else {
            &self.shield_whitelist
        }
    }

    fn build_shield_state(&self, host: Option<&str>) -> ResponseData {
        let is_private = self.active_tab_id.unwrap_or(0) < 0;
        let wl = self.effective_whitelist(is_private);
        let host_whitelisted = host
            .map(normalize_host)
            .filter(|h| !h.is_empty())
            .map(|h| matching_whitelist_entry(&h, wl).is_some())
            .unwrap_or(false);
        let mut export = self
            .adblock
            .export_for_extension(self.shield_enabled, &self.shield_whitelist);
        let mut priv_wl: Vec<String> = self.private_shield_whitelist.iter().cloned().collect();
        priv_wl.sort();
        export.private_whitelist = priv_wl;
        ResponseData::ShieldState {
            enabled: self.shield_enabled,
            host_whitelisted,
            total_blocked: self.shield_total_blocked,
            rule_count: self.adblock.rule_count(),
            export,
        }
    }

    fn tab_count(&self) -> Result<usize> {
        Ok(self.storage.count_tabs(false)? + self.private_tabs.len())
    }

    fn runtime_metas(&self) -> Result<Vec<TabRuntimeMeta>> {
        let mut tabs = self.storage.list_tabs_meta(false)?;
        tabs.extend(self.private_tabs.values().map(|t| TabRecord {
            id: t.id,
            url: None,
            title: String::new(),
            is_private: true,
            is_active: t.is_active,
            session_state: None,
            scroll_y: t.scroll_y,
            last_active_ms: t.last_active_ms,
        }));
        Ok(tabs
            .into_iter()
            .map(|t| {
                let flags = self.tab_flags.get(&t.id).copied().unwrap_or_default();
                TabRuntimeMeta {
                    is_live: self.live_tabs.contains(&t.id),
                    tab_id: t.id,
                    last_active_ms: t.last_active_ms,
                    is_playing_audio: flags.is_playing_audio,
                    has_unsaved_draft: flags.has_unsaved_draft,
                    keep_awake: flags.keep_awake,
                }
            })
            .collect())
    }

    fn apply_effects(&mut self, effects: &[EngineEffect]) {
        for e in effects {
            match e {
                EngineEffect::ActivateOrRestore { tab_id } => {
                    self.live_tabs.insert(*tab_id);
                }
                EngineEffect::EvictAndClose { tab_id } => {
                    self.live_tabs.remove(tab_id);
                }
                EngineEffect::Deactivate { .. } => {}
            }
        }
    }
}

fn normalize_host(raw: &str) -> String {
    raw.trim()
        .trim_end_matches('.')
        .to_ascii_lowercase()
        .trim_start_matches("www.")
        .to_string()
}

fn matching_whitelist_entry(host: &str, whitelist: &HashSet<String>) -> Option<String> {
    let mut cur = host.trim_end_matches('.');
    loop {
        if whitelist.contains(cur) {
            return Some(cur.to_string());
        }
        let (_, rest) = cur.split_once('.')?;
        cur = rest;
    }
}

// =========================================================================
// C ABI FOR ANDROID JNI BRIDGE (zero JNA overhead)
// =========================================================================
pub struct CoreHandle(Mutex<QuellCore>);

/// Opens a persistent `QuellCore` backed by SQLite at `db_path`.
///
/// # Safety
/// `db_path` must be either null or a valid, NUL-terminated UTF-8 C string readable
/// for the duration of this call. Returned non-null handle must be freed once via
/// `quell_core_close`.
#[no_mangle]
pub unsafe extern "C" fn quell_core_open(db_path: *const c_char) -> *mut CoreHandle {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if db_path.is_null() {
            return std::ptr::null_mut();
        }
        let Ok(path) = CStr::from_ptr(db_path).to_str() else {
            return std::ptr::null_mut();
        };
        match QuellCore::open(path) {
            Ok(core) => Box::into_raw(Box::new(CoreHandle(Mutex::new(core)))),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

/// Dispatches a JSON command against an open `CoreHandle` and returns a newly allocated JSON C string.
///
/// # Safety
/// `handle` must be null or a live pointer returned by `quell_core_open` that has not been
/// closed via `quell_core_close`. `cmd_json` must be null or a valid NUL-terminated UTF-8 C string.
/// The returned non-null string must be freed once via `quell_string_free`.
#[no_mangle]
pub unsafe extern "C" fn quell_core_dispatch(
    handle: *mut CoreHandle,
    cmd_json: *const c_char,
) -> *mut c_char {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if handle.is_null() || cmd_json.is_null() {
            return CString::new(r#"{"ok":false,"error":"null_arg"}"#)
                .map(CString::into_raw)
                .unwrap_or(std::ptr::null_mut());
        }
        let handle_ref = &*handle;
        let Ok(input) = CStr::from_ptr(cmd_json).to_str() else {
            return CString::new(r#"{"ok":false,"error":"invalid_utf8"}"#)
                .map(CString::into_raw)
                .unwrap_or(std::ptr::null_mut());
        };
        let reply = match handle_ref.0.lock() {
            Ok(mut core) => core.dispatch_json(input),
            Err(_) => r#"{"ok":false,"error":"lock_poisoned"}"#.to_string(),
        };
        CString::new(reply)
            .map(CString::into_raw)
            .unwrap_or(std::ptr::null_mut())
    }))
    .unwrap_or_else(|_| {
        CString::new(r#"{"ok":false,"error":"panic"}"#)
            .map(CString::into_raw)
            .unwrap_or(std::ptr::null_mut())
    })
}

/// Frees a C string previously returned by `quell_core_dispatch`.
///
/// # Safety
/// `ptr` must be null or a pointer returned by `quell_core_dispatch` that has not yet been freed.
#[no_mangle]
pub unsafe extern "C" fn quell_string_free(ptr: *mut c_char) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if !ptr.is_null() {
            let _ = CString::from_raw(ptr);
        }
    }));
}

/// Closes and frees a `CoreHandle` previously returned by `quell_core_open`.
///
/// # Safety
/// `handle` must be null or a live pointer returned by `quell_core_open` that is not used
/// concurrently or after this call completes.
#[no_mangle]
pub unsafe extern "C" fn quell_core_close(handle: *mut CoreHandle) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if !handle.is_null() {
            let _ = Box::from_raw(handle);
        }
    }));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tab_cards_ignore_home_and_search_without_losing_back_history() -> Result<()> {
        let mut core = QuellCore::open_in_memory()?;
        let mut dispatch = |cmd: serde_json::Value| -> Result<serde_json::Value> {
            let response: serde_json::Value = serde_json::from_str(&core.dispatch_json(&cmd.to_string()))?;
            assert_eq!(response["ok"], true, "{response}");
            Ok(response["data"].clone())
        };
        let id = dispatch(serde_json::json!({"cmd":"bootstrap"}))?["active_tab"]["id"].as_i64().unwrap();
        let cards = serde_json::json!({"cmd":"list_tabs","include_private":true,"sites_only":true});
        assert_eq!(dispatch(cards.clone())?["items"], serde_json::json!([]));
        for (url, count) in [
            ("https://www.google.com/search?q=quell", 0),
            ("https://www.google.com/search?q=quell&udm=50", 0),
            ("https://www.google.com/search?udm=50&hl=ru", 0),
            ("https://www.google.com/webhp?hl=ru", 0),
            ("https://google.com/", 0),
            ("https://www.google.com/maps/", 1),
            ("https://github.com/search?q=quell", 1),
            ("https://startpage.com.example.org/sp/search?query=quell", 1),
            ("https://www.startpage.com/sp/search?query=quell", 0),
            ("https://accounts.google.com/", 1),
        ] {
            dispatch(serde_json::json!({"cmd":"record_navigation","tab_id":id,"url":url,"title":""}))?;
            assert_eq!(dispatch(cards.clone())?["items"].as_array().unwrap().len(), count, "{url}");
            assert_eq!(dispatch(serde_json::json!({"cmd":"site_tab_count"}))?["count"], count, "{url}");
        }
        let private = dispatch(serde_json::json!({"cmd":"create_tab","is_private":true}))?["active_tab"]["id"].as_i64().unwrap();
        dispatch(serde_json::json!({"cmd":"resolve_and_navigate","tab_id":private,"raw_input":"some query"}))?;
        assert_eq!(dispatch(cards.clone())?["items"].as_array().unwrap().len(), 1);
        assert_eq!(dispatch(serde_json::json!({"cmd":"list_tabs","include_private":true}))?["items"].as_array().unwrap().len(), 2);
        Ok(())
    }

    #[test]
    fn search_choices_are_independent_for_normal_and_private_tabs() -> Result<()> {
        let mut core = QuellCore::open_in_memory()?;
        let mut dispatch = |cmd: serde_json::Value| -> Result<serde_json::Value> {
            let response: serde_json::Value = serde_json::from_str(&core.dispatch_json(&cmd.to_string()))?;
            assert_eq!(response["ok"], true, "{response}");
            Ok(response["data"].clone())
        };
        let normal = dispatch(serde_json::json!({"cmd":"bootstrap"}))?["active_tab"]["id"].as_i64().unwrap();
        let private = dispatch(serde_json::json!({"cmd":"create_tab","is_private":true}))?["active_tab"]["id"].as_i64().unwrap();
        let choices = [
            ("duck_duck_go", "duckduckgo.com"), ("google", "www.google.com"),
            ("yandex", "yandex.ru"), ("bing", "www.bing.com"), ("brave", "search.brave.com"),
            ("startpage", "www.startpage.com"), ("qwant", "www.qwant.com"),
            ("ecosia", "www.ecosia.org"), ("kagi", "kagi.com"), ("mojeek", "www.mojeek.com"),
        ];
        for (i, (engine, domain)) in choices.iter().enumerate() {
            let (other, other_domain) = choices[(i + 1) % choices.len()];
            for (name, private_mode) in [(*engine, false), (other, true)] {
                dispatch(serde_json::json!({"cmd":"set_search_engine", "engine":name, "is_private":private_mode}))?;
            }
            for (tab, expected) in [(normal, *domain), (private, other_domain)] {
                let nav = dispatch(serde_json::json!({
                    "cmd":"resolve_and_navigate", "tab_id":tab, "raw_input":"quell search"
                }))?;
                let url = nav["resolved"]["url"].as_str().unwrap();
                let cards = dispatch(serde_json::json!({"cmd":"list_tabs","include_private":true,"sites_only":true}))?;
                assert_eq!(cards["items"], serde_json::json!([]), "{url}");
                assert!(url.starts_with(&format!("https://{expected}/")), "{url}");
            }
        }
        Ok(())
    }

    #[test]
    fn shield_exceptions_are_isolated_between_profiles() -> Result<()> {
        let mut core = QuellCore::open_in_memory()?;
        core.handle(Command::Bootstrap)?;
        core.handle(Command::ToggleShieldSite { host: "regular.example".into() })?;
        core.handle(Command::CreateTab { is_private: true, is_popup: false, initial_url: None })?;
        core.handle(Command::ToggleShieldSite { host: "private.example".into() })?;
        assert!(!core.effective_whitelist(true).contains("regular.example"));
        assert!(!core.effective_whitelist(false).contains("private.example"));
        assert!(core.effective_whitelist(true).contains("private.example"));
        core.handle(Command::CloseAllPrivateTabs)?;
        assert!(core.effective_whitelist(true).is_empty());
        assert!(core.effective_whitelist(false).contains("regular.example"));
        Ok(())
    }

    #[test]
    fn full_vertical_slice_json_dispatch() -> Result<()> {
        let mut core = QuellCore::open_in_memory()?;

        let boot: serde_json::Value =
            serde_json::from_str(&core.dispatch_json(r#"{"cmd":"bootstrap"}"#))?;
        assert_eq!(boot["ok"], true);
        let tab_id = boot["data"]["active_tab"]["id"].as_i64().unwrap();
        assert_eq!(boot["data"]["theme"]["accent"], "#ffffff");
        assert!(boot["data"]["gecko_config_yaml"]
            .as_str()
            .unwrap()
            .contains("dom.ipc.keepProcessesAlive.extension: 0"));
        assert!(boot["data"]["gecko_config_yaml"]
            .as_str()
            .unwrap()
            .contains("xpinstall.signatures.required: false"));

        let nav: serde_json::Value = serde_json::from_str(&core.dispatch_json(&format!(
            r#"{{"cmd":"resolve_and_navigate","tab_id":{tab_id},"raw_input":"example.org/?utm_source=x&q=1"}}"#
        )))?;
        assert_eq!(nav["ok"], true);
        assert_eq!(nav["data"]["resolved"]["url"], "https://example.org/?q=1");

        let rec: serde_json::Value = serde_json::from_str(&core.dispatch_json(&format!(
            r#"{{"cmd":"record_navigation","tab_id":{tab_id},"url":"https://example.org/?q=1","title":"Example Site"}}"#
        )))?;
        assert_eq!(rec["ok"], true);

        let sug: serde_json::Value = serde_json::from_str(
            &core.dispatch_json(r#"{"cmd":"query_suggestions","prefix":"exam","limit":5}"#),
        )?;
        assert_eq!(sug["data"]["items"].as_array().unwrap().len(), 1);

        // CloseTab must evict closed tab and activate the remaining tab with a URL
        let t2: serde_json::Value =
            serde_json::from_str(&core.dispatch_json(r#"{"cmd":"create_tab","is_private":false}"#))?;
        let t2_id = t2["data"]["active_tab"]["id"].as_i64().unwrap();
        let closed: serde_json::Value = serde_json::from_str(&core.dispatch_json(&format!(
            r#"{{"cmd":"close_tab","tab_id":{t2_id}}}"#
        )))?;
        assert_eq!(closed["ok"], true);
        let effects = closed["data"]["effects"].as_array().unwrap();
        assert_eq!(effects[0]["effect"], "evict_and_close");
        assert_eq!(effects[1]["effect"], "activate_or_restore");
        assert_eq!(effects[1]["tab_id"], tab_id);

        // Emoji & Cyrillic round-trip through JSON dispatcher
        let rec_emoji: serde_json::Value = serde_json::from_str(&core.dispatch_json(&format!(
            r#"{{"cmd":"record_navigation","tab_id":{tab_id},"url":"https://ru.wikipedia.org/wiki/Rust","title":"🚀 Википедия Rust"}}"#
        )))?;
        assert_eq!(rec_emoji["ok"], true);
        let sug_ru: serde_json::Value = serde_json::from_str(
            &core.dispatch_json(r#"{"cmd":"query_suggestions","prefix":"вики","limit":5}"#),
        )?;
        assert_eq!(sug_ru["data"]["items"].as_array().unwrap().len(), 1);

        // Adblock check + per-site whitelist toggle + counter
        let blk: serde_json::Value = serde_json::from_str(&core.dispatch_json(
            r#"{"cmd":"check_adblock","url":"https://mc.yandex.ru/metrika/tag.js","page_url":"https://habr.com/ru/"}"#,
        ))?;
        assert_eq!(blk["data"]["outcome"]["blocked"], true);
        assert_eq!(blk["data"]["total_blocked"], 1);

        let wl: serde_json::Value = serde_json::from_str(&core.dispatch_json(
            r#"{"cmd":"toggle_shield_site","host":"habr.com"}"#,
        ))?;
        assert_eq!(wl["data"]["host_whitelisted"], true);

        let allow_after_wl: serde_json::Value = serde_json::from_str(&core.dispatch_json(
            r#"{"cmd":"check_adblock","url":"https://mc.yandex.ru/metrika/tag.js","page_url":"https://habr.com/ru/"}"#,
        ))?;
        assert_eq!(allow_after_wl["data"]["outcome"]["blocked"], false);

        // Subdomain reflects parent whitelist and toggling subdomain clears parent rule cleanly
        let sub_state: serde_json::Value = serde_json::from_str(&core.dispatch_json(
            r#"{"cmd":"get_shield_state","host":"m.habr.com"}"#,
        ))?;
        assert_eq!(sub_state["data"]["host_whitelisted"], true);
        let sub_toggle: serde_json::Value = serde_json::from_str(&core.dispatch_json(
            r#"{"cmd":"toggle_shield_site","host":"m.habr.com"}"#,
        ))?;
        assert_eq!(sub_toggle["data"]["host_whitelisted"], false);

        // Private tabs must live strictly in RAM (zero SQLite rows & zero history)
        let priv_tab: serde_json::Value =
            serde_json::from_str(&core.dispatch_json(r#"{"cmd":"create_tab","is_private":true}"#))?;
        let priv_id = priv_tab["data"]["active_tab"]["id"].as_i64().unwrap();
        assert!(priv_id < 0);
        core.dispatch_json(&format!(
            r#"{{"cmd":"record_navigation","tab_id":{priv_id},"url":"https://secret.example.org/","title":"Secret Page"}}"#
        ));
        let db_tabs = core.storage.list_tabs(true)?;
        assert!(db_tabs.iter().all(|t| !t.is_private));
        let hist_secret = core.storage.list_history("secret", 10)?;
        assert!(hist_secret.is_empty());

        // include_history: false hides normal history from suggestions in private mode
        let sug_no_hist: serde_json::Value = serde_json::from_str(&core.dispatch_json(
            r#"{"cmd":"query_suggestions","prefix":"вики","limit":5,"include_history":false}"#,
        ))?;
        assert!(sug_no_hist["data"]["items"].as_array().unwrap().is_empty());

        let closed_priv: serde_json::Value = serde_json::from_str(&core.dispatch_json(
            r#"{"cmd":"close_all_private_tabs"}"#,
        ))?;
        assert_eq!(closed_priv["ok"], true);
        assert!(core.private_tabs.is_empty());
        assert!(core.closed_tabs.is_empty());

        // Phase 4: Store URL parsing + extension lifecycle toggles extension keepalive 0 -> 1 -> 0
        let parsed_amo: serde_json::Value = serde_json::from_str(&core.dispatch_json(
            r#"{"cmd":"parse_extension_input","raw":"https://addons.mozilla.org/ru/firefox/addon/darkreader/"}"#,
        ))?;
        assert_eq!(parsed_amo["ok"], true);
        assert_eq!(parsed_amo["data"]["parsed"]["kind"], "amo_slug");
        assert_eq!(parsed_amo["data"]["parsed"]["slug"], "darkreader");

        let parsed_cws: serde_json::Value = serde_json::from_str(&core.dispatch_json(
            r#"{"cmd":"parse_extension_input","raw":"https://chromewebstore.google.com/detail/json-viewer/eimadpbcbfnmbkopoojfekhnkhdbieeh"}"#,
        ))?;
        assert_eq!(parsed_cws["ok"], true);
        assert_eq!(parsed_cws["data"]["parsed"]["kind"], "chrome_id");
        assert_eq!(parsed_cws["data"]["parsed"]["id"], "eimadpbcbfnmbkopoojfekhnkhdbieeh");

        let upsert: serde_json::Value = serde_json::from_str(&core.dispatch_json(
            r#"{"cmd":"upsert_extension","record":{"ext_id":"addon@darkreader.org","name":"Dark Reader","version":"4.9.138","source":"amo","enabled":true,"converted_from_crx":false,"compatibility":"full","warnings":[],"local_path":null,"installed_ms":0}}"#,
        ))?;
        assert_eq!(upsert["ok"], true);
        assert!(upsert["data"]["gecko_config_yaml"]
            .as_str()
            .unwrap()
            .contains("dom.ipc.keepProcessesAlive.extension: 1"));

        let listed: serde_json::Value = serde_json::from_str(&core.dispatch_json(
            r#"{"cmd":"list_extensions"}"#,
        ))?;
        assert_eq!(listed["data"]["items"].as_array().unwrap().len(), 1);

        let disabled: serde_json::Value = serde_json::from_str(&core.dispatch_json(
            r#"{"cmd":"set_extension_enabled","ext_id":"addon@darkreader.org","enabled":false}"#,
        ))?;
        assert_eq!(disabled["ok"], true);
        assert!(disabled["data"]["gecko_config_yaml"]
            .as_str()
            .unwrap()
            .contains("dom.ipc.keepProcessesAlive.extension: 0"));

        let removed: serde_json::Value = serde_json::from_str(&core.dispatch_json(
            r#"{"cmd":"remove_extension","ext_id":"addon@darkreader.org"}"#,
        ))?;
        assert_eq!(removed["ok"], true);
        assert_eq!(
            serde_json::from_str::<serde_json::Value>(
                &core.dispatch_json(r#"{"cmd":"list_extensions"}"#)
            )?["data"]["items"]
                .as_array()
                .unwrap()
                .len(),
            0
        );
        Ok(())
    }
}
