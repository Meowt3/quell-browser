use std::collections::HashSet;
use std::fs::{self, File};
use std::io::{Cursor, Read, Write};
use std::path::{Component, Path};

use anyhow::{anyhow, bail, Context, Result};
use p256::ecdsa::{signature::Verifier as _, Signature as P256Signature, VerifyingKey as P256Key};
use p256::pkcs8::DecodePublicKey as _;
use rsa::pkcs1v15::{Signature as RsaSignature, VerifyingKey as RsaVerifyingKey};
use rsa::traits::PublicKeyParts as _;
use rsa::PublicKey as RsaPublicKey;
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};
use sha2::{Digest, Sha256};
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipArchive, ZipWriter};

const CRX3_MAGIC: &[u8; 4] = b"Cr24";
const CRX3_SIGNED_DATA_PREFIX: &[u8] = b"CRX3 SignedData\x00";
const MAX_CRX_FILE_BYTES: u64 = 35 * 1024 * 1024;
const MAX_CRX_HEADER_BYTES: usize = 2 * 1024 * 1024;
const MAX_ZIP_ENTRIES: usize = 2500;
const MAX_UNPACKED_TOTAL_BYTES: u64 = 64 * 1024 * 1024;
const MAX_SINGLE_FILE_BYTES: u64 = 16 * 1024 * 1024;

// Chromium components/crx_file/crx_verifier.cc, kPublisherKeyHash (production SPKI).
const CWS_PUBLISHER_SHA256: &str =
    "61f7f2a6bfcf74cd0bc1fe2497cc9b04254c658f79f2145392867ea8366367cf";

const CHROME_UNSUPPORTED_PERMS: &[(&str, &str)] = &[
    (
        "nativeMessaging",
        "chrome.nativeMessaging (недоступно сторонним расширениям)",
    ),
    (
        "sidePanel",
        "chrome.sidePanel (боковая панель Chrome не поддерживается в GeckoView)",
    ),
    (
        "offscreen",
        "chrome.offscreen (Offscreen Documents не поддерживаются в Firefox)",
    ),
    (
        "tabGroups",
        "chrome.tabGroups (группы вкладок Chrome отсутствуют в GeckoView)",
    ),
    (
        "debugger",
        "chrome.debugger (CDP отладчик Chrome недоступен)",
    ),
    (
        "desktopCapture",
        "chrome.desktopCapture (захват рабочего стола Chrome недоступен)",
    ),
    (
        "tabCapture",
        "chrome.tabCapture (захват потока вкладки Chrome недоступен)",
    ),
    ("gcm", "chrome.gcm (Google Cloud Messaging недоступен)"),
    ("tts", "chrome.tts (синтез речи Chrome API недоступен)"),
    (
        "ttsEngine",
        "chrome.ttsEngine (движок речи Chrome недоступен)",
    ),
    ("usb", "chrome.usb (WebUSB/chrome.usb недоступен)"),
    ("hid", "chrome.hid (chrome.hid недоступен)"),
    ("serial", "chrome.serial (chrome.serial недоступен)"),
    (
        "fileBrowserHandler",
        "chrome.fileBrowserHandler (ChromeOS-only API)",
    ),
    (
        "enterprise.deviceAttributes",
        "chrome.enterprise.* (корпоративный Chrome API)",
    ),
    (
        "enterprise.hardwarePlatform",
        "chrome.enterprise.* (корпоративный Chrome API)",
    ),
    (
        "enterprise.platformKeys",
        "chrome.enterprise.* (корпоративный Chrome API)",
    ),
    (
        "background",
        "background permission (игнорируется в Android GeckoView)",
    ),
    (
        "processes",
        "chrome.processes (не поддерживается в Firefox)",
    ),
    ("power", "chrome.power (не поддерживается в Firefox)"),
    (
        "fontSettings",
        "chrome.fontSettings (не поддерживается в Firefox)",
    ),
    (
        "system.cpu",
        "chrome.system.* (не поддерживается в Firefox)",
    ),
    (
        "system.memory",
        "chrome.system.* (не поддерживается в Firefox)",
    ),
    (
        "system.storage",
        "chrome.system.* (не поддерживается в Firefox)",
    ),
    (
        "system.display",
        "chrome.system.* (не поддерживается в Firefox)",
    ),
    (
        "declarativeContent",
        "chrome.declarativeContent (не поддерживается в Firefox)",
    ),
    (
        "favicon",
        "chrome.favicon (не поддерживается в Firefox)",
    ),
    (
        "readingList",
        "chrome.readingList (не поддерживается в Firefox)",
    ),
    (
        "contentSettings",
        "chrome.contentSettings (не поддерживается в Firefox)",
    ),
    (
        "platformKeys",
        "chrome.platformKeys (ChromeOS-only API)",
    ),
    (
        "certificateProvider",
        "chrome.certificateProvider (ChromeOS-only API)",
    ),
    (
        "fileSystemProvider",
        "chrome.fileSystemProvider (ChromeOS-only API)",
    ),
];

const CHROME_ONLY_MANIFEST_KEYS: &[&str] = &[
    "key",
    "update_url",
    "minimum_chrome_version",
    "side_panel",
    "oauth2",
    "externally_connectable",
    "nacl_modules",
    "platforms",
    "offline_enabled",
    "import",
    "export",
];

const CHROME_JS_API_PROBES: &[(&str, &str)] = &[
    ("chrome.sidePanel", "chrome.sidePanel"),
    ("chrome.offscreen", "chrome.offscreen"),
    ("chrome.tabGroups", "chrome.tabGroups"),
    ("chrome.debugger", "chrome.debugger"),
    ("chrome.tabCapture", "chrome.tabCapture"),
    ("chrome.desktopCapture", "chrome.desktopCapture"),
    ("chrome.declarativeContent", "chrome.declarativeContent"),
    ("chrome.readingList", "chrome.readingList"),
    ("chrome.favicon", "chrome.favicon"),
    ("chrome.contentSettings", "chrome.contentSettings"),
    (
        "chrome.identity.getAuthToken",
        "chrome.identity.getAuthToken",
    ),
    ("chrome.runtime.onMessageExternal", "chrome.runtime.onMessageExternal"),
    ("chrome.runtime.connectExternal", "chrome.runtime.connectExternal"),
    ("importScripts(", "importScripts() в event page"),
];

