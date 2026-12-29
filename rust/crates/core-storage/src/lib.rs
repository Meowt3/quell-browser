pub mod userscripts;
use anyhow::{Context, Result};
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LibraryItem {
    pub id: i64,
    pub text: String,
    pub url: Option<String>,
    pub updated_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PageLibraryState {
    pub bookmarked: bool,
    pub reading_id: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct TabRecord {
    pub id: i64,
    pub url: Option<String>,
    pub title: String,
    pub is_private: bool,
    pub is_active: bool,
    pub session_state: Option<String>,
    pub scroll_y: f64,
    pub last_active_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct HistoryRecord {
    pub id: i64,
    pub url: String,
    pub title: String,
    pub visit_count: i64,
    pub last_visit_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct BookmarkRecord {
    pub id: i64,
    pub url: String,
    pub title: String,
    pub folder: String,
    pub created_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct DownloadRecord {
    pub id: i64,
    pub url: String,
    pub filename: String,
    pub mime_type: String,
    pub size_bytes: i64,
    pub status: String,
    pub local_path: Option<String>,
    pub created_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct PrivacyConfig {
    pub https_only: bool,
    pub resist_fingerprinting: bool,
    pub private_hide_history_suggestions: bool,
}

impl Default for PrivacyConfig {
    fn default() -> Self {
        Self {
            https_only: true,
            resist_fingerprinting: false,
            private_hide_history_suggestions: true,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ExtensionRecord {
    pub ext_id: String,
    pub name: String,
    pub version: String,
    /// "amo" | "crx" | "local_xpi"
    pub source: String,
    pub enabled: bool,
    pub converted_from_crx: bool,
    pub compatibility: String,
    pub warnings: Vec<String>,
    pub local_path: Option<String>,
    #[serde(default)]
    pub store_key: Option<String>,
    pub installed_ms: i64,
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct ThemeConfig {
    /// "dark" | "oled" | "light"
    pub theme: String,
    /// Default pure white "#ffffff" (inverts to "#14161c" in light mode)
    pub accent: String,
    /// "top" | "bottom"
    pub bar_position: String,
    /// 0.25..=1.0 (default 0.70)
    pub ui_alpha: f32,
    /// 0.0..=0.7 (default 0.0)
    pub wp_dim: f32,
    /// Optional local path to downscaled custom wallpaper (None = default dark-grey + Orbit Plume)
    pub wallpaper_path: Option<String>,
    /// "off" | "row" | "grid"
    pub speed_dial_mode: String,
    /// "grid" | "list"
    pub tabs_view: String,
    /// Hide address bar while scrolling down on web pages
    #[serde(default = "default_true")]
    pub auto_hide_toolbar: bool,
}

impl Default for ThemeConfig {
    fn default() -> Self {
        Self {
            theme: "dark".to_string(),
            accent: "#ffffff".to_string(),
            bar_position: "top".to_string(),
            ui_alpha: 0.70,
            wp_dim: 0.0,
            wallpaper_path: None,
            speed_dial_mode: "off".to_string(),
            tabs_view: "grid".to_string(),
            auto_hide_toolbar: true,
        }
    }
}

pub struct Storage {
    conn: Connection,
}

pub fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

impl Storage {
    pub fn open<P: AsRef<Path>>(path: P) -> Result<Self> {
        let conn = Connection::open(path).context("failed to open sqlite database")?;
        let storage = Self { conn };
        storage.configure_and_migrate()?;
        Ok(storage)
    }

    pub fn open_in_memory() -> Result<Self> {
        let conn = Connection::open_in_memory().context("failed to open in-memory sqlite")?;
        let storage = Self { conn };
        storage.configure_and_migrate()?;
        Ok(storage)
    }

    fn configure_and_migrate(&self) -> Result<()> {
        self.conn.execute_batch(
            "
            PRAGMA journal_mode = WAL;
            PRAGMA journal_size_limit = 8388608;
            PRAGMA synchronous = NORMAL;
            PRAGMA busy_timeout = 5000;
            PRAGMA foreign_keys = ON;
            PRAGMA temp_store = MEMORY;
            PRAGMA cache_size = -2000;
            PRAGMA secure_delete = ON;

            CREATE TABLE IF NOT EXISTS user_scripts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL, namespace TEXT NOT NULL, meta TEXT NOT NULL,
                source TEXT NOT NULL, code TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1, revision INTEGER NOT NULL DEFAULT 1,
                UNIQUE (name, namespace)
            );
            CREATE TABLE IF NOT EXISTS tabs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                url TEXT,
                title TEXT NOT NULL DEFAULT '',
                is_private INTEGER NOT NULL DEFAULT 0,
                is_active INTEGER NOT NULL DEFAULT 0,
                session_state TEXT,
                scroll_y REAL NOT NULL DEFAULT 0.0,
                last_active_ms INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                url TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL DEFAULT '',
                visit_count INTEGER NOT NULL DEFAULT 1,
                last_visit_ms INTEGER NOT NULL
            );

            CREATE INDEX IF NOT EXISTS idx_history_last_visit ON history(last_visit_ms DESC);

            CREATE TABLE IF NOT EXISTS bookmarks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                url TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL DEFAULT '',
                folder TEXT NOT NULL DEFAULT 'default',
                created_ms INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS downloads (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                url TEXT NOT NULL,
                filename TEXT NOT NULL,
                mime_type TEXT NOT NULL DEFAULT '',
                size_bytes INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'queued',
                local_path TEXT,
                created_ms INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS extensions (
                ext_id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                version TEXT NOT NULL DEFAULT '',
                source TEXT NOT NULL DEFAULT 'amo',
                enabled INTEGER NOT NULL DEFAULT 1,
                converted_from_crx INTEGER NOT NULL DEFAULT 0,
                compatibility TEXT NOT NULL DEFAULT 'full',
                warnings_json TEXT NOT NULL DEFAULT '[]',
                local_path TEXT,
                installed_ms INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS library_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                text TEXT NOT NULL,
                url TEXT UNIQUE,
                updated_ms INTEGER NOT NULL
            );
            CREATE INDEX IF NOT EXISTS library_recency ON library_items(updated_ms DESC);

            CREATE TABLE IF NOT EXISTS kv_settings (
                key TEXT PRIMARY KEY,
                value_json TEXT NOT NULL
            );

            DELETE FROM tabs WHERE is_private = 1;
            DELETE FROM history WHERE url LIKE 'moz-extension:%';
            ",
        )?;
        let has_store_key: bool = self.conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM pragma_table_info('extensions') WHERE name = 'store_key')",
            [],
            |row| row.get(0),
        )?;
        if !has_store_key {
            self.conn
                .execute("ALTER TABLE extensions ADD COLUMN store_key TEXT", [])?;
        }
        Ok(())
    }

    pub fn ensure_initial_tab(&self) -> Result<TabRecord> {
        let existing = self.list_tabs(false)?;
        if let Some(active) = existing.iter().find(|t| t.is_active) {
            return Ok(active.clone());
        }
        if let Some(first) = existing.first() {
            self.set_active_tab(first.id)?;
            return self.get_tab(first.id)?.context("tab disappeared");
        }
        self.create_tab(None, false)
    }

    pub fn create_tab(&self, url: Option<&str>, is_private: bool) -> Result<TabRecord> {
        let ts = now_ms();
        let tx = self.conn.unchecked_transaction()?;
        tx.execute("UPDATE tabs SET is_active = 0 WHERE is_active != 0", [])?;
        tx.execute(
            "INSERT INTO tabs (url, title, is_private, is_active, last_active_ms)
             VALUES (?1, '', ?2, 1, ?3)",
            params![url, is_private as i64, ts],
        )?;
        let id = tx.last_insert_rowid();
        tx.commit()?;
        self.get_tab(id)?.context("failed to read created tab")
    }

    pub fn get_tab(&self, id: i64) -> Result<Option<TabRecord>> {
        self.conn
            .query_row(
                "SELECT id, url, title, is_private, is_active, session_state, scroll_y, last_active_ms
                 FROM tabs WHERE id = ?1",
                params![id],
                Self::row_to_tab,
            )
            .optional()
            .map_err(Into::into)
    }

    pub fn list_tabs(&self, include_private: bool) -> Result<Vec<TabRecord>> {
        let sql = if include_private {
            "SELECT id, url, title, is_private, is_active, session_state, scroll_y, last_active_ms
             FROM tabs ORDER BY id ASC"
        } else {
            "SELECT id, url, title, is_private, is_active, session_state, scroll_y, last_active_ms
             FROM tabs WHERE is_private = 0 ORDER BY id ASC"
        };
        let mut stmt = self.conn.prepare(sql)?;
        let rows = stmt.query_map([], Self::row_to_tab)?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    /// Reads tab rows without large `session_state` blobs for metadata/eviction queries.
    pub fn list_tabs_meta(&self, include_private: bool) -> Result<Vec<TabRecord>> {
        let sql = if include_private {
            "SELECT id, url, title, is_private, is_active, NULL, scroll_y, last_active_ms
             FROM tabs ORDER BY id ASC"
        } else {
            "SELECT id, url, title, is_private, is_active, NULL, scroll_y, last_active_ms
             FROM tabs WHERE is_private = 0 ORDER BY id ASC"
        };
        let mut stmt = self.conn.prepare_cached(sql)?;
        let rows = stmt.query_map([], Self::row_to_tab)?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub fn count_tabs(&self, include_private: bool) -> Result<usize> {
        let sql = if include_private {
            "SELECT COUNT(*) FROM tabs"
        } else {
            "SELECT COUNT(*) FROM tabs WHERE is_private = 0"
        };
        let count: i64 = self.conn.query_row(sql, [], |r| r.get(0))?;
        Ok(count.max(0) as usize)
    }

    /// Read only URLs for the toolbar badge. Do not materialize tab snapshots.
    pub fn count_sites(&self, is_site: impl Fn(&str) -> bool) -> Result<usize> {
        let mut stmt = self.conn.prepare_cached(
            "SELECT url FROM tabs WHERE is_private = 0 AND url IS NOT NULL",
        )?;
        let mut rows = stmt.query([])?;
        let mut count = 0;
        while let Some(row) = rows.next()? {
            if is_site(row.get_ref(0)?.as_str()?) {
                count += 1;
            }
        }
        Ok(count)
    }

    /// Avoid reading large serialized Gecko session states just to draw the switcher.
    pub fn tab_summaries(&self) -> Result<Vec<TabRecord>> {
        let mut stmt = self.conn.prepare(
            "SELECT id, url, title, is_private, is_active, NULL, scroll_y, last_active_ms
             FROM tabs WHERE is_private = 0 AND url IS NOT NULL ORDER BY id ASC",
        )?;
        let rows = stmt.query_map([], Self::row_to_tab)?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub fn set_active_tab(&self, id: i64) -> Result<()> {
        let ts = now_ms();
        let tx = self.conn.unchecked_transaction()?;
        tx.execute("UPDATE tabs SET is_active = 0 WHERE is_active != 0", [])?;
        tx.execute(
            "UPDATE tabs SET is_active = 1, last_active_ms = ?2 WHERE id = ?1",
            params![id, ts],
        )?;
        tx.commit()?;
        Ok(())
    }

    pub fn update_tab_navigation(&self, id: i64, url: &str, title: &str) -> Result<()> {
        let ts = now_ms();
        // Preserve title/session_state/scroll_y if updating the same URL; reset cleanly on URL change.
        self.conn.execute(
            "UPDATE tabs
             SET title = CASE
                   WHEN length(?3) > 0 THEN ?3
                   WHEN url = ?2 THEN title
                   ELSE ''
                 END,
                 session_state = CASE
                   WHEN url = ?2 THEN session_state
                   ELSE NULL
                 END,
                 scroll_y = CASE
                   WHEN url = ?2 THEN scroll_y
                   ELSE 0.0
                 END,
                 url = ?2,
                 last_active_ms = ?4
             WHERE id = ?1",
            params![id, url, title, ts],
        )?;
        Ok(())
    }

    pub fn save_tab_state(
        &self,
        id: i64,
        session_state: Option<&str>,
        scroll_y: f64,
    ) -> Result<()> {
        self.conn.execute(
            "UPDATE tabs SET session_state = ?2, scroll_y = ?3 WHERE id = ?1",
            params![id, session_state, scroll_y],
        )?;
        Ok(())
    }

    pub fn close_tab(&self, id: i64) -> Result<Option<TabRecord>> {
        let closed_private: Option<bool> = self
            .conn
            .query_row(
                "SELECT is_private FROM tabs WHERE id = ?1",
                params![id],
                |r| Ok(r.get::<_, i64>(0)? != 0),
            )
            .ok();
        let tx = self.conn.unchecked_transaction()?;
        tx.execute("DELETE FROM tabs WHERE id = ?1", params![id])?;
        tx.commit()?;
        let remaining = self.list_tabs_meta(true)?;
        if remaining.is_empty() {
            return Ok(Some(self.create_tab(None, false)?));
        }
        if let Some(active) = remaining.iter().find(|t| t.is_active) {
            return self.get_tab(active.id);
        }
        // Chrome / Firefox / Vivaldi standard: stay in the same group (Normal vs Private)
        // and switch to the most recently active tab in that group first.
        let same_group_mru = closed_private.and_then(|was_priv| {
            remaining
                .iter()
                .filter(|t| t.is_private == was_priv)
                .max_by_key(|t| (t.last_active_ms, t.id))
        });
        let next = same_group_mru.or_else(|| {
            remaining
                .iter()
                .max_by_key(|t| (t.last_active_ms, t.id))
        });
        if let Some(target) = next {
            self.set_active_tab(target.id)?;
            return self.get_tab(target.id);
        }
        Ok(None)
    }

    pub fn record_history(&self, url: &str, title: &str) -> Result<()> {
        // Title callbacks also record navigation. Never index internal extension origins.
        if !url
            .get(..8)
            .is_some_and(|p| p.eq_ignore_ascii_case("https://"))
            && !url
                .get(..7)
                .is_some_and(|p| p.eq_ignore_ascii_case("http://"))
        {
            return Ok(());
        }
        let ts = now_ms();
        self.conn.execute(
            "INSERT INTO history (url, title, visit_count, last_visit_ms)
             VALUES (?1, ?2, 1, ?3)
             ON CONFLICT(url) DO UPDATE SET
               title = CASE WHEN length(excluded.title) > 0 THEN excluded.title ELSE history.title END,
               visit_count = history.visit_count + 1,
               last_visit_ms = excluded.last_visit_ms",
            params![url, title, ts],
        )?;
        Ok(())
    }

    pub fn update_history_title(&self, url: &str, title: &str) -> Result<()> {
        if title.is_empty() {
            return Ok(());
        }
        self.conn.execute(
            "UPDATE history SET title = ?2 WHERE url = ?1",
            params![url, title],
        )?;
        Ok(())
    }

    pub fn list_history(&self, query: &str, limit: usize) -> Result<Vec<HistoryRecord>> {
        let q = query.trim();
        let mut out = Vec::new();
        if q.is_empty() {
            let mut stmt = self.conn.prepare(
                "SELECT id, url, title, visit_count, last_visit_ms
                 FROM history ORDER BY last_visit_ms DESC LIMIT ?1",
            )?;
            let rows = stmt.query_map(params![limit.min(500) as i64], Self::row_to_history)?;
            for r in rows {
                out.push(r?);
            }
        } else if q.is_ascii() {
            let escaped = q
                .to_ascii_lowercase()
                .replace('\\', "\\\\")
                .replace('%', "\\%")
                .replace('_', "\\_");
            let pat = format!("%{escaped}%");
            let mut stmt = self.conn.prepare(
                "SELECT id, url, title, visit_count, last_visit_ms
                 FROM history
                 WHERE lower(url) LIKE ?1 ESCAPE '\\' OR lower(title) LIKE ?1 ESCAPE '\\'
                 ORDER BY visit_count DESC, last_visit_ms DESC LIMIT ?2",
            )?;
            let rows = stmt.query_map(params![pat, limit.min(500) as i64], Self::row_to_history)?;
            for r in rows {
                out.push(r?);
            }
        } else {
            // SQLite's built-in lower() is ASCII-only; perform full Unicode case-folding in Rust
            // so Cyrillic/CJK/emoji searches match regardless of case.
            let q_lower = q.to_lowercase();
            let mut stmt = self.conn.prepare(
                "SELECT id, url, title, visit_count, last_visit_ms
                 FROM history
                 ORDER BY visit_count DESC, last_visit_ms DESC
                 LIMIT 500",
            )?;
            let rows = stmt.query_map([], Self::row_to_history)?;
            for r in rows {
                let rec = r?;
                if rec.url.to_lowercase().contains(&q_lower)
                    || rec.title.to_lowercase().contains(&q_lower)
                {
                    out.push(rec);
                    if out.len() >= limit {
                        break;
                    }
                }
            }
        }
        Ok(out)
    }

    pub fn clear_history(&self) -> Result<()> {
        self.conn.execute("DELETE FROM history", [])?;
        Ok(())
    }

    pub fn add_download(
        &self,
        url: &str,
        filename: &str,
        mime_type: &str,
        size_bytes: i64,
        status: &str,
        local_path: Option<&str>,
    ) -> Result<DownloadRecord> {
        let ts = now_ms();
        self.conn.execute(
            "INSERT INTO downloads (url, filename, mime_type, size_bytes, status, local_path, created_ms)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
            params![url, filename, mime_type, size_bytes, status, local_path, ts],
        )?;
        let id = self.conn.last_insert_rowid();
        Ok(DownloadRecord {
            id,
            url: url.to_string(),
            filename: filename.to_string(),
            mime_type: mime_type.to_string(),
            size_bytes,
            status: status.to_string(),
            local_path: local_path.map(str::to_string),
            created_ms: ts,
        })
    }

    pub fn list_downloads(&self, limit: usize) -> Result<Vec<DownloadRecord>> {
        let mut stmt = self.conn.prepare(
            "SELECT id, url, filename, mime_type, size_bytes, status, local_path, created_ms
             FROM downloads ORDER BY created_ms DESC LIMIT ?1",
        )?;
        let rows = stmt.query_map(params![limit.min(500) as i64], |r| {
            Ok(DownloadRecord {
                id: r.get(0)?,
                url: r.get(1)?,
                filename: r.get(2)?,
                mime_type: r.get(3)?,
                size_bytes: r.get(4)?,
                status: r.get(5)?,
                local_path: r.get(6)?,
                created_ms: r.get(7)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn clear_downloads(&self) -> Result<()> {
        self.conn.execute("DELETE FROM downloads", [])?;
        Ok(())
    }

    pub fn get_privacy(&self) -> Result<PrivacyConfig> {
        match self.get_setting("privacy_config")? {
            Some(s) => Ok(serde_json::from_str(&s).unwrap_or_default()),
            None => Ok(PrivacyConfig::default()),
        }
    }

    pub fn set_privacy(&self, cfg: &PrivacyConfig) -> Result<()> {
        self.set_setting("privacy_config", &serde_json::to_string(cfg)?)
    }

    // A null URL denotes a note. Saved pages are unique by their original URL.
    pub fn save_note(&self, id: Option<i64>, text: &str) -> Result<()> {
        let text = text.trim();
        anyhow::ensure!(!text.is_empty() && text.chars().count() <= 16_000, "Invalid note length");
        if let Some(id) = id {
            let changed = self.conn.execute(
                "UPDATE library_items SET text=?1, updated_ms=?2 WHERE id=?3 AND url IS NULL",
                params![text, now_ms(), id],
            )?;
            anyhow::ensure!(changed == 1, "Note no longer exists");
        } else {
            self.conn.execute(
                "INSERT INTO library_items (text,updated_ms) VALUES (?1,?2)",
                params![text, now_ms()],
            )?;
        }
        Ok(())
    }

    pub fn save_reading(&self, title: &str, url: &str) -> Result<()> {
        let lower = url.to_ascii_lowercase();
        let valid_scheme = lower.starts_with("https://") || lower.starts_with("http://");
        let after_scheme = url.split_once("://").map(|(_, rest)| rest).unwrap_or("");
        let authority = after_scheme.split(['/', '?', '#']).next().unwrap_or("");
        anyhow::ensure!(
            valid_scheme
                && url.len() <= 8192
                && !authority.is_empty()
                && !url.chars().any(|c| c.is_control() || c.is_whitespace()),
            "Invalid reading URL"
        );
        let text: String = title.trim().chars().take(512).collect();
        self.conn.execute(
            "INSERT INTO library_items (text,url,updated_ms) VALUES (?1,?2,?3)
             ON CONFLICT(url) DO UPDATE SET text=excluded.text,updated_ms=excluded.updated_ms",
            params![text, url, now_ms()],
        )?;
        Ok(())
    }

    pub fn remove_library(&self, id: i64) -> Result<()> {
        self.conn.execute("DELETE FROM library_items WHERE id=?1", [id])?;
        Ok(())
    }

    pub fn page_library_state(&self, url: &str) -> Result<PageLibraryState> {
        let bookmarked: bool = self.conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM bookmarks WHERE url = ?1)",
            params![url],
            |r| r.get(0),
        )?;
        let reading_id: Option<i64> = self
            .conn
            .query_row(
                "SELECT id FROM library_items WHERE url = ?1",
                params![url],
                |r| r.get(0),
            )
            .optional()?;
        Ok(PageLibraryState {
            bookmarked,
            reading_id,
        })
    }

    pub fn library(&self, reading: bool, query: &str) -> Result<Vec<LibraryItem>> {
        let trimmed = query.trim().to_lowercase();
        let mut result = Vec::new();
        if trimmed.is_empty() {
            let mut stmt = self.conn.prepare(
                "SELECT id, text, url, updated_ms FROM library_items
                 WHERE (url IS NOT NULL)=?1 ORDER BY updated_ms DESC, id DESC LIMIT 100",
            )?;
            let rows = stmt.query_map([reading], |r| Ok(LibraryItem {
                id: r.get(0)?, text: r.get(1)?, url: r.get(2)?, updated_ms: r.get(3)?,
            }))?;
            for row in rows {
                result.push(row?);
            }
        } else {
            let escaped = trimmed
                .replace('\\', "\\\\")
                .replace('%', "\\%")
                .replace('_', "\\_");
            let pattern = format!("%{escaped}%");
            let mut stmt = self.conn.prepare(
                "SELECT id, text, url, updated_ms FROM library_items
                 WHERE (url IS NOT NULL)=?1
                   AND (LOWER(text) LIKE ?2 ESCAPE '\\' OR LOWER(COALESCE(url, '')) LIKE ?2 ESCAPE '\\')
                 ORDER BY updated_ms DESC, id DESC LIMIT 100",
            )?;
            let rows = stmt.query_map(params![reading, pattern], |r| Ok(LibraryItem {
                id: r.get(0)?, text: r.get(1)?, url: r.get(2)?, updated_ms: r.get(3)?,
            }))?;
            for row in rows {
                result.push(row?);
            }
        }
        Ok(result)
    }

    pub fn toggle_bookmark(&self, url: &str, title: &str) -> Result<bool> {
        let lower = url.to_ascii_lowercase();
        anyhow::ensure!(
            url.len() <= 8192 && (lower.starts_with("https://") || lower.starts_with("http://")),
            "Invalid bookmark URL"
        );
        let exists: Option<i64> = self
            .conn
            .query_row(
                "SELECT id FROM bookmarks WHERE url = ?1",
                params![url],
                |r| r.get(0),
            )
            .optional()?;
        if exists.is_some() {
            self.conn
                .execute("DELETE FROM bookmarks WHERE url = ?1", params![url])?;
            Ok(false)
        } else {
            self.conn.execute(
                "INSERT INTO bookmarks (url, title, folder, created_ms) VALUES (?1, ?2, 'default', ?3)",
                params![url, title, now_ms()],
            )?;
            Ok(true)
        }
    }

    pub fn list_bookmarks(&self, limit: usize) -> Result<Vec<BookmarkRecord>> {
        let mut stmt = self.conn.prepare(
            "SELECT id, url, title, folder, created_ms
             FROM bookmarks ORDER BY created_ms DESC LIMIT ?1",
        )?;
        let rows = stmt.query_map(params![limit.min(500) as i64], |r| {
            Ok(BookmarkRecord {
                id: r.get(0)?,
                url: r.get(1)?,
                title: r.get(2)?,
                folder: r.get(3)?,
                created_ms: r.get(4)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn upsert_extension(&self, rec: &ExtensionRecord) -> Result<()> {
        let warnings_json = serde_json::to_string(&rec.warnings)?;
        let ts = if rec.installed_ms > 0 {
            rec.installed_ms
        } else {
            now_ms()
        };
        self.conn.execute(
            "INSERT INTO extensions (
                ext_id, name, version, source, enabled, converted_from_crx,
                compatibility, warnings_json, local_path, installed_ms, store_key
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
             ON CONFLICT(ext_id) DO UPDATE SET
                name = excluded.name,
                version = excluded.version,
                source = excluded.source,
                enabled = excluded.enabled,
                converted_from_crx = excluded.converted_from_crx,
                compatibility = excluded.compatibility,
                warnings_json = excluded.warnings_json,
                store_key = COALESCE(excluded.store_key, extensions.store_key),
                local_path = COALESCE(excluded.local_path, extensions.local_path)",
            params![
                rec.ext_id,
                rec.name,
                rec.version,
                rec.source,
                if rec.enabled { 1i64 } else { 0i64 },
                if rec.converted_from_crx { 1i64 } else { 0i64 },
                rec.compatibility,
                warnings_json,
                rec.local_path,
                ts,
                rec.store_key,
            ],
        )?;
        Ok(())
    }

    pub fn list_extensions(&self) -> Result<Vec<ExtensionRecord>> {
        let mut stmt = self.conn.prepare(
            "SELECT ext_id, name, version, source, enabled, converted_from_crx,
                    compatibility, warnings_json, local_path, installed_ms, store_key
             FROM extensions ORDER BY installed_ms DESC LIMIT 200",
        )?;
        let rows = stmt.query_map([], |r| {
            let warn_raw: String = r.get(7)?;
            let warnings: Vec<String> = serde_json::from_str(&warn_raw).unwrap_or_default();
            Ok(ExtensionRecord {
                ext_id: r.get(0)?,
                name: r.get(1)?,
                version: r.get(2)?,
                source: r.get(3)?,
                enabled: r.get::<_, i64>(4)? != 0,
                converted_from_crx: r.get::<_, i64>(5)? != 0,
                compatibility: r.get(6)?,
                warnings,
                local_path: r.get(8)?,
                installed_ms: r.get(9)?,
                store_key: r.get(10)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn set_extension_enabled(&self, ext_id: &str, enabled: bool) -> Result<()> {
        self.conn.execute(
            "UPDATE extensions SET enabled = ?2 WHERE ext_id = ?1",
            params![ext_id, if enabled { 1i64 } else { 0i64 }],
        )?;
        Ok(())
    }

    pub fn remove_extension(&self, ext_id: &str) -> Result<()> {
        self.conn
            .execute("DELETE FROM extensions WHERE ext_id = ?1", params![ext_id])?;
        Ok(())
    }

    pub fn count_enabled_extensions(&self) -> Result<usize> {
        let cnt: i64 = self.conn.query_row(
            "SELECT COUNT(*) FROM extensions WHERE enabled = 1",
            [],
            |r| r.get(0),
        )?;
        Ok(cnt.max(0) as usize)
    }

    pub fn get_theme(&self) -> Result<ThemeConfig> {
        let raw: Option<String> = self
            .conn
            .query_row(
                "SELECT value_json FROM kv_settings WHERE key = 'theme_config'",
                [],
                |r| r.get(0),
            )
            .optional()?;
        match raw {
            Some(s) => Ok(serde_json::from_str(&s).unwrap_or_default()),
            None => Ok(ThemeConfig::default()),
        }
    }

    pub fn set_theme(&self, cfg: &ThemeConfig) -> Result<()> {
        let json = serde_json::to_string(cfg)?;
        self.conn.execute(
            "INSERT INTO kv_settings (key, value_json) VALUES ('theme_config', ?1)
             ON CONFLICT(key) DO UPDATE SET value_json = excluded.value_json",
            params![json],
        )?;
        Ok(())
    }

    pub fn get_setting(&self, key: &str) -> Result<Option<String>> {
        self.conn
            .query_row(
                "SELECT value_json FROM kv_settings WHERE key = ?1",
                params![key],
                |r| r.get(0),
            )
            .optional()
            .map_err(Into::into)
    }

    pub fn set_setting(&self, key: &str, value_json: &str) -> Result<()> {
        self.conn.execute(
            "INSERT INTO kv_settings (key, value_json) VALUES (?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value_json = excluded.value_json",
            params![key, value_json],
        )?;
        Ok(())
    }

    fn row_to_tab(r: &rusqlite::Row<'_>) -> rusqlite::Result<TabRecord> {
        Ok(TabRecord {
            id: r.get(0)?,
            url: r.get(1)?,
            title: r.get(2)?,
            is_private: r.get::<_, i64>(3)? != 0,
            is_active: r.get::<_, i64>(4)? != 0,
            session_state: r.get(5)?,
            scroll_y: r.get(6)?,
            last_active_ms: r.get(7)?,
        })
    }

    fn row_to_history(r: &rusqlite::Row<'_>) -> rusqlite::Result<HistoryRecord> {
        Ok(HistoryRecord {
            id: r.get(0)?,
            url: r.get(1)?,
            title: r.get(2)?,
            visit_count: r.get(3)?,
            last_visit_ms: r.get(4)?,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fresh_database_has_zero_demo_data() -> Result<()> {
        let db = Storage::open_in_memory()?;
        assert!(db.list_history("", 20)?.is_empty());
        assert!(db.list_bookmarks(20)?.is_empty());
        assert!(db.list_tabs(true)?.is_empty());
        let theme = db.get_theme()?;
        assert_eq!(theme.accent, "#ffffff");
        assert_eq!(theme.theme, "dark");
        assert_eq!(theme.wallpaper_path, None);
        Ok(())
    }

    #[test]
    fn history_excludes_extension_pages_even_after_migration() -> Result<()> {
        let db = Storage::open_in_memory()?;
        db.record_history("https://example.org/", "Web")?;
        db.record_history("moz-extension://abc/settings.html", "Settings")?;
        assert_eq!(db.list_history("", 10)?.len(), 1);
        db.conn.execute(
            "INSERT INTO history(url, title, last_visit_ms) VALUES('MOZ-EXTENSION://old/p', 'old', 0)",
            [],
        )?;
        db.configure_and_migrate()?;
        let rows = db.list_history("", 10)?;
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].title, "Web");
        Ok(())
    }

    #[test]
    fn tabs_history_and_bookmarks_crud() -> Result<()> {
        let db = Storage::open_in_memory()?;
        let t1 = db.ensure_initial_tab()?;
        assert!(t1.url.is_none());
        assert!(t1.is_active);

        db.update_tab_navigation(t1.id, "https://example.org/", "Example")?;
        db.record_history("https://example.org/", "Example")?;
        db.record_history("https://example.org/", "Example Updated")?;

        let hist = db.list_history("exam", 10)?;
        assert_eq!(hist.len(), 1);
        assert_eq!(hist[0].visit_count, 2);
        assert_eq!(hist[0].title, "Example Updated");

        assert!(db.toggle_bookmark("https://example.org/", "Example")?);
        assert_eq!(db.list_bookmarks(10)?.len(), 1);
        assert!(!db.toggle_bookmark("https://example.org/", "Example")?);
        assert!(db.list_bookmarks(10)?.is_empty());
        Ok(())
    }

    #[test]
    fn cyrillic_case_insensitive_and_like_escape_history_search() -> Result<()> {
        let db = Storage::open_in_memory()?;
        db.record_history(
            "https://ru.wikipedia.org/wiki/Rust",
            "Википедия 🚀 Язык Rust",
        )?;
        db.record_history("https://example.org/100%25", "100% discount")?;

        let ru = db.list_history("вики", 10)?;
        assert_eq!(ru.len(), 1);
        assert!(ru[0].title.contains("Википедия"));

        let emoji = db.list_history("🚀", 10)?;
        assert_eq!(emoji.len(), 1);

        // Literal '%' must not match unrelated entries
        let pct = db.list_history("100%", 10)?;
        assert_eq!(pct.len(), 1);
        assert_eq!(pct[0].url, "https://example.org/100%25");
        Ok(())
    }

    #[test]
    fn downloads_and_privacy_config_roundtrip() -> Result<()> {
        let db = Storage::open_in_memory()?;
        assert!(db.get_privacy()?.https_only);
        assert!(!db.get_privacy()?.resist_fingerprinting);
        assert!(db.get_privacy()?.private_hide_history_suggestions);

        let updated = PrivacyConfig {
            https_only: false,
            resist_fingerprinting: true,
            private_hide_history_suggestions: false,
        };
        db.set_privacy(&updated)?;
        assert_eq!(db.get_privacy()?, updated);

        let dl = db.add_download(
            "https://example.org/file.pdf",
            "file.pdf",
            "application/pdf",
            12345,
            "queued",
            None,
        )?;
        assert_eq!(dl.filename, "file.pdf");
        assert_eq!(db.list_downloads(10)?.len(), 1);
        db.clear_downloads()?;
        assert!(db.list_downloads(10)?.is_empty());
        Ok(())
    }

    #[test]
    fn extensions_crud_and_enabled_count() -> Result<()> {
        let db = Storage::open_in_memory()?;
        assert_eq!(db.count_enabled_extensions()?, 0);
        assert!(db.list_extensions()?.is_empty());

        let rec = ExtensionRecord {
            ext_id: "eimadpbcbfnmbkopoojfekhnkhdbieeh@crx.quell.browser".to_string(),
            name: "Dark Reader".to_string(),
            version: "4.9.100".to_string(),
            source: "crx".to_string(),
            enabled: true,
            converted_from_crx: true,
            compatibility: "partial".to_string(),
            warnings: vec!["chrome.offscreen".to_string()],
            local_path: Some("/tmp/dr.xpi".to_string()),
            store_key: Some("crx:eimadpbcbfnmbkopoojfekhnkhdbieeh".to_string()),
            installed_ms: 0,
        };
        db.upsert_extension(&rec)?;
        let listed = db.list_extensions()?;
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].name, "Dark Reader");
        assert!(listed[0].converted_from_crx);
        assert_eq!(listed[0].store_key, rec.store_key);
        assert_eq!(db.count_enabled_extensions()?, 1);

        db.set_extension_enabled(&rec.ext_id, false)?;
        assert_eq!(db.count_enabled_extensions()?, 0);

        db.set_extension_enabled(&rec.ext_id, true)?;
        assert_eq!(db.count_enabled_extensions()?, 1);

        db.remove_extension(&rec.ext_id)?;
        assert!(db.list_extensions()?.is_empty());
        assert_eq!(db.count_enabled_extensions()?, 0);
        Ok(())
    }

    #[test]
    fn page_library_state_tracks_bookmark_and_reading_list() -> Result<()> {
        let db = Storage::open_in_memory()?;
        let url = "https://example.org/article";
        assert_eq!(
            db.page_library_state(url)?,
            PageLibraryState {
                bookmarked: false,
                reading_id: None,
            }
        );

        assert!(db.toggle_bookmark(url, "Article")?);
        db.save_reading("Article", url)?;
        let saved = db.page_library_state(url)?;
        assert!(saved.bookmarked);
        let reading_id = saved.reading_id.expect("reading_id should be present");

        db.remove_library(reading_id)?;
        assert!(!db.toggle_bookmark(url, "Article")?);
        assert_eq!(
            db.page_library_state(url)?,
            PageLibraryState {
                bookmarked: false,
                reading_id: None,
            }
        );
        Ok(())
    }
}
