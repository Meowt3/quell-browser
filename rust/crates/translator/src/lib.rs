use serde::{Deserialize, Serialize};
use std::collections::HashMap;

/// Maximum cached `(target_lang, normalized_markup)` entries kept in RAM.
/// At ~140 bytes average per entry, 4000 entries uses ~560 KB max and 0 bytes when unused.
const MAX_CACHE_ENTRIES: usize = 4000;
/// Maximum UTF-8 characters packed into a single GTX HTTP POST batch request.
const MAX_BATCH_CHARS: usize = 4200;
/// Maximum individual blocks packed into one POST batch request.
const MAX_BATCH_SEGMENTS: usize = 24;
/// Maximum single block length sent to the translator.
const MAX_SEGMENT_CHARS: usize = 3000;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct LanguageInfo {
    pub code: &'static str,
    pub label: &'static str,
}

pub const SUPPORTED_LANGUAGES: &[LanguageInfo] = &[
    LanguageInfo { code: "ru", label: "Русский" },
    LanguageInfo { code: "en", label: "English" },
    LanguageInfo { code: "uk", label: "Українська" },
    LanguageInfo { code: "de", label: "Deutsch" },
    LanguageInfo { code: "fr", label: "Français" },
    LanguageInfo { code: "es", label: "Español" },
    LanguageInfo { code: "it", label: "Italiano" },
    LanguageInfo { code: "pt", label: "Português" },
    LanguageInfo { code: "pl", label: "Polski" },
    LanguageInfo { code: "tr", label: "Türkçe" },
    LanguageInfo { code: "zh-CN", label: "中文 (简体)" },
    LanguageInfo { code: "ja", label: "日本語" },
    LanguageInfo { code: "ko", label: "한국어" },
    LanguageInfo { code: "ar", label: "العربية" },
    LanguageInfo { code: "hi", label: "हिन्दी" },
    LanguageInfo { code: "kk", label: "Қазақша" },
    LanguageInfo { code: "be", label: "Беларуская" },
    LanguageInfo { code: "cs", label: "Čeština" },
    LanguageInfo { code: "nl", label: "Nederlands" },
    LanguageInfo { code: "vi", label: "Tiếng Việt" },
];