const QUELL_CHROME_SHIM_NAME: &str = "__quell_chrome_shim.js";
const QUELL_CHROME_ISOLATED_NAME: &str = "__quell_chrome_isolated.js";
const QUELL_CHROME_MODULE_BOOT_NAME: &str = "__quell_chrome_boot.mjs";
const QUELL_CHROME_SHIM_JS: &str = r#"(function(){
  try {
    var g = typeof globalThis !== "undefined" ? globalThis : (typeof window !== "undefined" ? window : self);
    if (!g) return;
    if (typeof g.browser !== "undefined" && typeof g.chrome === "undefined") {
      g.chrome = g.browser;
    }
    if (typeof g.chrome !== "undefined" && typeof g.browser !== "undefined") {
      // Namespace aliases only. Gecko still checks every extension permission.
      for (const name of [
        "runtime", "storage", "scripting", "i18n", "tabs", "commands",
        "alarms", "cookies", "contextMenus", "webNavigation", "webRequest",
        "declarativeNetRequest", "permissions", "notifications", "windows",
        "browsingData", "sessions", "bookmarks", "history", "downloads",
        "management", "search", "privacy"
      ]) {
        try {
          if (!g.chrome[name] && g.browser[name]) g.chrome[name] = g.browser[name];
        } catch (_) {}
      }
      try {
        if (!g.chrome.contextMenus && g.browser.menus) g.chrome.contextMenus = g.browser.menus;
      } catch (_) {}
      try {
        if (g.chrome.storage && !g.chrome.storage.session && g.browser.storage && g.browser.storage.session) {
          g.chrome.storage.session = g.browser.storage.session;
        }
      } catch (_) {}
      const action = g.chrome.action || g.chrome.browserAction || g.browser.action || g.browser.browserAction;
      if (action) {
        try { if (!g.chrome.action) g.chrome.action = action; } catch (_) {}
        try { if (!g.chrome.browserAction) g.chrome.browserAction = action; } catch (_) {}
      }
      const rt = g.chrome.runtime;
      if (rt && typeof rt.getURL === "function") {
        try {
          if (!g.chrome.extension) {
            g.chrome.extension = { getURL: rt.getURL.bind(rt) };
          } else if (!g.chrome.extension.getURL) {
            g.chrome.extension.getURL = rt.getURL.bind(rt);
          }
        } catch (_) {}
      }
      if (!g.chrome.offscreen) {
        var reasons = Object.freeze({
          TESTING: "TESTING",
          AUDIO_PLAYBACK: "AUDIO_PLAYBACK",
          IFRAME_SCRIPTING: "IFRAME_SCRIPTING",
          DOM_SCRAPING: "DOM_SCRAPING",
          BLOBS: "BLOBS",
          DOM_PARSER: "DOM_PARSER",
          USER_MEDIA: "USER_MEDIA",
          DISPLAY_MEDIA: "DISPLAY_MEDIA",
          WEB_RTC: "WEB_RTC",
          CLIPBOARD: "CLIPBOARD",
          LOCAL_STORAGE: "LOCAL_STORAGE",
          WORKERS: "WORKERS",
          BATTERY_STATUS: "BATTERY_STATUS",
          MATCH_MEDIA: "MATCH_MEDIA",
          GEOLOCATION: "GEOLOCATION"
        });
        g.chrome.offscreen = {
          Reason: reasons,
          hasDocument: function(){ return Promise.resolve(false); },
          createDocument: function(){ return Promise.reject(new Error("Quell: chrome.offscreen unsupported")); },
          closeDocument: function(){ return Promise.resolve(); }
        };
      }
    }
  } catch (_) {}
})();
"#;
const QUELL_CHROME_ISOLATED_JS: &str = r#"// Only prepended to converted Chrome ISOLATED content scripts. Gecko's
// sandbox inherits DOM APIs via Xrays. Keep all expandos in that sandbox.
(() => {
  const scope = globalThis;
  const page = scope.window;
  if (!page || page === scope || !scope.chrome?.runtime?.id ||
      !scope.document || scope.document !== page.document ||
      typeof scope.cloneInto !== "function") return;

  // Do not write to the Xray wrapper or page prototypes. Frame comparisons
  // should still distinguish a child frame from its parent.
  const local = (key, value) => {
    Object.defineProperty(scope, key, {value, configurable:true, writable:true});
  };
  try {
    local("wrappedJSObject", undefined);
    local("window", scope);
    for (const key of ["self", "top", "parent", "frames"]) {
      if (scope[key] === page) local(key, scope);
    }
  } catch (_) { return; }

  // Chrome page listeners can read CustomEvent.detail. Gecko normally
  // rejects foreign objects. Transfer data only, never export functions
  // or privileged DOM reflectors, and keep local-only events usable.
  const EventClass = scope.CustomEvent, clone = scope.cloneInto;
  if (typeof EventClass !== "function") return;
  const options = Object.freeze({cloneFunctions:false, wrapReflectors:false});
  try {
    // A subclass has a privileged prototype, which page listeners cannot
    // read even when the data has already been cloned. Return a native event.
    local("CustomEvent", new Proxy(EventClass, {
      construct(target, args, ctor) {
        let [type, init] = args;
        const value = init?.detail;
        if (value !== null && typeof value === "object") {
          try {
            const detail = clone(value, page, options);
            init = {detail, bubbles:init.bubbles, composed:init.composed, cancelable:init.cancelable};
          } catch (_) {}
        }
        const callArgs = args.length < 2 ? [type] : [type, init];
        return Reflect.construct(target, callArgs, ctor === scope.CustomEvent ? target : ctor);
      }
    }));
  } catch (_) {}
})();
"#;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum StoreInput {
    AmoSlug { slug: String },
    AmoDirectXpi { url: String },
    ChromeId { id: String },
    Invalid { reason: String },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct XpiInspectReport {
    pub ext_id: String,
    pub name: String,
    pub version: String,
    pub manifest_version: u32,
    pub permissions: Vec<String>,
    pub sha256_hex: String,
    pub sha256_verified: bool,
    pub warnings: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CrxConversionReport {
    pub chrome_id: String,
    pub gecko_id: String,
    pub name: String,
    pub version: String,
    pub manifest_version: u32,
    pub permissions: Vec<String>,
    pub signature_verified: bool,
    pub proof_count: usize,
    pub compatibility: String, // "full" | "partial" | "limited"
    pub unsupported_apis: Vec<String>,
    pub warnings: Vec<String>,
    pub output_xpi_path: String,
}

/// Parses a Firefox AMO URL/slug, Chrome Web Store URL/ID, or direct AMO `.xpi` URL.
pub fn parse_store_input(raw: &str) -> StoreInput {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return StoreInput::Invalid {
            reason: "Пустой ввод".to_string(),
        };
    }

    // Raw 32-char Chrome extension ID (`a`..=`p`)
    if is_valid_chrome_id(trimmed) {
        return StoreInput::ChromeId {
            id: trimmed.to_ascii_lowercase(),
        };
    }

    // Explicit `amo:<slug>` shorthand
    if let Some(rest) = trimmed.strip_prefix("amo:") {
        let slug = rest.trim().trim_matches('/');
        if is_valid_amo_slug(slug) {
            return StoreInput::AmoSlug {
                slug: slug.to_string(),
            };
        }
    }

    // URL parsing
    if let Ok(u) = url::Url::parse(trimmed) {
        if u.scheme() == "https"
            && u.username().is_empty()
            && u.password().is_none()
            && u.port().is_none()
        {
            let host = u.host_str().unwrap_or("").to_ascii_lowercase();
            // Firefox AMO listing or direct download
            if host == "addons.mozilla.org" {
                let path = u.path();
                if path.starts_with("/firefox/downloads/file/") && path.ends_with(".xpi") {
                    return StoreInput::AmoDirectXpi { url: u.to_string() };
                }
                let segs: Vec<&str> = path.split('/').filter(|s| !s.is_empty()).collect();
                if let Some(pos) = segs.iter().position(|s| *s == "addon") {
                    if let Some(slug) = segs.get(pos + 1) {
                        if is_valid_amo_slug(slug) {
                            return StoreInput::AmoSlug {
                                slug: (*slug).to_string(),
                            };
                        }
                    }
                }
            }
            // Chrome Web Store listing:
            // https://chromewebstore.google.com/detail/<name>/<32-char-id>
            // https://chrome.google.com/webstore/detail/<name>/<32-char-id>
            if host == "chromewebstore.google.com" || host == "chrome.google.com" {
                for seg in u.path().split('/').rev() {
                    if is_valid_chrome_id(seg) {
                        return StoreInput::ChromeId {
                            id: seg.to_ascii_lowercase(),
                        };
                    }
                }
            }
        }
        return StoreInput::Invalid {
            reason: "Поддерживаются ссылки addons.mozilla.org, chromewebstore.google.com, AMO slug или Chrome ID".to_string(),
        };
    }

    // Bare AMO slug (e.g. "darkreader", "ublock-origin", "violentmonkey")
    if is_valid_amo_slug(trimmed) {
        return StoreInput::AmoSlug {
            slug: trimmed.to_ascii_lowercase(),
        };
    }

    StoreInput::Invalid {
        reason: "Введите ссылку AMO / Chrome Web Store, slug (например darkreader) или 32-символьный Chrome ID".to_string(),
    }
}

pub fn is_valid_chrome_id(s: &str) -> bool {
    s.len() == 32 && s.bytes().all(|b| matches!(b, b'a'..=b'p' | b'A'..=b'P'))
}

pub fn is_valid_amo_slug(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 100
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
        && s != "."
        && !s.contains("..")
}

/// Inspects an `.xpi` archive, validates ZIP safety and optional expected SHA-256 (`sha256:...` or raw hex).
pub fn inspect_xpi(path: &Path, expected_sha256: Option<&str>) -> Result<XpiInspectReport> {
    let bytes = read_bounded_file(path, MAX_CRX_FILE_BYTES)?;
    let actual_hex = hex_lower(&Sha256::digest(&bytes));
    let mut sha256_verified = false;
    if let Some(exp) = expected_sha256 {
        let norm = exp
            .trim()
            .strip_prefix("sha256:")
            .unwrap_or(exp.trim())
            .to_ascii_lowercase();
        if norm.len() != 64 || norm != actual_hex {
            bail!("SHA-256 mismatch: expected {norm}, got {actual_hex}");
        }
        sha256_verified = true;
    }

    let mut archive = ZipArchive::new(Cursor::new(bytes)).context("invalid XPI ZIP archive")?;
    validate_zip_safety(&mut archive)?;

    let manifest_str = read_zip_text(&mut archive, "manifest.json")
        .context("XPI does not contain valid manifest.json")?;
    let manifest: Value = parse_manifest_json(&manifest_str)?;

    let raw_name = manifest_string(&manifest, "name").unwrap_or_else(|| "Расширение".to_string());
    let name = resolve_i18n_name(&mut archive, &manifest, &raw_name);
    let version = manifest_string(&manifest, "version").unwrap_or_else(|| "0.0.0".to_string());
    let manifest_version = manifest
        .get("manifest_version")
        .and_then(Value::as_u64)
        .unwrap_or(2) as u32;

    let explicit_id = manifest
        .pointer("/browser_specific_settings/gecko/id")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .or_else(|| {
            manifest
                .pointer("/applications/gecko/id")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
        })
        .map(ToString::to_string);
    let generated_id = explicit_id.is_none();
    let ext_id = explicit_id
        .unwrap_or_else(|| format!("xpi-{}@local.quell.browser", &actual_hex[..16]));

    let lower_id = ext_id.to_ascii_lowercase();
    if lower_id == "quell-shield@quell.browser"
        || lower_id.ends_with("@crx.quell.browser")
        || (!generated_id && lower_id.ends_with("@local.quell.browser"))
    {
        bail!("Зарезервированный идентификатор расширения");
    }
    let permissions = collect_permissions(&manifest);
    let mut warnings = Vec::new();
    if manifest
        .pointer("/browser_specific_settings/gecko/id")
        .is_none()
        && manifest.pointer("/applications/gecko/id").is_none()
    {
        warnings.push("В manifest.json нет gecko.id — может потребоваться подпись AMO".to_string());
    }

    Ok(XpiInspectReport {
        ext_id,
        name,
        version,
        manifest_version,
        permissions,
        sha256_hex: actual_hex,
        sha256_verified,
        warnings,
    })
}

