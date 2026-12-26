use anyhow::Result;
use core_storage::{BookmarkRecord, HistoryRecord, Storage, TabRecord, ThemeConfig};
use memory_governor::{
    generate_geckoview_config_yaml, plan_low_memory, plan_tab_switch, EngineEffect, RamPreset,
    TabRuntimeMeta,
};
use omnibox_sec::{rank_suggestions, resolve_input, ResolvedNavigation, Suggestion};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::sync::Mutex;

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
    },
    CreateTab {
        is_private: bool,
    },
    SelectTab {
        tab_id: i64,
    },
    CloseTab {
        tab_id: i64,
    },
    ListTabs {
        include_private: bool,
    },
    SaveTabState {
        tab_id: i64,
        session_state: Option<String>,
        scroll_y: f64,
    },
    OnTrimMemory,
    GetTheme,
    UpdateTheme {
        config: ThemeConfig,
    },
    SetRamPreset {
        preset: RamPreset,
    },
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
}

#[derive(Debug, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum ResponseData {
    Bootstrap {
        active_tab: TabRecord,
        tab_count: usize,
        theme: ThemeConfig,
        preset: RamPreset,
        gecko_config_yaml: String,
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
    BookmarkToggled {
        saved: bool,
    },
    Bookmarks {
        items: Vec<BookmarkRecord>,
    },
    History {
        items: Vec<HistoryRecord>,
    },
    GeckoConfig {
        yaml: String,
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

pub struct QuellCore {
    storage: Storage,
    preset: RamPreset,
    live_tabs: HashSet<i64>,
    active_tab_id: Option<i64>,
}

impl QuellCore {
    pub fn open(db_path: &str) -> Result<Self> {
        let storage = Storage::open(db_path)?;
        let preset = storage
            .get_setting("ram_preset")?
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        Ok(Self {
            storage,
            preset,
            live_tabs: HashSet::new(),
            active_tab_id: None,
        })
    }

    pub fn open_in_memory() -> Result<Self> {
        Ok(Self {
            storage: Storage::open_in_memory()?,
            preset: RamPreset::default(),
            live_tabs: HashSet::new(),
            active_tab_id: None,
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
                let tab_count = self.storage.list_tabs(false)?.len();
                let theme = self.storage.get_theme()?;
                let gecko_config_yaml = generate_geckoview_config_yaml(self.preset, 0);
                Ok(ResponseData::Bootstrap {
                    active_tab,
                    tab_count,
                    theme,
                    preset: self.preset,
                    gecko_config_yaml,
                })
            }
            Command::ResolveAndNavigate { tab_id, raw_input } => {
                let resolved = resolve_input(&raw_input, None);
                let mut effects = Vec::new();
                if let ResolvedNavigation::OpenUrl { ref url }
                | ResolvedNavigation::Search { ref url, .. } = resolved
                {
                    self.storage.update_tab_navigation(tab_id, url, "")?;
                    let metas = self.runtime_metas()?;
                    effects = plan_tab_switch(&metas, self.active_tab_id, tab_id, self.preset);
                    self.apply_effects(&effects);
                    self.active_tab_id = Some(tab_id);
                }
                Ok(ResponseData::Navigation { resolved, effects })
            }
            Command::RecordNavigation { tab_id, url, title } => {
                let clean = omnibox_sec::strip_tracking_params(&url);
                self.storage.update_tab_navigation(tab_id, &clean, &title)?;
                if let Some(tab) = self.storage.get_tab(tab_id)? {
                    if !tab.is_private {
                        self.storage.record_history(&clean, &title)?;
                    }
                }
                self.live_tabs.insert(tab_id);
                Ok(ResponseData::Ok)
            }
            Command::QuerySuggestions { prefix, limit } => {
                let cap = limit.unwrap_or(8);
                let bookmarks: Vec<(String, String)> = self
                    .storage
                    .list_bookmarks(50)?
                    .into_iter()
                    .map(|b| (b.url, b.title))
                    .collect();
                let history: Vec<(String, String)> = self
                    .storage
                    .list_history(&prefix, 50)?
                    .into_iter()
                    .map(|h| (h.url, h.title))
                    .collect();
                let items = rank_suggestions(&prefix, &bookmarks, &history, cap);
                Ok(ResponseData::Suggestions { items })
            }
            Command::CreateTab { is_private } => {
                let tab = self.storage.create_tab(None, is_private)?;
                let prev = self.active_tab_id;
                self.active_tab_id = Some(tab.id);
                let mut effects = Vec::new();
                if let Some(prev_id) = prev {
                    if self.live_tabs.contains(&prev_id) {
                        effects.push(EngineEffect::Deactivate { tab_id: prev_id });
                    }
                }
                let tab_count = self.storage.list_tabs(false)?.len();
                Ok(ResponseData::TabChanged {
                    active_tab: Some(tab),
                    tab_count,
                    effects,
                })
            }
            Command::SelectTab { tab_id } => {
                let prev = self.active_tab_id;
                self.storage.set_active_tab(tab_id)?;
                let tab = self.storage.get_tab(tab_id)?;
                let metas = self.runtime_metas()?;
                let effects = if tab.as_ref().and_then(|t| t.url.as_ref()).is_some() {
                    let e = plan_tab_switch(&metas, prev, tab_id, self.preset);
                    self.apply_effects(&e);
                    e
                } else if let Some(prev_id) = prev.filter(|&p| p != tab_id && self.live_tabs.contains(&p)) {
                    vec![EngineEffect::Deactivate { tab_id: prev_id }]
                } else {
                    Vec::new()
                };
                self.active_tab_id = Some(tab_id);
                let tab_count = self.storage.list_tabs(false)?.len();
                Ok(ResponseData::TabChanged {
                    active_tab: tab,
                    tab_count,
                    effects,
                })
            }
            Command::CloseTab { tab_id } => {
                self.live_tabs.remove(&tab_id);
                let next_active = self.storage.close_tab(tab_id)?;
                self.active_tab_id = next_active.as_ref().map(|t| t.id);
                let mut effects = vec![EngineEffect::EvictAndClose { tab_id }];
                if let Some(ref next) = next_active {
                    if next.url.is_some() || next.session_state.is_some() {
                        effects.push(EngineEffect::ActivateOrRestore { tab_id: next.id });
                        self.live_tabs.insert(next.id);
                    }
                }
                let tab_count = self.storage.list_tabs(false)?.len();
                Ok(ResponseData::TabChanged {
                    active_tab: next_active,
                    tab_count,
                    effects,
                })
            }
            Command::ListTabs { include_private } => Ok(ResponseData::Tabs {
                items: self.storage.list_tabs(include_private)?,
            }),
            Command::SaveTabState {
                tab_id,
                session_state,
                scroll_y,
            } => {
                self.storage
                    .save_tab_state(tab_id, session_state.as_deref(), scroll_y)?;
                Ok(ResponseData::Ok)
            }
            Command::OnTrimMemory => {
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
                Ok(ResponseData::GeckoConfig {
                    yaml: generate_geckoview_config_yaml(preset, 0),
                })
            }
            Command::ToggleBookmark { url, title } => Ok(ResponseData::BookmarkToggled {
                saved: self.storage.toggle_bookmark(&url, &title)?,
            }),
            Command::ListBookmarks { limit } => Ok(ResponseData::Bookmarks {
                items: self.storage.list_bookmarks(limit.unwrap_or(50))?,
            }),
            Command::ListHistory { query, limit } => Ok(ResponseData::History {
                items: self.storage.list_history(&query, limit.unwrap_or(50))?,
            }),
            Command::GenerateGeckoConfig { active_extensions } => Ok(ResponseData::GeckoConfig {
                yaml: generate_geckoview_config_yaml(self.preset, active_extensions),
            }),
        }
    }

    fn runtime_metas(&self) -> Result<Vec<TabRuntimeMeta>> {
        let tabs = self.storage.list_tabs(true)?;
        Ok(tabs
            .into_iter()
            .map(|t| TabRuntimeMeta {
                is_live: self.live_tabs.contains(&t.id),
                tab_id: t.id,
                last_active_ms: t.last_active_ms,
                is_playing_audio: false,
                has_unsaved_draft: false,
                keep_awake: false,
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
}

/// Frees a C string previously returned by `quell_core_dispatch`.
///
/// # Safety
/// `ptr` must be null or a pointer returned by `quell_core_dispatch` that has not yet been freed.
#[no_mangle]
pub unsafe extern "C" fn quell_string_free(ptr: *mut c_char) {
    if !ptr.is_null() {
        let _ = CString::from_raw(ptr);
    }
}

/// Closes and frees a `CoreHandle` previously returned by `quell_core_open`.
///
/// # Safety
/// `handle` must be null or a live pointer returned by `quell_core_open` that is not used
/// concurrently or after this call completes.
#[no_mangle]
pub unsafe extern "C" fn quell_core_close(handle: *mut CoreHandle) {
    if !handle.is_null() {
        let _ = Box::from_raw(handle);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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
        Ok(())
    }
}