pub fn normalize_target_lang(raw: &str) -> String {
    let trimmed = raw.trim();
    for lang in SUPPORTED_LANGUAGES {
        if lang.code.eq_ignore_ascii_case(trimmed) {
            return lang.code.to_string();
        }
    }
    let ok = !trimmed.is_empty()
        && trimmed.len() <= 8
        && trimmed
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-');
    if ok {
        trimmed.to_string()
    } else {
        "ru".to_string()
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TranslateSegment {
    pub id: u32,
    pub text: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct TranslatedSegment {
    pub id: u32,
    pub text: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PendingBatchItem {
    pub ids: Vec<u32>,
    pub norm_text: String,
    pub lead_ws: Vec<String>,
    pub trail_ws: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TranslationBatchRequest {
    pub url: String,
    #[serde(default)]
    pub body: String,
    pub target_lang: String,
    pub items: Vec<PendingBatchItem>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TranslationPlan {
    pub target_lang: String,
    pub immediate: Vec<TranslatedSegment>,
    pub batches: Vec<TranslationBatchRequest>,
    pub cache_hits: usize,
    pub skipped: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppliedTranslation {
    pub translations: Vec<TranslatedSegment>,
    pub detected_lang: Option<String>,
}

/// Lightweight in-memory translation cache with deterministic clock-based eviction.
/// Allocates 0 entries until the user actually translates a page.
#[derive(Debug, Default)]
pub struct TranslationCache {
    clock: u64,
    entries: HashMap<(String, String), (String, u64)>,
}

impl TranslationCache {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn clear(&mut self) {
        self.entries.clear();
        self.entries.shrink_to_fit();
        self.clock = 0;
    }

    pub fn len(&self) -> usize {
        self.entries.len()
    }

    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    pub fn get(&mut self, target_lang: &str, norm_text: &str) -> Option<String> {
        let key = (target_lang.to_string(), norm_text.to_string());
        if let Some((val, last_used)) = self.entries.get_mut(&key) {
            self.clock = self.clock.wrapping_add(1);
            *last_used = self.clock;
            return Some(val.clone());
        }
        None
    }

    pub fn put(&mut self, target_lang: &str, norm_text: &str, translated: &str) {
        if norm_text.is_empty() || translated.is_empty() {
            return;
        }
        if self.entries.len() >= MAX_CACHE_ENTRIES {
            let mut ages: Vec<u64> = self.entries.values().map(|(_, ts)| *ts).collect();
            ages.sort_unstable();
            let cutoff = ages[ages.len() / 4];
            self.entries.retain(|_, (_, ts)| *ts > cutoff);
        }
        self.clock = self.clock.wrapping_add(1);
        self.entries.insert(
            (target_lang.to_string(), norm_text.to_string()),
            (translated.to_string(), self.clock),
        );
    }
}

/// Splits leading/trailing ASCII/Unicode whitespace so inline nodes keep exact spacing.
fn split_whitespace(raw: &str) -> (&str, &str, &str) {
    let trimmed_start = raw.trim_start();
    let lead_len = raw.len() - trimmed_start.len();
    let core = trimmed_start.trim_end();
    let trail_start = lead_len + core.len();
    (&raw[..lead_len], core, &raw[trail_start..])
}

/// Collapse internal newlines/tabs/runs of whitespace into single spaces while preserving inline tags.
fn normalize_inner(core: &str) -> String {
    let mut out = String::with_capacity(core.len());
    let mut prev_ws = false;
    for ch in core.chars().take(MAX_SEGMENT_CHARS) {
        if ch.is_whitespace() {
            if !prev_ws {
                out.push(' ');
                prev_ws = true;
            }
        } else {
            out.push(ch);
            prev_ws = false;
        }
    }
    out
}

/// Strips our controlled `<i id="N">`, `</i>`, `<x id="N"></x>` markup tags to inspect raw text.
fn strip_inline_tags(markup: &str) -> String {
    let mut out = String::with_capacity(markup.len());
    let bytes = markup.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'<' {
            let rest = &markup[i..];
            if rest.starts_with("<i ")
                || rest.starts_with("</i>")
                || rest.starts_with("<x ")
                || rest.starts_with("</x>")
            {
                if let Some(close) = rest.find('>') {
                    out.push(' ');
                    i += close + 1;
                    continue;
                }
            }
        }
        let ch = markup[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
enum ScriptBucket {
    Latin,
    Cyrillic,
    Arabic,
    Cjk,
    Hangul,
    Devanagari,
    Greek,
    Hebrew,
    Thai,
    Other,
}

fn char_script(ch: char) -> Option<ScriptBucket> {
    if !ch.is_alphabetic() {
        return None;
    }
    let cp = ch as u32;
    let bucket = match cp {
        0x0041..=0x024F | 0x1E00..=0x1EFF => ScriptBucket::Latin,
        0x0400..=0x052F => ScriptBucket::Cyrillic,
        0x0600..=0x06FF | 0x0750..=0x077F | 0x08A0..=0x08FF => ScriptBucket::Arabic,
        0x3040..=0x30FF | 0x3400..=0x4DBF | 0x4E00..=0x9FFF | 0xF900..=0xFAFF => ScriptBucket::Cjk,
        0x1100..=0x11FF | 0x3130..=0x318F | 0xAC00..=0xD7AF => ScriptBucket::Hangul,
        0x0900..=0x097F => ScriptBucket::Devanagari,
        0x0370..=0x03FF => ScriptBucket::Greek,
        0x0590..=0x05FF => ScriptBucket::Hebrew,
        0x0E00..=0x0E7F => ScriptBucket::Thai,
        _ => ScriptBucket::Other,
    };
    Some(bucket)
}

#[derive(Default)]
struct ScriptStats {
    total_letters: usize,
    latin: usize,
    cyrillic: usize,
    arabic: usize,
    cjk: usize,
    kana: usize,
    hangul: usize,
    devanagari: usize,
    greek: usize,
    hebrew: usize,
    thai: usize,
    other: usize,
    has_uk_be_only_cyr: bool,
    has_ru_only_cyr: bool,
}

impl ScriptStats {
    fn analyze(plain: &str) -> Self {
        let mut s = Self::default();
        for ch in plain.chars() {
            let Some(bucket) = char_script(ch) else {
                continue;
            };
            s.total_letters += 1;
            match bucket {
                ScriptBucket::Latin => s.latin += 1,
                ScriptBucket::Cyrillic => {
                    s.cyrillic += 1;
                    if matches!(ch, 'і' | 'І' | 'ї' | 'Ї' | 'є' | 'Є' | 'ґ' | 'Ґ' | 'ў' | 'Ў') {
                        s.has_uk_be_only_cyr = true;
                    }
                    if matches!(ch, 'ы' | 'Ы' | 'э' | 'Э' | 'ъ' | 'Ъ' | 'ё' | 'Ё') {
                        s.has_ru_only_cyr = true;
                    }
                }
                ScriptBucket::Arabic => s.arabic += 1,
                ScriptBucket::Cjk => {
                    s.cjk += 1;
                    let cp = ch as u32;
                    if (0x3040..=0x30FF).contains(&cp) {
                        s.kana += 1;
                    }
                }
                ScriptBucket::Hangul => s.hangul += 1,
                ScriptBucket::Devanagari => s.devanagari += 1,
                ScriptBucket::Greek => s.greek += 1,
                ScriptBucket::Hebrew => s.hebrew += 1,
                ScriptBucket::Thai => s.thai += 1,
                ScriptBucket::Other => s.other += 1,
            }
        }
        s
    }

    fn dominant(&self) -> ScriptBucket {
        let counts = [
            (ScriptBucket::Latin, self.latin),
            (ScriptBucket::Cyrillic, self.cyrillic),
            (ScriptBucket::Arabic, self.arabic),
            (ScriptBucket::Cjk, self.cjk),
            (ScriptBucket::Hangul, self.hangul),
            (ScriptBucket::Devanagari, self.devanagari),
            (ScriptBucket::Greek, self.greek),
            (ScriptBucket::Hebrew, self.hebrew),
            (ScriptBucket::Thai, self.thai),
            (ScriptBucket::Other, self.other),
        ];
        counts
            .into_iter()
            .max_by_key(|(_, c)| *c)
            .map(|(b, _)| b)
            .unwrap_or(ScriptBucket::Other)
    }

    /// Returns true ONLY when the text is unambiguously already in `target_lang`,
    /// so we skip redundant requests AND prevent native text from poisoning `sl=auto`.
    fn is_already_target(&self, target_lang: &str) -> bool {
        if self.total_letters == 0 {
            return true;
        }
        let non_target_ratio = |target_count: usize| -> bool {
            // Allow tiny embedded brand names/acronyms (e.g. "PDF", "Wi-Fi", "Rust") < 18%
            target_count > 0 && target_count * 100 >= self.total_letters * 82
        };
        match target_lang {
            "ru" => {
                non_target_ratio(self.cyrillic) && !self.has_uk_be_only_cyr
            }
            "uk" => {
                non_target_ratio(self.cyrillic) && self.has_uk_be_only_cyr && !self.has_ru_only_cyr
            }
            "ja" => self.kana > 0 && non_target_ratio(self.cjk),
            "ko" => non_target_ratio(self.hangul),
            "ar" => non_target_ratio(self.arabic),
            "hi" => non_target_ratio(self.devanagari),
            "zh-CN" | "zh-TW" => self.kana == 0 && non_target_ratio(self.cjk),
            _ => false,
        }
    }
}

/// Returns false for pure numbers, punctuation, bare URLs/emails, or empty text.
fn is_translatable(plain: &str, stats: &ScriptStats) -> bool {
    let trimmed = plain.trim();
    if trimmed.is_empty() || stats.total_letters == 0 {
        return false;
    }
    if !trimmed.contains(' ')
        && (trimmed.starts_with("http://")
            || trimmed.starts_with("https://")
            || trimmed.starts_with("www.")
            || trimmed.contains('@'))
    {
        return false;
    }
    true
}

/// Builds a Google GTX POST URL + `application/x-www-form-urlencoded` body
/// wrapping each block in an explicit `<div id="K">...</div>` frame.
fn build_gtx_post(target_lang: &str, items: &[PendingBatchItem]) -> (String, String) {
    let mut payload = String::new();
    for (idx, item) in items.iter().enumerate() {
        if idx > 0 {
            payload.push('\n');
        }
        payload.push_str("<div id=\"");
        payload.push_str(&idx.to_string());
        payload.push_str("\">");
        payload.push_str(&item.norm_text);
        payload.push_str("</div>");
    }
    let encoded: String = url::form_urlencoded::byte_serialize(payload.as_bytes()).collect();
    let url = format!(
        "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl={target_lang}&dt=t"
    );
    let body = format!("q={encoded}");
    (url, body)
}

/// Plans translation for extracted DOM blocks:
/// - Immediately resolves cache hits
/// - Skips pure symbols/URLs and text already in the target script
/// - Deduplicates identical misses across the page
/// - Groups misses by dominant Unicode script so mixed-language pages never poison `sl=auto`
/// - Packs each script bucket into structured `<div id="K">...</div>` POST batches
pub fn plan_translation(
    cache: &mut TranslationCache,
    target_lang_raw: &str,
    segments: &[TranslateSegment],
) -> TranslationPlan {
    let target_lang = normalize_target_lang(target_lang_raw);
    let mut immediate = Vec::new();
    let mut cache_hits = 0usize;
    let mut skipped = 0usize;

    let mut bucket_order: Vec<ScriptBucket> = Vec::new();
    let mut bucket_keys: HashMap<ScriptBucket, Vec<String>> = HashMap::new();
    let mut miss_map: HashMap<String, PendingBatchItem> = HashMap::new();

    for seg in segments {
        let (lead, core, trail) = split_whitespace(&seg.text);
        let plain = strip_inline_tags(core);
        let stats = ScriptStats::analyze(&plain);
        if !is_translatable(&plain, &stats) || stats.is_already_target(&target_lang) {
            skipped += 1;
            continue;
        }
        let norm = normalize_inner(core);
        if let Some(hit) = cache.get(&target_lang, &norm) {
            cache_hits += 1;
            immediate.push(TranslatedSegment {
                id: seg.id,
                text: format!("{lead}{hit}{trail}"),
            });
            continue;
        }
        if let Some(existing) = miss_map.get_mut(&norm) {
            existing.ids.push(seg.id);
            existing.lead_ws.push(lead.to_string());
            existing.trail_ws.push(trail.to_string());
        } else {
            let bucket = stats.dominant();
            if !bucket_keys.contains_key(&bucket) {
                bucket_order.push(bucket);
            }
            bucket_keys.entry(bucket).or_default().push(norm.clone());
            miss_map.insert(
                norm.clone(),
                PendingBatchItem {
                    ids: vec![seg.id],
                    norm_text: norm,
                    lead_ws: vec![lead.to_string()],
                    trail_ws: vec![trail.to_string()],
                },
            );
        }
    }

    let mut batches = Vec::new();
    for bucket in bucket_order {
        let Some(keys) = bucket_keys.remove(&bucket) else {
            continue;
        };
        let mut cur_items: Vec<PendingBatchItem> = Vec::new();
        let mut cur_chars = 0usize;

        for key in keys {
            let Some(item) = miss_map.remove(&key) else {
                continue;
            };
            // Account for `<div id="NN">...</div>\n` overhead (~22 chars)
            let add_len = item.norm_text.chars().count() + 24;
            if !cur_items.is_empty()
                && (cur_chars + add_len > MAX_BATCH_CHARS || cur_items.len() >= MAX_BATCH_SEGMENTS)
            {
                let (url, body) = build_gtx_post(&target_lang, &cur_items);
                batches.push(TranslationBatchRequest {
                    url,
                    body,
                    target_lang: target_lang.clone(),
                    items: std::mem::take(&mut cur_items),
                });
                cur_chars = 0;
            }
            cur_chars += add_len;
            cur_items.push(item);
        }
        if !cur_items.is_empty() {
            let (url, body) = build_gtx_post(&target_lang, &cur_items);
            batches.push(TranslationBatchRequest {
                url,
                body,
                target_lang: target_lang.clone(),
                items: cur_items,
            });
        }
    }

    TranslationPlan {
        target_lang,
        immediate,
        batches,
        cache_hits,
        skipped,
    }
}

/// Extracts `(index, inner_html)` pairs from `<div id="K">...</div>` framed GTX output.
/// Tolerates whitespace/case/quote variations from the translation API.
fn extract_framed_blocks(full_translated: &str) -> HashMap<usize, String> {
    let mut out = HashMap::new();
    let lower = full_translated.to_ascii_lowercase();
    let bytes = lower.as_bytes();
    let mut pos = 0usize;

    while pos < bytes.len() {
        let Some(rel_start) = lower[pos..].find("<div") else {
            break;
        };
        let start = pos + rel_start;
        let after_tag = start + 4;
        if after_tag >= bytes.len() || !bytes[after_tag].is_ascii_whitespace() {
            pos = after_tag;
            continue;
        }
        let Some(rel_gt) = lower[after_tag..].find('>') else {
            break;
        };
        let open_end = after_tag + rel_gt + 1;
        let attrs = &lower[after_tag..after_tag + rel_gt];

        // Parse `id="K"` or `id='K'` or `id=K`
        let parsed_id = attrs.find("id").and_then(|id_pos| {
            let mut s = attrs[id_pos + 2..].trim_start();
            s = s.strip_prefix('=')?.trim_start();
            if let Some(rest) = s.strip_prefix('"') {
                rest.split('"').next()?.trim().parse::<usize>().ok()
            } else if let Some(rest) = s.strip_prefix('\'') {
                rest.split('\'').next()?.trim().parse::<usize>().ok()
            } else {
                let digits: String = s.chars().take_while(|c| c.is_ascii_digit()).collect();
                digits.parse::<usize>().ok()
            }
        });

        // Find closing `</div>` (or next `<div ` if GTX omitted a closing tag)
        let close_pos = lower[open_end..].find("</div>").map(|r| open_end + r);
        let next_open = lower[open_end..].find("<div ").map(|r| open_end + r);

        let (inner_end, next_pos) = match (close_pos, next_open) {
            (Some(c), Some(n)) if n < c => (n, n),
            (Some(c), _) => (c, c + 6),
            (None, Some(n)) => (n, n),
            (None, None) => (full_translated.len(), full_translated.len()),
        };

        if let Some(idx) = parsed_id {
            let inner = full_translated[open_end..inner_end].trim();
            if !inner.is_empty() {
                out.insert(idx, inner.to_string());
            }
        }
        pos = next_pos;
    }

    out
}

/// Parses a Google GTX JSON response (`[[[translated, orig, ...], ...], null, detected_lang]`),
/// maps `<div id="K">...</div>` blocks back to original DOM entries preserving whitespace,
/// and populates `cache` when `is_private == false`.
pub fn apply_gtx_response(
    cache: &mut TranslationCache,
    target_lang_raw: &str,
    items: &[PendingBatchItem],
    raw_json: &str,
    is_private: bool,
) -> Result<AppliedTranslation, String> {
    let target_lang = normalize_target_lang(target_lang_raw);
    let root: serde_json::Value =
        serde_json::from_str(raw_json).map_err(|e| format!("invalid gtx json: {e}"))?;
    let chunks = root
        .get(0)
        .and_then(|v| v.as_array())
        .ok_or_else(|| "missing translation chunks".to_string())?;

    let mut full_translated = String::new();
    for chunk in chunks {
        if let Some(piece) = chunk.get(0).and_then(|v| v.as_str()) {
            full_translated.push_str(piece);
        }
    }

    let detected_lang = root
        .get(2)
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string);

    let framed = extract_framed_blocks(&full_translated);
    let mut translations = Vec::new();

    if !framed.is_empty() {
        for (idx, item) in items.iter().enumerate() {
            let Some(tr) = framed.get(&idx) else {
                continue;
            };
            if !is_private {
                cache.put(&target_lang, &item.norm_text, tr);
            }
            for ((id, lead), trail) in item
                .ids
                .iter()
                .zip(item.lead_ws.iter())
                .zip(item.trail_ws.iter())
            {
                translations.push(TranslatedSegment {
                    id: *id,
                    text: format!("{lead}{tr}{trail}"),
                });
            }
        }
    } else if items.len() == 1 {
        let tr = full_translated.trim();
        if !tr.is_empty() {
            if !is_private {
                cache.put(&target_lang, &items[0].norm_text, tr);
            }
            for ((id, lead), trail) in items[0]
                .ids
                .iter()
                .zip(items[0].lead_ws.iter())
                .zip(items[0].trail_ws.iter())
            {
                translations.push(TranslatedSegment {
                    id: *id,
                    text: format!("{lead}{tr}{trail}"),
                });
            }
        }
    }

    Ok(AppliedTranslation {
        translations,
        detected_lang,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn deduplicates_preserves_inline_html_and_caches() {
        let mut cache = TranslationCache::new();
        let segs = vec![
            TranslateSegment {
                id: 1,
                text: r#"  <i id="0">Rust</i> is a mixture of <i id="1">iron oxides</i>. "#.into(),
            },
            TranslateSegment {
                id: 2,
                text: "<i id=\"0\">Rust</i> is a\nmixture of <i id=\"1\">iron oxides</i>.".into(),
            },
            TranslateSegment { id: 3, text: "12345".into() },
            TranslateSegment { id: 4, text: "https://example.org".into() },
            TranslateSegment { id: 5, text: "Уже русский текст с примером.".into() },
            TranslateSegment { id: 6, text: "Settings".into() },
        ];
        let plan = plan_translation(&mut cache, "ru", &segs);
        // 12345, URL, and already-Russian text are all skipped
        assert_eq!(plan.skipped, 3);
        assert_eq!(plan.cache_hits, 0);
        assert_eq!(plan.batches.len(), 1);
        assert_eq!(plan.batches[0].items.len(), 2);
        assert!(plan.batches[0].body.starts_with("q="));

        let gtx = r#"[ [["<div id=\"0\"><i id=\"0\">Ржавчина</i> — это смесь <i id=\"1\">оксидов железа</i>.</div>\n","orig",null,null,10],["<div id=\"1\">Настройки</div>","Settings",null,null,10]], null, "en" ]"#;
        let applied = apply_gtx_response(&mut cache, "ru", &plan.batches[0].items, gtx, false).unwrap();
        assert_eq!(applied.detected_lang.as_deref(), Some("en"));
        assert_eq!(applied.translations.len(), 3);
        assert_eq!(
            applied.translations[0],
            TranslatedSegment {
                id: 1,
                text: r#"  <i id="0">Ржавчина</i> — это смесь <i id="1">оксидов железа</i>. "#.into()
            }
        );
        assert_eq!(
            applied.translations[1],
            TranslatedSegment {
                id: 2,
                text: r#"<i id="0">Ржавчина</i> — это смесь <i id="1">оксидов железа</i>."#.into()
            }
        );
        assert_eq!(
            applied.translations[2],
            TranslatedSegment { id: 6, text: "Настройки".into() }
        );

        // Second pass hits Rust cache with 0 network batches!
        let plan2 = plan_translation(&mut cache, "ru", &segs);
        assert_eq!(plan2.cache_hits, 3);
        assert!(plan2.batches.is_empty());
        assert_eq!(plan2.immediate.len(), 3);
    }

    #[test]
    fn groups_multilingual_scripts_into_separate_batches() {
        let mut cache = TranslationCache::new();
        let segs = vec![
            TranslateSegment { id: 1, text: "Данный домен предназначен для примеров.".into() },
            TranslateSegment { id: 2, text: "This domain is for use in documentation examples.".into() },
            TranslateSegment { id: 3, text: "هذا النطاق مُخصص للاستخدام في أمثلة التوثيق.".into() },
            TranslateSegment { id: 4, text: "该域名仅用于文档示例，无需获得许可。".into() },
            TranslateSegment { id: 5, text: "Цей домен призначений для прикладів.".into() }, // Ukrainian must NOT be skipped for ru!
        ];
        let plan = plan_translation(&mut cache, "ru", &segs);
        assert_eq!(plan.skipped, 1); // Only Russian skipped
        assert_eq!(plan.batches.len(), 4); // Latin, Arabic, CJK, Cyrillic(UK)
    }

    #[test]
    fn private_mode_never_populates_cache() {
        let mut cache = TranslationCache::new();
        let segs = vec![TranslateSegment { id: 1, text: "Secret page".into() }];
        let plan = plan_translation(&mut cache, "ru", &segs);
        let gtx = r#"[ [["<div id=\"0\">Секретная страница</div>","Secret page",null,null,10]], null, "en" ]"#;
        let applied = apply_gtx_response(&mut cache, "ru", &plan.batches[0].items, gtx, true).unwrap();
        assert_eq!(applied.translations[0].text, "Секретная страница");
        assert!(cache.is_empty());
    }
}