/// Cryptographically verifies a Chrome CRX3 file, analyzes compatibility, converts its manifest & shims,
/// and writes a GeckoView-compatible `.xpi` into `out_dir`.
pub fn verify_and_convert_crx(
    crx_path: &Path,
    out_dir: &Path,
    store_id: Option<&str>,
) -> Result<CrxConversionReport> {
    let raw = read_bounded_file(crx_path, MAX_CRX_FILE_BYTES)?;
    let verified = verify_crx3_bytes(&raw, store_id)?;
    if let Some(id) = store_id {
        if id != verified.chrome_id || !verified.publisher_verified {
            bail!("Не подтверждены ID и подпись издателя Chrome Web Store");
        }
    }

    let mut archive =
        ZipArchive::new(Cursor::new(verified.zip_bytes)).context("invalid ZIP inside CRX3")?;
    validate_zip_safety(&mut archive)?;

    let manifest_str = read_zip_text(&mut archive, "manifest.json")
        .context("CRX3 archive missing manifest.json")?;
    let mut manifest: Value = parse_manifest_json(&manifest_str)?;

    let raw_name = manifest_string(&manifest, "name").unwrap_or_else(|| verified.chrome_id.clone());
    let name = resolve_i18n_name(&mut archive, &manifest, &raw_name);
    let version = manifest_string(&manifest, "version").unwrap_or_else(|| "1.0.0".to_string());
    let manifest_version = manifest
        .get("manifest_version")
        .and_then(Value::as_u64)
        .unwrap_or(3) as u32;
    if manifest.get("sandbox").is_some() {
        bail!("Изоляция sandbox Chrome не поддерживается в GeckoView");
    }
    let orig_permissions = collect_permissions(&manifest);

    // Compatibility analysis across manifest + JS files (deduplicated by canonical API key)
    let mut unsupported_map: std::collections::BTreeMap<&'static str, String> =
        std::collections::BTreeMap::new();
    let mut warnings: Vec<String> = Vec::new();

    for perm in &orig_permissions {
        for (p_key, desc) in CHROME_UNSUPPORTED_PERMS {
            if perm == p_key {
                unsupported_map.insert(*p_key, (*desc).to_string());
            }
        }
    }
    if manifest.get("side_panel").is_some() {
        unsupported_map.entry("sidePanel").or_insert_with(|| {
            "chrome.sidePanel (боковая панель Chrome не поддерживается в GeckoView)".to_string()
        });
    }
    if manifest.get("declarative_net_request").is_some() {
        warnings.push(
            "Использует declarativeNetRequest — базовая поддержка в Gecko, сложные правила могут отличаться"
                .to_string(),
        );
    }

    let worker_path = manifest.pointer("/background/service_worker")
        .and_then(Value::as_str).map(|p| p.trim_start_matches("./").to_owned());
    let classic = classic_boot(&mut archive, &mut manifest, &mut warnings);
    let mut gecko_guard = false;
    // Light static scan of JS files in archive for Chrome-only APIs
    const MAX_JS_SCAN_BYTES: u64 = 6 * 1024 * 1024;
    for i in 0..archive.len() {
        let entry = archive.by_index(i)?;
        if entry.is_dir() {
            continue;
        }
        let ename = entry.name()?.into_owned();
        if !ename.ends_with(".js") && !ename.ends_with(".mjs") {
            continue;
        }
        if entry.size() > MAX_JS_SCAN_BYTES {
            warnings.push(format!("Пропущена проверка API в крупном файле {ename}"));
            continue;
        }
        let mut buf = Vec::new();
        if entry.take(MAX_JS_SCAN_BYTES).read_to_end(&mut buf).is_ok() {
            if let Ok(src) = std::str::from_utf8(&buf) {
                let src = if worker_path.as_deref() == Some(ename.as_str()) {
                    classic.as_deref().unwrap_or(src)
                } else {
                    src
                };
                gecko_guard |= src.contains("window.wrappedJSObject||")
                    || src.contains("window.wrappedJSObject ||");
                for (needle, label) in CHROME_JS_API_PROBES {
                    if src.contains(needle) {
                        let key = needle.strip_prefix("chrome.").unwrap_or(needle);
                        unsupported_map
                            .entry(key)
                            .or_insert_with(|| format!("{label} (обнаружено в коде)"));
                    }
                }
            }
        }
    }

    if gecko_guard {
        warnings.push(
            "Обнаружена проверка wrappedJSObject — изолированная прослойка Quell скрывает его для content_scripts"
                .into(),
        );
    }
    let gecko_id = format!("{}@crx.quell.browser", verified.chrome_id);
    let (module_sw_boot, needs_isolated_shim) =
        adapt_chrome_manifest(&mut manifest, &gecko_id, &mut warnings);

    let unsupported_apis: Vec<String> = unsupported_map.into_values().collect();

    let compatibility = if unsupported_apis.is_empty() && warnings.is_empty() {
        "full"
    } else if unsupported_apis.len() <= 2 {
        "partial"
    } else {
        "limited"
    }
    .to_string();

    // Write converted `.xpi` atomically via `.tmp` -> `.xpi`
    fs::create_dir_all(out_dir)?;
    let out_path = out_dir.join(format!("{}.xpi", verified.chrome_id));
    let tmp_path = out_dir.join(format!("{}.xpi.tmp", verified.chrome_id));

    let write_res = write_converted_xpi(
        &mut archive,
        &manifest,
        module_sw_boot.as_deref(),
        classic.as_deref(),
        needs_isolated_shim,
        &tmp_path,
    );
    if let Err(e) = write_res {
        let _ = fs::remove_file(&tmp_path);
        return Err(e);
    }
    if let Err(e) = fs::rename(&tmp_path, &out_path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(e.into());
    }

    Ok(CrxConversionReport {
        chrome_id: verified.chrome_id,
        gecko_id,
        name,
        version,
        manifest_version,
        permissions: collect_permissions(&manifest),
        signature_verified: true,
        proof_count: verified.valid_proofs,
        compatibility,
        unsupported_apis,
        warnings,
        output_xpi_path: out_path.to_string_lossy().into_owned(),
    })
}

// Classic workers can synchronously load packaged scripts. Gecko event pages
// need the same execution order, with no network fetch or dynamic evaluation.
const CLASSIC_BOOT: &str = "__quell_classic_boot.js";

fn classic_boot<R: Read + std::io::Seek>(
    archive: &mut ZipArchive<R>,
    manifest: &mut Value,
    warnings: &mut Vec<String>,
) -> Option<String> {
    let bg = manifest.get_mut("background")?;
    if bg.get("type").and_then(Value::as_str) == Some("module")
        || bg.get("scripts").and_then(Value::as_array).is_some_and(|s| !s.is_empty())
    {
        return None;
    }
    let worker = bg.get("service_worker")?.as_str()?.trim_start_matches("./");
    if !is_safe_rel_zip_path(worker) || archive.by_name(CLASSIC_BOOT).is_ok() {
        return None;
    }
    let source = read_zip_text(archive, worker).ok()?;
    let (deps, body) = parse_worker_imports(worker, &source)?;
    if deps.iter().any(|name| archive.by_name(name).is_err()) {
        warnings.push("Не найдена локальная зависимость importScripts".into());
        return None;
    }
    let mut scripts = deps;
    scripts.push(CLASSIC_BOOT.into());
    bg["scripts"] = serde_json::json!(scripts);
    warnings.push("Фоновый скрипт и его локальные зависимости адаптированы для Gecko".into());
    Some(body)
}

fn skip_js_trivia(mut rest: &str) -> Option<&str> {
    loop {
        rest = rest.trim_start();
        if let Some(comment) = rest.strip_prefix("/*") {
            rest = comment.split_once("*/")?.1;
        } else if let Some(comment) = rest.strip_prefix("//") {
            rest = comment.split_once('\n').map_or("", |(_, after)| after);
        } else {
            return Some(rest);
        }
    }
}

fn parse_worker_imports(worker: &str, source: &str) -> Option<(Vec<String>, String)> {
    let mut rest = skip_js_trivia(source)?;
    if let Some(after) = rest
        .strip_prefix("\"use strict\"")
        .or_else(|| rest.strip_prefix("'use strict'"))
    {
        let after = after.trim_start();
        rest = skip_js_trivia(after.strip_prefix(';').unwrap_or(after))?;
    }
    let prefix_end = source.len() - rest.len();
    let mut deps = Vec::new();
    let mut seen = HashSet::new();
    let mut matched = false;
    while let Some(after_kw) = rest.strip_prefix("importScripts") {
        let Some(args) = after_kw.trim_start().strip_prefix('(') else {
            break;
        };
        let (literals, tail) = args.split_once(')')?;
        let tail = tail.trim_start().strip_prefix(';')?;
        let mut stmt_deps = 0usize;
        for literal in literals.split(',') {
            let quoted = literal.trim();
            let quote = quoted.chars().next()?;
            if !matches!(quote, '\'' | '"') || deps.len() >= 32 {
                return None;
            }
            let raw = quoted.strip_prefix(quote)?.strip_suffix(quote)?;
            let name = raw.strip_prefix("./").unwrap_or(raw);
            if !is_safe_rel_zip_path(name)
                || !name.ends_with(".js")
                || !name
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"-_./".contains(&b))
            {
                return None;
            }
            let path = match worker.rsplit_once('/') {
                Some((dir, _)) => format!("{dir}/{name}"),
                None => name.to_owned(),
            };
            if path == worker
                || path == QUELL_CHROME_SHIM_NAME
                || path == QUELL_CHROME_ISOLATED_NAME
                || path == CLASSIC_BOOT
            {
                return None;
            }
            if seen.insert(path.clone()) {
                deps.push(path);
            }
            stmt_deps += 1;
        }
        if stmt_deps == 0 {
            return None;
        }
        matched = true;
        rest = skip_js_trivia(tail)?;
    }
    if !matched {
        return None;
    }
    Some((deps, format!("{};{}", &source[..prefix_end], rest)))
}

fn adapt_chrome_manifest(
    manifest: &mut Value,
    gecko_id: &str,
    warnings: &mut Vec<String>,
) -> (Option<String>, bool) {
    let Some(root) = manifest.as_object_mut() else {
        return (None, false);
    };
    let mv = root.get("manifest_version").and_then(Value::as_u64).unwrap_or(3);

    // Strip Chrome-only top-level keys that cause Gecko manifest rejection or noise
    for key in CHROME_ONLY_MANIFEST_KEYS {
        root.remove(*key);
    }

    // Merge browser_specific_settings.gecko & gecko_android while keeping our isolated CRX ID
    root.remove("applications");
    let bss = root
        .entry("browser_specific_settings".to_string())
        .or_insert_with(|| Value::Object(Map::new()));
    if !bss.is_object() {
        *bss = Value::Object(Map::new());
    }
    if let Some(bss_obj) = bss.as_object_mut() {
        let gecko = bss_obj
            .entry("gecko".to_string())
            .or_insert_with(|| Value::Object(Map::new()));
        if !gecko.is_object() {
            *gecko = Value::Object(Map::new());
        }
        if let Some(g) = gecko.as_object_mut() {
            g.remove("update_url");
            g.insert("id".to_string(), Value::String(gecko_id.to_string()));
            if let Some(min_v) = g.get("strict_min_version").and_then(Value::as_str) {
                if parse_major_version(min_v).is_some_and(|maj| maj > 162) {
                    warnings.push(format!("Расширение требует Firefox {min_v}+ (в Quell Gecko 162)"));
                }
            } else {
                g.insert("strict_min_version".to_string(), Value::String("109.0".to_string()));
            }
        }

        let gecko_android = bss_obj
            .entry("gecko_android".to_string())
            .or_insert_with(|| Value::Object(Map::new()));
        if !gecko_android.is_object() {
            *gecko_android = Value::Object(Map::new());
        }
        if let Some(ga) = gecko_android.as_object_mut() {
            if let Some(min_v) = ga.get("strict_min_version").and_then(Value::as_str) {
                if parse_major_version(min_v).is_some_and(|maj| maj > 162) {
                    warnings.push(format!(
                        "Расширение требует Firefox Android {min_v}+ (в Quell Gecko 162)"
                    ));
                }
            } else {
                ga.insert("strict_min_version".to_string(), Value::String("113.0".to_string()));
            }
        }
    }

    // Filter Chrome-only permissions and unsupported chrome:// match patterns
    filter_unsupported_perm_array(root, "permissions");
    filter_unsupported_perm_array(root, "optional_permissions");
    if filter_chrome_match_patterns(root.get_mut("host_permissions")) {
        warnings.push("Удалены шаблоны chrome:// из host_permissions".to_string());
    }
    if filter_chrome_match_patterns(root.get_mut("optional_host_permissions")) {
        warnings.push("Удалены шаблоны chrome:// из optional_host_permissions".to_string());
    }

    // Map Chrome options_page -> options_ui when options_ui is absent (MV3 Gecko reads options_ui)
    if !root.contains_key("options_ui") {
        if let Some(page) = root
            .get("options_page")
            .and_then(Value::as_str)
            .map(|s| s.trim_start_matches("./").trim_start_matches('/').to_string())
            .filter(|s| is_safe_rel_zip_path(s))
        {
            root.remove("options_page");
            root.insert(
                "options_ui".to_string(),
                serde_json::json!({ "page": page, "open_in_tab": true }),
            );
        }
    }

    // Strip MV3-incompatible web_accessible_resources[].use_dynamic_url noise and chrome:// matches
    if mv == 3 {
        if let Some(war) = root
            .get_mut("web_accessible_resources")
            .and_then(Value::as_array_mut)
        {
            for item in war.iter_mut() {
                if let Some(obj) = item.as_object_mut() {
                    obj.remove("use_dynamic_url");
                    filter_chrome_match_patterns(obj.get_mut("matches"));
                }
            }
            war.retain(|item| {
                item.get("matches")
                    .and_then(Value::as_array)
                    .is_none_or(|m| !m.is_empty())
            });
        }
    }

    // Adapt MV3 background.service_worker -> background.scripts without clobbering existing scripts
    let mut module_sw_boot: Option<String> = None;
    if let Some(bg) = root.get_mut("background").and_then(Value::as_object_mut) {
        if mv == 3 {
            bg.remove("persistent");
        }
        let has_scripts = bg
            .get("scripts")
            .and_then(Value::as_array)
            .is_some_and(|arr| !arr.is_empty());
        if has_scripts {
            bg.remove("service_worker");
            if let Some(scripts) = bg.get_mut("scripts").and_then(Value::as_array_mut) {
                scripts.retain(|v| v.as_str() != Some(QUELL_CHROME_SHIM_NAME));
                scripts.insert(0, Value::String(QUELL_CHROME_SHIM_NAME.to_string()));
            }
        } else if let Some(sw) = bg
            .remove("service_worker")
            .and_then(|v| v.as_str().map(ToString::to_string))
        {
            let is_module = bg
                .get("type")
                .and_then(Value::as_str)
                .is_some_and(|t| t.eq_ignore_ascii_case("module"));
            let mut scripts = Vec::new();
            let norm_sw = sw.trim_start_matches("./").trim_start_matches('/');
            if is_module && is_safe_rel_zip_path(norm_sw) {
                let escaped = serde_json::to_string(&format!("./{norm_sw}"))
                    .unwrap_or_else(|_| "\"\"".to_string());
                module_sw_boot = Some(format!(
                    "import \"./{QUELL_CHROME_SHIM_NAME}\";\nimport {escaped};\n"
                ));
                scripts.push(Value::String(QUELL_CHROME_MODULE_BOOT_NAME.to_string()));
            } else {
                scripts.push(Value::String(QUELL_CHROME_SHIM_NAME.to_string()));
                scripts.push(Value::String(sw));
            }
            bg.insert("scripts".to_string(), Value::Array(scripts));
            warnings.push(
                "MV3 service_worker адаптирован в background.scripts для GeckoView".to_string(),
            );
        } else if let Some(scripts) = bg.get_mut("scripts").and_then(Value::as_array_mut) {
            scripts.retain(|v| v.as_str() != Some(QUELL_CHROME_SHIM_NAME));
            scripts.insert(0, Value::String(QUELL_CHROME_SHIM_NAME.to_string()));
        }
    }

    // Prepend chrome shim + isolated world bridge to ISOLATED content_scripts only (skip world: "MAIN")
    let mut dropped_cs_pattern = false;
    let mut needs_isolated_shim = false;
    if let Some(cs_list) = root
        .get_mut("content_scripts")
        .and_then(Value::as_array_mut)
    {
        for cs in cs_list.iter_mut() {
            let Some(obj) = cs.as_object_mut() else {
                continue;
            };
            if filter_chrome_match_patterns(obj.get_mut("matches")) {
                dropped_cs_pattern = true;
            }
            filter_chrome_match_patterns(obj.get_mut("exclude_matches"));
            let is_main_world = obj
                .get("world")
                .and_then(Value::as_str)
                .is_some_and(|w| w.eq_ignore_ascii_case("MAIN"));
            if !is_main_world {
                if let Some(js) = obj.get_mut("js").and_then(Value::as_array_mut) {
                    if !js.is_empty() {
                        js.retain(|v| {
                            v.as_str() != Some(QUELL_CHROME_SHIM_NAME)
                                && v.as_str() != Some(QUELL_CHROME_ISOLATED_NAME)
                        });
                        js.insert(0, Value::String(QUELL_CHROME_ISOLATED_NAME.to_string()));
                        js.insert(0, Value::String(QUELL_CHROME_SHIM_NAME.to_string()));
                        needs_isolated_shim = true;
                    }
                }
            }
        }
        cs_list.retain(|cs| {
            cs.get("matches")
                .and_then(Value::as_array)
                .is_some_and(|a| !a.is_empty())
        });
    }
    if dropped_cs_pattern {
        warnings.push("Удалены шаблоны chrome:// из content_scripts.matches".to_string());
    }
    (module_sw_boot, needs_isolated_shim)
}

fn parse_major_version(ver: &str) -> Option<u32> {
    ver.split('.').next()?.trim().parse::<u32>().ok()
}

fn filter_chrome_match_patterns(val: Option<&mut Value>) -> bool {
    let Some(arr) = val.and_then(Value::as_array_mut) else {
        return false;
    };
    let before = arr.len();
    arr.retain(|v| {
        v.as_str()
            .map(|s| {
                let lower = s.trim().to_ascii_lowercase();
                !lower.starts_with("chrome://")
                    && !lower.starts_with("chrome-extension://")
                    && !lower.starts_with("chrome-search://")
                    && !lower.starts_with("chrome-untrusted://")
            })
            .unwrap_or(true)
    });
    arr.len() != before
}

fn filter_unsupported_perm_array(root: &mut Map<String, Value>, key: &str) {
    let unsupported: HashSet<&str> = CHROME_UNSUPPORTED_PERMS.iter().map(|(k, _)| *k).collect();
    if let Some(arr) = root.get_mut(key).and_then(Value::as_array_mut) {
        arr.retain(|v| v.as_str().map(|s| !unsupported.contains(s)).unwrap_or(true));
    }
}

fn write_converted_xpi<R: Read + std::io::Seek>(
    src: &mut ZipArchive<R>,
    adapted_manifest: &Value,
    module_sw_boot: Option<&str>,
    classic: Option<&str>,
    needs_isolated_shim: bool,
    out_path: &Path,
) -> Result<()> {
    let out_file = File::create(out_path)?;
    let mut writer = ZipWriter::new(out_file);
    let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);

    let mut written_paths: HashSet<String> = HashSet::new();
    for i in 0..src.len() {
        let entry = src.by_index(i)?;
        let name = entry.name()?.into_owned();
        if entry.is_dir() {
            continue;
        }
        // Skip original manifest (replaced), old signature dir, and existing shims
        if name == "manifest.json"
            || name == QUELL_CHROME_SHIM_NAME
            || name == QUELL_CHROME_ISOLATED_NAME
            || (module_sw_boot.is_some() && name == QUELL_CHROME_MODULE_BOOT_NAME)
            || name.starts_with("META-INF/")
            || name.starts_with("_metadata/")
        {
            continue;
        }
        if !is_safe_rel_zip_path(&name) || !written_paths.insert(name.clone()) {
            continue;
        }
        let mut data = Vec::new();
        entry
            .take(MAX_SINGLE_FILE_BYTES + 1)
            .read_to_end(&mut data)?;
        if data.len() as u64 > MAX_SINGLE_FILE_BYTES {
            bail!("archive entry {name} exceeds 16 MB limit");
        }
        writer.start_file(&name, opts)?;
        writer.write_all(&data)?;
    }

    // Write chrome compatibility shim
    writer.start_file(QUELL_CHROME_SHIM_NAME, opts)?;
    writer.write_all(QUELL_CHROME_SHIM_JS.as_bytes())?;

    if needs_isolated_shim {
        writer.start_file(QUELL_CHROME_ISOLATED_NAME, opts)?;
        writer.write_all(QUELL_CHROME_ISOLATED_JS.as_bytes())?;
    }

    if let Some(boot_js) = module_sw_boot {
        writer.start_file(QUELL_CHROME_MODULE_BOOT_NAME, opts)?;
        writer.write_all(boot_js.as_bytes())?;
    }

    if let Some(body) = classic {
        writer.start_file(CLASSIC_BOOT, opts)?;
        writer.write_all(body.as_bytes())?;
    }

    // Write adapted manifest.json
    let manifest_bytes = serde_json::to_vec_pretty(adapted_manifest)?;
    writer.start_file("manifest.json", opts)?;
    writer.write_all(&manifest_bytes)?;

    writer.finish()?;
    Ok(())
}

// --- CRX3 wire format + cryptographic signature verification ---

struct VerifiedCrx3<'a> {
    chrome_id: String,
    valid_proofs: usize,
    publisher_verified: bool,
    zip_bytes: &'a [u8],
}

#[derive(Default)]
struct ParsedCrxHeader<'a> {
    rsa_proofs: Vec<(&'a [u8], &'a [u8])>,
    ecdsa_proofs: Vec<(&'a [u8], &'a [u8])>,
    signed_header_data: Option<&'a [u8]>,
}

fn verify_crx3_bytes<'a>(raw: &'a [u8], store_id: Option<&str>) -> Result<VerifiedCrx3<'a>> {
    if raw.len() < 12 {
        bail!("CRX3 file too short");
    }
    if &raw[0..4] != CRX3_MAGIC {
        bail!("Invalid CRX magic (expected Cr24)");
    }
    let version = u32::from_le_bytes(raw[4..8].try_into().unwrap());
    if version != 3 {
        bail!("Unsupported CRX version {version} (only CRX3 is supported)");
    }
    let header_len = u32::from_le_bytes(raw[8..12].try_into().unwrap()) as usize;
    if header_len == 0 || header_len > MAX_CRX_HEADER_BYTES {
        bail!("Invalid CRX3 header length: {header_len}");
    }
    let zip_start = 12usize
        .checked_add(header_len)
        .ok_or_else(|| anyhow!("CRX3 header overflow"))?;
    if zip_start >= raw.len() {
        bail!("CRX3 truncated before ZIP payload");
    }

    let header_bytes = &raw[12..zip_start];
    let zip_bytes = &raw[zip_start..];
    let header = decode_crx_header(header_bytes)?;
    let signed_header_data = header
        .signed_header_data
        .ok_or_else(|| anyhow!("CRX3 missing signed_header_data"))?;

    let crx_id_bytes = decode_signed_data_crx_id(signed_header_data)?;
    if crx_id_bytes.len() != 16 {
        bail!("CRX3 crx_id must be 16 bytes, got {}", crx_id_bytes.len());
    }

    // Build canonical CRX3 signed payload once to avoid copying up to 35 MB per proof:
    // "CRX3 SignedData\0" || LE32(signed_header_data.len()) || signed_header_data || zip_bytes
    let signed_len_le = (signed_header_data.len() as u32).to_le_bytes();
    let mut signed_msg = Vec::with_capacity(
        CRX3_SIGNED_DATA_PREFIX.len() + 4 + signed_header_data.len() + zip_bytes.len(),
    );
    signed_msg.extend_from_slice(CRX3_SIGNED_DATA_PREFIX);
    signed_msg.extend_from_slice(&signed_len_le);
    signed_msg.extend_from_slice(signed_header_data);
    signed_msg.extend_from_slice(zip_bytes);

    let mut valid_proofs = 0usize;
    let mut matched_author_key = false;
    let mut publisher_verified = false;

    for (pub_der, sig_bytes) in &header.ecdsa_proofs {
        if verify_ecdsa_crx3_proof(pub_der, sig_bytes, &signed_msg) {
            valid_proofs += 1;
            let pk_hash = Sha256::digest(pub_der);
            publisher_verified |= hex_lower(&pk_hash) == CWS_PUBLISHER_SHA256;
            if &pk_hash[..16] == crx_id_bytes {
                matched_author_key = true;
            }
        }
    }

    // Check strong RSA-2048+ proofs first (incl. any RSA publisher key) before evaluating legacy RSA-1024.
    let chrome_id = encode_chrome_id(crx_id_bytes);
    let mut deferred_rsa_1024: Vec<(&[u8], &[u8])> = Vec::new();
    for (pub_der, sig_bytes) in &header.rsa_proofs {
        if let Ok(pk) = RsaPublicKey::from_public_key_der(pub_der) {
            if pk.n().bit_width() == 1024 {
                deferred_rsa_1024.push((*pub_der, *sig_bytes));
                continue;
            }
        }
        if verify_rsa_crx3_proof(pub_der, sig_bytes, &signed_msg, false) {
            valid_proofs += 1;
            let pk_hash = Sha256::digest(pub_der);
            publisher_verified |= hex_lower(&pk_hash) == CWS_PUBLISHER_SHA256;
            if &pk_hash[..16] == crx_id_bytes {
                matched_author_key = true;
            }
        }
    }

    // Legacy author IDs exist in the Web Store. Authenticate the full payload
    // with the pinned publisher key and check the requested ID first. Local
    // files and unrelated proofs still require a modern standalone key.
    let authenticated_store = publisher_verified && store_id == Some(chrome_id.as_str());
    for (pub_der, sig_bytes) in deferred_rsa_1024 {
        if authenticated_store
            && &Sha256::digest(pub_der)[..16] == crx_id_bytes
            && verify_rsa_crx3_proof(pub_der, sig_bytes, &signed_msg, true)
        {
            valid_proofs += 1;
            matched_author_key = true;
        }
    }

    if valid_proofs == 0 || !matched_author_key {
        bail!("CRX3 cryptographic signature verification failed (invalid signature or crx_id mismatch)");
    }

    Ok(VerifiedCrx3 {
        chrome_id,
        valid_proofs,
        publisher_verified,
        zip_bytes,
    })
}

fn verify_rsa_crx3_proof(
    pub_der: &[u8],
    sig_bytes: &[u8],
    signed_msg: &[u8],
    authenticated_store_author: bool,
) -> bool {
    let Ok(pub_key) = RsaPublicKey::from_public_key_der(pub_der) else {
        return false;
    };
    if pub_key.n().bit_width() < 2048
        && !(authenticated_store_author && pub_key.n().bit_width() == 1024)
    {
        return false;
    }
    let Ok(sig) = RsaSignature::try_from(sig_bytes) else {
        return false;
    };
    let verifier = RsaVerifyingKey::<Sha256>::new(pub_key);
    verifier.verify(signed_msg, &sig).is_ok()
}

fn verify_ecdsa_crx3_proof(pub_der: &[u8], sig_bytes: &[u8], signed_msg: &[u8]) -> bool {
    let Ok(pub_key) = P256Key::from_public_key_der(pub_der) else {
        return false;
    };
    let Ok(sig) = P256Signature::from_der(sig_bytes) else {
        return false;
    };
    pub_key.verify(signed_msg, &sig).is_ok()
}

/// Encodes 16 raw CRX ID bytes into the 32-character Chrome extension ID alphabet (`a`..=`p`).
fn encode_chrome_id(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push((b'a' + (b >> 4)) as char);
        out.push((b'a' + (b & 0x0f)) as char);
    }
    out
}

// Minimal, bounds-checked Protobuf wire decoder for CRX3 header messages (zero unsafe, zero protoc).

fn read_varint(data: &[u8], pos: &mut usize) -> Result<u64> {
    let mut res = 0u64;
    let mut shift = 0u32;
    for _ in 0..10 {
        if *pos >= data.len() {
            bail!("unexpected EOF in protobuf varint");
        }
        let b = data[*pos];
        if shift == 63 && b > 1 {
            bail!("protobuf varint overflow");
        }
        *pos += 1;
        res |= u64::from(b & 0x7f)
            .checked_shl(shift)
            .ok_or_else(|| anyhow!("varint shift overflow"))?;
        if (b & 0x80) == 0 {
            return Ok(res);
        }
        shift += 7;
    }
    bail!("malformed protobuf varint")
}

fn read_len_delimited<'a>(data: &'a [u8], pos: &mut usize) -> Result<&'a [u8]> {
    let len = usize::try_from(read_varint(data, pos)?).map_err(|_| anyhow!("length overflow"))?;
    let end = pos
        .checked_add(len)
        .ok_or_else(|| anyhow!("slice end overflow"))?;
    if end > data.len() {
        bail!("protobuf length-delimited field out of bounds");
    }
    let slice = &data[*pos..end];
    *pos = end;
    Ok(slice)
}

fn skip_pb_field(data: &[u8], pos: &mut usize, wire_type: u64) -> Result<()> {
    match wire_type {
        0 => {
            let _ = read_varint(data, pos)?;
        }
        1 => {
            *pos = pos
                .checked_add(8)
                .filter(|&e| e <= data.len())
                .ok_or_else(|| anyhow!("EOF in fixed64"))?;
        }
        2 => {
            let _ = read_len_delimited(data, pos)?;
        }
        5 => {
            *pos = pos
                .checked_add(4)
                .filter(|&e| e <= data.len())
                .ok_or_else(|| anyhow!("EOF in fixed32"))?;
        }
        _ => bail!("unsupported protobuf wire type {wire_type}"),
    }
    Ok(())
}

fn decode_asymmetric_key_proof(data: &[u8]) -> Result<(&[u8], &[u8])> {
    let mut pos = 0usize;
    let mut public_key: Option<&[u8]> = None;
    let mut signature: Option<&[u8]> = None;
    while pos < data.len() {
        let tag = read_varint(data, &mut pos)?;
        let field = tag >> 3;
        if !(1..=0x1fff_ffff).contains(&field) {
            bail!("invalid protobuf field");
        }
        let wire = tag & 0x7;
        match (field, wire) {
            (1, 2) => {
                if public_key
                    .replace(read_len_delimited(data, &mut pos)?)
                    .is_some()
                {
                    bail!("duplicate public_key");
                }
            }
            (2, 2) => {
                if signature
                    .replace(read_len_delimited(data, &mut pos)?)
                    .is_some()
                {
                    bail!("duplicate signature");
                }
            }
            _ => skip_pb_field(data, &mut pos, wire)?,
        }
    }
    Ok((
        public_key.ok_or_else(|| anyhow!("AsymmetricKeyProof missing public_key"))?,
        signature.ok_or_else(|| anyhow!("AsymmetricKeyProof missing signature"))?,
    ))
}

fn decode_crx_header(data: &[u8]) -> Result<ParsedCrxHeader<'_>> {
    let mut pos = 0usize;
    let mut out = ParsedCrxHeader::default();
    while pos < data.len() {
        let tag = read_varint(data, &mut pos)?;
        let field = tag >> 3;
        if !(1..=0x1fff_ffff).contains(&field) {
            bail!("invalid protobuf field");
        }
        let wire = tag & 0x7;
        match (field, wire) {
            (2, 2) => {
                let proof = read_len_delimited(data, &mut pos)?;
                if proof.len() > 8192 || out.rsa_proofs.len() + out.ecdsa_proofs.len() >= 16 {
                    bail!("CRX proof limit exceeded");
                }
                out.rsa_proofs.push(decode_asymmetric_key_proof(proof)?);
            }
            (3, 2) => {
                let proof = read_len_delimited(data, &mut pos)?;
                if proof.len() > 8192 || out.rsa_proofs.len() + out.ecdsa_proofs.len() >= 16 {
                    bail!("CRX proof limit exceeded");
                }
                out.ecdsa_proofs.push(decode_asymmetric_key_proof(proof)?);
            }
            (10000, 2) => {
                if out
                    .signed_header_data
                    .replace(read_len_delimited(data, &mut pos)?)
                    .is_some()
                {
                    bail!("duplicate signed header");
                }
            }
            _ => skip_pb_field(data, &mut pos, wire)?,
        }
    }
    Ok(out)
}

fn decode_signed_data_crx_id(data: &[u8]) -> Result<&[u8]> {
    let mut pos = 0usize;
    let mut crx_id: Option<&[u8]> = None;
    while pos < data.len() {
        let tag = read_varint(data, &mut pos)?;
        let field = tag >> 3;
        if !(1..=0x1fff_ffff).contains(&field) {
            bail!("invalid protobuf field");
        }
        let wire = tag & 0x7;
        match (field, wire) {
            (1, 2) => {
                if crx_id
                    .replace(read_len_delimited(data, &mut pos)?)
                    .is_some()
                {
                    bail!("duplicate crx_id");
                }
            }
            _ => skip_pb_field(data, &mut pos, wire)?,
        }
    }
    crx_id.ok_or_else(|| anyhow!("SignedData missing crx_id"))
}

// --- ZIP & manifest helpers ---

fn read_bounded_file(path: &Path, max_bytes: u64) -> Result<Vec<u8>> {
    let file = File::open(path).with_context(|| format!("open {}", path.display()))?;
    let meta = file.metadata()?;
    if !meta.is_file() {
        bail!("not a regular file");
    }
    if meta.len() > max_bytes {
        bail!("file exceeds size cap ({max_bytes} bytes)");
    }
    let mut buf = Vec::new();
    file.take(max_bytes + 1).read_to_end(&mut buf)?;
    if buf.len() as u64 > max_bytes {
        bail!("file exceeds size cap ({max_bytes} bytes)");
    }
    Ok(buf)
}

fn is_safe_rel_zip_path(name: &str) -> bool {
    if name.is_empty() || name.contains('\0') || name.contains('\\') {
        return false;
    }
    let p = Path::new(name);
    if p.is_absolute()
        || name.contains(':')
        || name.split('/').any(|part| part.is_empty() || part == ".")
    {
        return false;
    }
    for comp in p.components() {
        match comp {
            Component::Normal(_) => {}
            _ => return false,
        }
    }
    true
}

fn validate_zip_safety<R: Read + std::io::Seek>(archive: &mut ZipArchive<R>) -> Result<()> {
    if archive.len() > MAX_ZIP_ENTRIES {
        bail!("archive has too many entries ({})", archive.len());
    }
    let mut total_unpacked = 0u64;
    let mut names = HashSet::new();
    for i in 0..archive.len() {
        let mut entry = archive.by_index(i)?;
        let name = entry.name()?.into_owned();
        if !names.insert(name.clone())
            || entry.is_symlink()
            || !is_safe_rel_zip_path(name.strip_suffix('/').unwrap_or(&name))
        {
            bail!("unsafe path in archive (Zip Slip rejected): {name}");
        }
        if entry.size() > MAX_SINGLE_FILE_BYTES {
            bail!("entry {name} exceeds single-file cap");
        }
        // Do not trust central-directory sizes. Decode under a hard cap and verify CRC.
        let copied = std::io::copy(
            &mut entry.by_ref().take(MAX_SINGLE_FILE_BYTES + 1),
            &mut std::io::sink(),
        )?;
        if copied != entry.size() {
            bail!("ZIP entry size mismatch");
        }
        total_unpacked += copied;
        if total_unpacked > MAX_UNPACKED_TOTAL_BYTES {
            bail!("archive exceeds unpacked size cap (Zip Bomb rejected)");
        }
    }
    Ok(())
}

fn read_zip_text<R: Read + std::io::Seek>(
    archive: &mut ZipArchive<R>,
    name: &str,
) -> Result<String> {
    let entry = archive.by_name(name)?;
    const MAX_JSON: u64 = 2 * 1024 * 1024;
    if entry.size() > MAX_JSON {
        bail!("JSON превышает 2 МБ");
    }
    let mut buf = Vec::new();
    entry.take(MAX_JSON + 1).read_to_end(&mut buf)?;
    if buf.len() as u64 > MAX_JSON {
        bail!("{name} exceeds size limit");
    }
    Ok(String::from_utf8(buf)?)
}

fn parse_manifest_json(raw: &str) -> Result<Value> {
    let clean = raw.strip_prefix('\u{feff}').unwrap_or(raw);
    let m: Value = serde_json::from_str(clean).context("invalid JSON in manifest.json")?;
    if !matches!(m["manifest_version"].as_u64(), Some(2 | 3))
        || manifest_string(&m, "name").is_none()
        || manifest_string(&m, "version").is_none()
    {
        bail!("Недопустимый манифест расширения");
    }
    Ok(m)
}

fn sanitize_display_string(raw: &str, max_chars: usize) -> String {
    let mut out = String::with_capacity(raw.len().min(max_chars * 4));
    let mut prev_space = false;
    let mut count = 0usize;
    for ch in raw.chars() {
        if count >= max_chars {
            break;
        }
        if matches!(
            ch,
            '\u{007F}'
                | '\u{0080}'..='\u{009F}'
                | '\u{00AD}'
                | '\u{200B}'..='\u{200F}'
                | '\u{2028}'..='\u{202E}'
                | '\u{2060}'
                | '\u{2066}'..='\u{2069}'
                | '\u{061C}'
                | '\u{FEFF}'
        ) {
            continue;
        }
        let mapped = if ch.is_control() || ch.is_whitespace() { ' ' } else { ch };
        if mapped == ' ' {
            if !prev_space && !out.is_empty() {
                out.push(' ');
                count += 1;
            }
            prev_space = true;
        } else {
            out.push(mapped);
            count += 1;
            prev_space = false;
        }
    }
    out.trim().to_string()
}

fn manifest_string(manifest: &Value, key: &str) -> Option<String> {
    let max_len = if key == "version" { 32 } else { 120 };
    manifest
        .get(key)
        .and_then(Value::as_str)
        .map(|s| sanitize_display_string(s, max_len))
        .filter(|s| !s.is_empty())
}

fn resolve_i18n_name<R: Read + std::io::Seek>(
    archive: &mut ZipArchive<R>,
    manifest: &Value,
    raw_name: &str,
) -> String {
    let Some(inner) = raw_name
        .strip_prefix("__MSG_")
        .and_then(|s| s.strip_suffix("__"))
    else {
        return raw_name.to_string();
    };
    let locale = manifest_string(manifest, "default_locale").unwrap_or_else(|| "en".to_string());
    for cand in [locale.as_str(), "ru", "en", "en_US"] {
        let path = format!("_locales/{cand}/messages.json");
        if let Ok(text) = read_zip_text(archive, &path) {
            if let Ok(json) = serde_json::from_str::<Value>(&text) {
                if let Some(val) = json
                    .as_object()
                    .and_then(|obj| {
                        obj.iter()
                            .find(|(k, _)| k.eq_ignore_ascii_case(inner))
                            .map(|(_, v)| v)
                    })
                    .and_then(|v| v.get("message"))
                    .and_then(Value::as_str)
                {
                    if !val.trim().is_empty() {
                        let clean = sanitize_display_string(val, 80);
                        if !clean.is_empty() {
                            return clean;
                        }
                    }
                }
            }
        }
    }
    sanitize_display_string(raw_name, 80)
}

fn collect_permissions(manifest: &Value) -> Vec<String> {
    let mut seen = HashSet::new();
    let matches = manifest["content_scripts"]
        .as_array()
        .into_iter()
        .flatten()
        .map(|cs| &cs["matches"]);
    [
        &manifest["permissions"],
        &manifest["optional_permissions"],
        &manifest["host_permissions"],
        &manifest["optional_host_permissions"],
    ]
        .into_iter()
        .chain(matches)
        .filter_map(Value::as_array)
        .flatten()
        .filter_map(Value::as_str)
        .filter(|s| seen.insert(*s))
        .map(str::to_owned)
        .collect()
}

fn hex_lower(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        use std::fmt::Write as _;
        let _ = write!(&mut s, "{b:02x}");
    }
    s
}

#[cfg(test)]
mod tests {
    use super::*;
    use p256::ecdsa::{signature::Signer as _, SigningKey as P256SigningKey};
    use p256::elliptic_curve::Generate;
    use p256::pkcs8::EncodePublicKey as _;
    use rsa::pkcs1v15::SigningKey as RsaSigningKey;
    use rsa::signature::SignatureEncoding as _;
    use rsa::PrivateKey as RsaPrivateKey;
    use tempfile::tempdir;

    fn write_varint(out: &mut Vec<u8>, mut v: u64) {
        loop {
            let mut b = (v & 0x7f) as u8;
            v >>= 7;
            if v != 0 {
                b |= 0x80;
            }
            out.push(b);
            if v == 0 {
                break;
            }
        }
    }

    fn write_pb_bytes(out: &mut Vec<u8>, field: u64, payload: &[u8]) {
        write_varint(out, (field << 3) | 2);
        write_varint(out, payload.len() as u64);
        out.extend_from_slice(payload);
    }

    fn build_zip(files: &[(&str, &[u8])]) -> Vec<u8> {
        let mut cursor = Cursor::new(Vec::new());
        {
            let mut zw = ZipWriter::new(&mut cursor);
            let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
            for (name, content) in files {
                zw.start_file(*name, opts).unwrap();
                zw.write_all(content).unwrap();
            }
            zw.finish().unwrap();
        }
        cursor.into_inner()
    }

    fn build_signed_crx3_ecdsa(zip_bytes: &[u8]) -> (Vec<u8>, String) {
        let sk = P256SigningKey::generate_from_rng(&mut rand::rng());
        let vk = *sk.verifying_key();
        let pub_der = p256::PublicKey::from(&vk).to_public_key_der().unwrap();
        let crx_id = &Sha256::digest(pub_der.as_bytes())[..16];

        let mut signed_header_data = Vec::new();
        write_pb_bytes(&mut signed_header_data, 1, crx_id);

        let mut msg = Vec::new();
        msg.extend_from_slice(CRX3_SIGNED_DATA_PREFIX);
        msg.extend_from_slice(&(signed_header_data.len() as u32).to_le_bytes());
        msg.extend_from_slice(&signed_header_data);
        msg.extend_from_slice(zip_bytes);

        let sig: P256Signature = sk.sign(&msg);
        let sig_der = sig.to_der();

        let mut proof = Vec::new();
        write_pb_bytes(&mut proof, 1, pub_der.as_bytes());
        write_pb_bytes(&mut proof, 2, sig_der.as_bytes());

        let mut header = Vec::new();
        write_pb_bytes(&mut header, 3, &proof);
        write_pb_bytes(&mut header, 10000, &signed_header_data);

        let mut crx = Vec::new();
        crx.extend_from_slice(CRX3_MAGIC);
        crx.extend_from_slice(&3u32.to_le_bytes());
        crx.extend_from_slice(&(header.len() as u32).to_le_bytes());
        crx.extend_from_slice(&header);
        crx.extend_from_slice(zip_bytes);

        (crx, encode_chrome_id(crx_id))
    }

    fn build_signed_crx3_rsa(zip_bytes: &[u8], bits: usize) -> (Vec<u8>, String) {
        let priv_key = RsaPrivateKey::new(&mut rand::rng(), bits).unwrap();
        let pub_der = priv_key.to_public_key().to_public_key_der().unwrap();
        let crx_id = &Sha256::digest(pub_der.as_bytes())[..16];

        let mut signed_header_data = Vec::new();
        write_pb_bytes(&mut signed_header_data, 1, crx_id);

        let mut msg = Vec::new();
        msg.extend_from_slice(CRX3_SIGNED_DATA_PREFIX);
        msg.extend_from_slice(&(signed_header_data.len() as u32).to_le_bytes());
        msg.extend_from_slice(&signed_header_data);
        msg.extend_from_slice(zip_bytes);

        let signing_key = RsaSigningKey::<Sha256>::new(priv_key);
        let sig = signing_key.sign(&msg).to_bytes();

        let mut proof = Vec::new();
        write_pb_bytes(&mut proof, 1, pub_der.as_bytes());
        write_pb_bytes(&mut proof, 2, sig.as_ref());

        let mut header = Vec::new();
        write_pb_bytes(&mut header, 2, &proof);
        write_pb_bytes(&mut header, 10000, &signed_header_data);

        let mut crx = Vec::new();
        crx.extend_from_slice(CRX3_MAGIC);
        crx.extend_from_slice(&3u32.to_le_bytes());
        crx.extend_from_slice(&(header.len() as u32).to_le_bytes());
        crx.extend_from_slice(&header);
        crx.extend_from_slice(zip_bytes);

        (crx, encode_chrome_id(crx_id))
    }

    #[test]
    fn parses_amo_and_chrome_store_inputs() {
        assert_eq!(
            parse_store_input("https://addons.mozilla.org/ru/firefox/addon/darkreader/"),
            StoreInput::AmoSlug {
                slug: "darkreader".to_string()
            }
        );
        assert_eq!(
            parse_store_input(
                "https://chromewebstore.google.com/detail/dark-reader/eimadpbcbfnmbkopoojfekhnkhdbieeh"
            ),
            StoreInput::ChromeId {
                id: "eimadpbcbfnmbkopoojfekhnkhdbieeh".to_string()
            }
        );
        assert_eq!(
            parse_store_input("eimadpbcbfnmbkopoojfekhnkhdbieeh"),
            StoreInput::ChromeId {
                id: "eimadpbcbfnmbkopoojfekhnkhdbieeh".to_string()
            }
        );
        assert_eq!(
            parse_store_input("violentmonkey"),
            StoreInput::AmoSlug {
                slug: "violentmonkey".to_string()
            }
        );
    }

    #[test]
    fn verifies_ecdsa_and_rsa_crx3_and_converts_mv3_manifest() {
        let dir = tempdir().unwrap();
        let manifest = r#"{
            "manifest_version": 3,
            "name": "Test Chrome Ext",
            "version": "1.2.3",
            "key": "MIIBIjAN...",
            "minimum_chrome_version": "110",
            "permissions": ["storage", "tabs", "sidePanel", "offscreen"],
            "background": { "service_worker": "bg.js" },
            "content_scripts": [{ "matches": ["<all_urls>"], "js": ["cs.js"] }]
        }"#;
        let zip_bytes = build_zip(&[
            ("manifest.json", manifest.as_bytes()),
            ("bg.js", b"chrome.sidePanel.open();"),
            ("cs.js", b"console.log('hi');"),
        ]);

        // 1. ECDSA-P256 CRX3
        let (crx_ec, expected_id) = build_signed_crx3_ecdsa(&zip_bytes);
        let crx_path = dir.path().join("ec.crx");
        fs::write(&crx_path, &crx_ec).unwrap();
        let report = verify_and_convert_crx(&crx_path, dir.path(), None).unwrap();
        assert_eq!(report.chrome_id, expected_id);
        // A valid author proof alone is sufficient only for a local file.
        assert!(verify_and_convert_crx(&crx_path, dir.path(), Some(&expected_id)).is_err());
        assert_eq!(report.gecko_id, format!("{expected_id}@crx.quell.browser"));
        assert!(report.signature_verified);
        assert_eq!(report.compatibility, "partial");
        assert!(report
            .unsupported_apis
            .iter()
            .any(|w| w.contains("sidePanel")));
        assert!(report
            .unsupported_apis
            .iter()
            .any(|w| w.contains("offscreen")));

        // Verify output XPI manifest was adapted cleanly
        let xpi_bytes = fs::read(&report.output_xpi_path).unwrap();
        let mut out_zip = ZipArchive::new(Cursor::new(xpi_bytes)).unwrap();
        let out_manifest: Value =
            serde_json::from_str(&read_zip_text(&mut out_zip, "manifest.json").unwrap()).unwrap();
        assert_eq!(
            out_manifest
                .pointer("/browser_specific_settings/gecko/id")
                .and_then(Value::as_str),
            Some(report.gecko_id.as_str())
        );
        assert!(out_manifest.get("key").is_none());
        assert!(out_manifest.pointer("/background/service_worker").is_none());
        let bg_scripts = out_manifest
            .pointer("/background/scripts")
            .and_then(Value::as_array)
            .unwrap();
        assert_eq!(bg_scripts[0].as_str(), Some(QUELL_CHROME_SHIM_NAME));
        assert_eq!(bg_scripts[1].as_str(), Some("bg.js"));
        assert!(out_zip.by_name(QUELL_CHROME_SHIM_NAME).is_ok());

        // 2. RSA-2048 CRX3 (and reject weak RSA-1024)
        let (crx_rsa_weak, weak_id) = build_signed_crx3_rsa(&zip_bytes, 1024);
        let weak_path = dir.path().join("rsa_weak.crx");
        fs::write(&weak_path, &crx_rsa_weak).unwrap();
        assert!(verify_and_convert_crx(&weak_path, dir.path(), None).is_err());
        assert!(verify_and_convert_crx(&weak_path, dir.path(), Some(&weak_id)).is_err());

        let (crx_rsa, expected_rsa_id) = build_signed_crx3_rsa(&zip_bytes, 2048);
        let rsa_path = dir.path().join("rsa.crx");
        fs::write(&rsa_path, &crx_rsa).unwrap();
        let report_rsa = verify_and_convert_crx(&rsa_path, dir.path(), None).unwrap();
        assert_eq!(report_rsa.chrome_id, expected_rsa_id);
        assert!(report_rsa.signature_verified);
    }

    #[test]
    fn rejects_tampered_crx3_signature() {
        let dir = tempdir().unwrap();
        let zip_bytes = build_zip(&[(
            "manifest.json",
            br#"{"manifest_version":3,"name":"Safe","version":"1.0"}"#,
        )]);
        let (mut crx, _) = build_signed_crx3_ecdsa(&zip_bytes);
        // Flip last byte of ZIP payload
        let last = crx.len() - 1;
        crx[last] ^= 0x01;
        let path = dir.path().join("tampered.crx");
        fs::write(&path, &crx).unwrap();
        assert!(verify_and_convert_crx(&path, dir.path(), None).is_err());
    }

    #[test]
    fn rejects_zip_slip_in_xpi() {
        let dir = tempdir().unwrap();
        let bad_zip = build_zip(&[
            (
                "manifest.json",
                br#"{"manifest_version":2,"name":"Bad","version":"1.0"}"#,
            ),
            ("../escape.txt", b"pwn"),
        ]);
        let path = dir.path().join("bad.xpi");
        fs::write(&path, &bad_zip).unwrap();
        assert!(inspect_xpi(&path, None).is_err());
    }

    #[test]
    fn rejects_ambiguous_paths_and_store_urls() {
        for name in ["scripts//a.js", "scripts/./a.js", "C:/a.js"] {
            assert!(!is_safe_rel_zip_path(name), "{name}");
        }
        for url in [
            "https://user@addons.mozilla.org/firefox/addon/example/",
            "https://addons.mozilla.org:8443/firefox/downloads/file/1/a.xpi",
            ".",
        ] {
            assert!(matches!(parse_store_input(url), StoreInput::Invalid { .. }));
        }
    }

    #[test]
    fn rejects_overflow_and_duplicate_identity_fields() {
        assert!(read_varint(
            &[0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 2],
            &mut 0
        )
        .is_err());
        let mut bytes = vec![];
        write_pb_bytes(&mut bytes, 1, &[1; 16]);
        write_pb_bytes(&mut bytes, 1, &[2; 16]);
        assert!(decode_signed_data_crx_id(&bytes).is_err());
    }

    #[test]
    fn rejects_invalid_manifests_and_reserved_id() {
        let dir = tempdir().unwrap();
        let path = dir.path().join("bad.xpi");
        for raw in [
            r#"[]"#,
            r#"{"manifest_version":4294967299,"name":"X","version":"1"}"#,
            r#"{"manifest_version":2,"name":"X","version":"1","applications":{"gecko":{"id":"quell-shield@quell.browser"}}}"#,
        ] {
            fs::write(&path, build_zip(&[("manifest.json", raw.as_bytes())])).unwrap();
            assert!(inspect_xpi(&path, None).is_err(), "{raw}");
        }
    }

    #[test]
    fn includes_content_script_sites_and_keeps_session_storage_ephemeral() {
        let m = serde_json::json!({"content_scripts":[{"matches":["https://example.org/*"]}]});
        assert_eq!(collect_permissions(&m), ["https://example.org/*"]);
        assert!(!QUELL_CHROME_SHIM_JS.contains("storage.session = g.chrome.storage.local"));
    }

    #[test]
    fn refuses_to_remove_chrome_sandbox() {
        let dir = tempdir().unwrap();
        let crx = dir.path().join("sandbox.crx");
        let archive = build_zip(&[("manifest.json", br#"{"manifest_version":3,"name":"Sandbox","version":"1","sandbox":{"pages":["renderer.html"]}}"#), ("renderer.html", b"test")]);
        fs::write(&crx, build_signed_crx3_ecdsa(&archive).0).unwrap();
        assert!(verify_and_convert_crx(&crx, dir.path(), None).is_err());
    }

    #[test]
    fn validates_amo_digest_and_localized_names() {
        let dir = tempdir().unwrap();
        let xpi = dir.path().join("localized.xpi");
        let bytes = build_zip(&[("manifest.json", br#"{"manifest_version":2,"name":"__MSG_name__","version":"1","default_locale":"en"}"#), ("_locales/en/messages.json",br#"{"Name":{"message":"Localized"}}"#)]);
        let hash = format!("sha256:{}", hex_lower(&Sha256::digest(&bytes)));
        fs::write(&xpi, bytes).unwrap();
        let report = inspect_xpi(&xpi, Some(&hash)).unwrap();
        assert!(report.sha256_verified);
        assert_eq!(report.name, "Localized");
        assert!(inspect_xpi(&xpi, Some(&"0".repeat(64))).is_err());
    }

    #[test]
    fn resolves_only_packaged_classic_worker_dependencies() {
        for bad in ["../bad.js", "https://example.org/a.js", "a%2fb.js", "/a.js", "a.js?x"] {
            assert!(parse_worker_imports("sw.js", &format!("importScripts('{bad}');")).is_none());
        }
        assert!(parse_worker_imports("sw.js", "importScripts(variable);").is_none());
        let dir = tempdir().unwrap();
        let crx = dir.path().join("worker.crx");
        let archive = build_zip(&[
            ("manifest.json", br#"{"manifest_version":3,"name":"Worker","version":"1","background":{"service_worker":"js/sw.js"}}"#),
            ("js/sw.js", br#"/* license */ importScripts("config.js"); start(config);"#),
            ("js/config.js", b"const config = 42;"),
            ("isolated.js", b"window.wrappedJSObject||init()"),
        ]);
        fs::write(&crx, build_signed_crx3_ecdsa(&archive).0).unwrap();
        let report = verify_and_convert_crx(&crx, dir.path(), None).unwrap();
        assert!(!report.unsupported_apis.iter().any(|a| a.contains("importScripts")));
        assert!(report.warnings.iter().any(|w| w.contains("wrappedJSObject")));
        let mut zip = ZipArchive::new(File::open(report.output_xpi_path).unwrap()).unwrap();
        let m: Value = serde_json::from_str(&read_zip_text(&mut zip, "manifest.json").unwrap()).unwrap();
        assert_eq!(m["background"]["scripts"][1], "js/config.js");
        let entry = m["background"]["scripts"][2].as_str().unwrap();
        let body = read_zip_text(&mut zip, entry).unwrap();
        assert!(body.contains("/* license */") && body.contains("start(config)"));
        assert!(!body.contains("importScripts("));
        assert!(read_zip_text(&mut zip, "js/sw.js").unwrap().contains("importScripts("));
    }

    #[test]
    fn adapts_dual_background_module_sw_main_world_and_bss_safely() {
        let mut dual = serde_json::json!({
            "manifest_version": 3,
            "name": "Dual",
            "version": "1.0",
            "background": { "scripts": ["ff.js"], "service_worker": "sw.js", "persistent": true },
            "browser_specific_settings": { "gecko": { "id": "orig@example.org", "strict_min_version": "120.0" } },
            "host_permissions": ["https://example.org/*", "chrome://settings/*"],
            "optional_permissions": ["tabs", "sidePanel"],
            "web_accessible_resources": [{ "resources": ["a.js"], "matches": ["<all_urls>"], "use_dynamic_url": true }],
            "content_scripts": [
                { "matches": ["https://example.org/*", "chrome://newtab/*"], "js": ["main.js"], "world": "MAIN" },
                { "matches": ["chrome://settings/*"], "js": ["drop.js"] },
                { "matches": ["https://example.org/*"], "js": ["iso.js"] }
            ]
        });
        let mut warnings = Vec::new();
        let (boot_none, iso) = adapt_chrome_manifest(&mut dual, "abc@crx.quell.browser", &mut warnings);
        assert!(boot_none.is_none());
        assert!(iso);
        assert!(dual.pointer("/background/service_worker").is_none());
        assert!(dual.pointer("/background/persistent").is_none());
        assert_eq!(
            dual.pointer("/background/scripts").unwrap(),
            &serde_json::json!([QUELL_CHROME_SHIM_NAME, "ff.js"])
        );
        assert_eq!(
            dual.pointer("/browser_specific_settings/gecko/id").and_then(Value::as_str),
            Some("abc@crx.quell.browser")
        );
        assert_eq!(
            dual.pointer("/browser_specific_settings/gecko/strict_min_version").and_then(Value::as_str),
            Some("120.0")
        );
        assert_eq!(dual.pointer("/host_permissions").unwrap(), &serde_json::json!(["https://example.org/*"]));
        assert_eq!(dual.pointer("/optional_permissions").unwrap(), &serde_json::json!(["tabs"]));
        assert!(dual.pointer("/web_accessible_resources/0/use_dynamic_url").is_none());
        assert_eq!(dual.pointer("/content_scripts").and_then(Value::as_array).unwrap().len(), 2);
        assert_eq!(dual.pointer("/content_scripts/0/js").unwrap(), &serde_json::json!(["main.js"]));
        assert_eq!(
            dual.pointer("/content_scripts/1/js").unwrap(),
            &serde_json::json!([QUELL_CHROME_SHIM_NAME, QUELL_CHROME_ISOLATED_NAME, "iso.js"])
        );
        assert!(QUELL_CHROME_SHIM_JS.contains("DOM_PARSER"));
        assert!(QUELL_CHROME_SHIM_JS.contains("DOM_SCRAPING"));
        assert!(collect_permissions(&serde_json::json!({
            "optional_permissions": ["bookmarks"],
            "optional_host_permissions": ["https://opt.example/*"]
        }))
        .iter()
        .any(|p| p == "https://opt.example/*"));

        let mut mod_sw = serde_json::json!({
            "manifest_version": 3,
            "name": "Mod",
            "version": "1.0",
            "options_page": "options.html",
            "background": { "service_worker": "bg/index.js", "type": "module" }
        });
        let (boot_opt, mod_iso) = adapt_chrome_manifest(&mut mod_sw, "mod@crx.quell.browser", &mut warnings);
        let boot = boot_opt.unwrap();
        assert!(!mod_iso);
        assert!(boot.contains(QUELL_CHROME_SHIM_NAME));
        assert!(boot.contains("./bg/index.js"));
        assert_eq!(
            mod_sw.pointer("/background/scripts").unwrap(),
            &serde_json::json!([QUELL_CHROME_MODULE_BOOT_NAME])
        );
        assert!(mod_sw.get("options_page").is_none());
        assert_eq!(
            mod_sw.pointer("/options_ui/page").and_then(Value::as_str),
            Some("options.html")
        );
    }

    #[test]
    fn rsa_1024_only_allowed_for_authenticated_store_author() {
        let priv_key = RsaPrivateKey::new(&mut rand::rng(), 1024).unwrap();
        let pub_der = priv_key.to_public_key().to_public_key_der().unwrap();
        let msg = b"CRX3 SignedData\x00test";
        let sig = RsaSigningKey::<Sha256>::new(priv_key).sign(msg).to_bytes();
        assert!(!verify_rsa_crx3_proof(pub_der.as_bytes(), sig.as_ref(), msg, false));
        assert!(verify_rsa_crx3_proof(pub_der.as_bytes(), sig.as_ref(), msg, true));
    }

    #[test]
    fn embeds_isolated_shim_and_handles_use_strict_multiple_import_scripts() {
        let dir = tempdir().unwrap();
        let crx = dir.path().join("iso_multi.crx");
        let archive = build_zip(&[
            (
                "manifest.json",
                br#"{
                    "manifest_version": 3,
                    "name": "Multi Import",
                    "version": "1.0",
                    "options_page": "prefs.html",
                    "background": { "service_worker": "bg/sw.js" },
                    "web_accessible_resources": [
                        { "resources": ["ui.css"], "matches": ["https://youtube.com/*", "chrome://newtab/*"] },
                        { "resources": ["onlychrome.css"], "matches": ["chrome://settings/*"] }
                    ],
                    "content_scripts": [
                        { "matches": ["https://youtube.com/*"], "exclude_matches": ["chrome://settings/*"], "js": ["cs.js"] },
                        { "matches": ["https://youtube.com/*"], "js": ["page.js"], "world": "MAIN" }
                    ]
                }"#,
            ),
            (
                "bg/sw.js",
                br#"'use strict';
                // first
                importScripts("a.js", "b.js");
                importScripts("./b.js", "c.js");
                boot();"#,
            ),
            ("bg/a.js", b"const a = 1;"),
            ("bg/b.js", b"const b = 2;"),
            ("bg/c.js", b"const c = 3;"),
            ("cs.js", b"if (window.wrappedJSObject) throw Error('gecko');"),
            ("page.js", b"console.log('main');"),
        ]);
        fs::write(&crx, build_signed_crx3_ecdsa(&archive).0).unwrap();
        let report = verify_and_convert_crx(&crx, dir.path(), None).unwrap();
        assert!(!report.unsupported_apis.iter().any(|a| a.contains("importScripts")));
        let mut zip = ZipArchive::new(File::open(report.output_xpi_path).unwrap()).unwrap();
        assert!(zip.by_name(QUELL_CHROME_SHIM_NAME).is_ok());
        assert!(zip.by_name(QUELL_CHROME_ISOLATED_NAME).is_ok());
        let m: Value = serde_json::from_str(&read_zip_text(&mut zip, "manifest.json").unwrap()).unwrap();
        assert_eq!(
            m["background"]["scripts"],
            serde_json::json!([QUELL_CHROME_SHIM_NAME, "bg/a.js", "bg/b.js", "bg/c.js", CLASSIC_BOOT])
        );
        assert_eq!(
            m["content_scripts"][0]["js"],
            serde_json::json!([QUELL_CHROME_SHIM_NAME, QUELL_CHROME_ISOLATED_NAME, "cs.js"])
        );
        assert_eq!(m["content_scripts"][0]["exclude_matches"], serde_json::json!([]));
        assert_eq!(m["content_scripts"][1]["js"], serde_json::json!(["page.js"]));
        assert_eq!(m["options_ui"]["page"], "prefs.html");
        assert_eq!(m["web_accessible_resources"].as_array().unwrap().len(), 1);
        assert_eq!(
            m["web_accessible_resources"][0]["matches"],
            serde_json::json!(["https://youtube.com/*"])
        );
    }
}
