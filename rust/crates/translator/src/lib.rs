use serde::{Deserialize, Serialize};
use std::collections::HashMap;

/// Maximum cached `(target_lang, normalized_text)` entries kept in RAM.
/// At ~100 bytes average per entry, 4000 entries uses ~400 KB max and 0 bytes when unused.
const MAX_CACHE_ENTRIES: usize = 4000;
/// Maximum UTF-8 characters packed into a single GTX HTTP batch request.
const MAX_BATCH_CHARS: usize = 1600;
/// Maximum individual segments packed into one batch request.
const MAX_BATCH_SEGMENTS: usize = 40;
/// Maximum single segment length we send to the translator (bytes/chars guard).
const MAX_SEGMENT_CHARS: usize = 2000;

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
    // Accept standard BCP-47 short codes like "sv", "fi", "zh-TW" safely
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
            // Evict oldest 25% of entries in one pass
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

/// Splits leading/trailing ASCII/Unicode whitespace so inline DOM text nodes keep exact spacing.
fn split_whitespace(raw: &str) -> (&str, &str, &str) {
    let trimmed_start = raw.trim_start();
    let lead_len = raw.len() - trimmed_start.len();
    let core = trimmed_start.trim_end();
    let trail_start = lead_len + core.len();
    (&raw[..lead_len], core, &raw[trail_start..])
}

/// Collapse internal newlines/tabs into single spaces so line-delimited batching never splits mid-segment.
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

/// Returns false for pure numbers, punctuation, URLs, or single-symbol tokens that shouldn't be translated.
fn is_translatable(core: &str) -> bool {
    if core.is_empty() {
        return false;
    }
    let has_letter = core.chars().any(char::is_alphabetic);
    if !has_letter {
        return false;
    }
    // Skip raw URLs / email addresses
    if !core.contains(' ')
        && (core.starts_with("http://")
            || core.starts_with("https://")
            || core.starts_with("www.")
            || core.contains('@'))
    {
        return false;
    }
    true
}

/// Builds a Google GTX GET URL for a batch of newline-separated segments.
fn build_gtx_url(target_lang: &str, joined_text: &str) -> String {
    let encoded: String = url::form_urlencoded::byte_serialize(joined_text.as_bytes()).collect();
    format!(
        "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl={target_lang}&dt=t&q={encoded}"
    )
}

/// Plans translation for extracted DOM segments:
/// - Immediately resolves cache hits
/// - Deduplicates identical misses across the page
/// - Packs misses into compact HTTPS batch requests
pub fn plan_translation(
    cache: &mut TranslationCache,
    target_lang_raw: &str,
    segments: &[TranslateSegment],
) -> TranslationPlan {
    let target_lang = normalize_target_lang(target_lang_raw);
    let mut immediate = Vec::new();
    let mut cache_hits = 0usize;
    let mut skipped = 0usize;

    // Deduplicate misses while preserving exact per-node leading/trailing whitespace
    let mut miss_order: Vec<String> = Vec::new();
    let mut miss_map: HashMap<String, PendingBatchItem> = HashMap::new();

    for seg in segments {
        let (lead, core, trail) = split_whitespace(&seg.text);
        if !is_translatable(core) {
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
            miss_order.push(norm.clone());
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

    // Pack deduplicated misses into batches bounded by MAX_BATCH_CHARS and MAX_BATCH_SEGMENTS.
    // Use newline delimiter (`\n`): because every `norm_text` has internal newlines normalized
    // to spaces, GTX preserves 1-to-1 line alignment reliably.
    let mut batches = Vec::new();
    let mut cur_items: Vec<PendingBatchItem> = Vec::new();
    let mut cur_chars = 0usize;

    for key in miss_order {
        let Some(item) = miss_map.remove(&key) else {
            continue;
        };
        let add_len = item.norm_text.chars().count() + 1;
        if !cur_items.is_empty()
            && (cur_chars + add_len > MAX_BATCH_CHARS || cur_items.len() >= MAX_BATCH_SEGMENTS)
        {
            let joined = cur_items
                .iter()
                .map(|it| it.norm_text.as_str())
                .collect::<Vec<_>>()
                .join("\n");
            batches.push(TranslationBatchRequest {
                url: build_gtx_url(&target_lang, &joined),
                target_lang: target_lang.clone(),
                items: std::mem::take(&mut cur_items),
            });
            cur_chars = 0;
        }
        cur_chars += add_len;
        cur_items.push(item);
    }
    if !cur_items.is_empty() {
        let joined = cur_items
            .iter()
            .map(|it| it.norm_text.as_str())
            .collect::<Vec<_>>()
            .join("\n");
        batches.push(TranslationBatchRequest {
            url: build_gtx_url(&target_lang, &joined),
            target_lang: target_lang.clone(),
            items: cur_items,
        });
    }

    TranslationPlan {
        target_lang,
        immediate,
        batches,
        cache_hits,
        skipped,
    }
}

/// Parses a Google GTX JSON response (`[[[translated, orig, ...], ...], null, detected_lang]`),
/// maps lines back to original DOM nodes preserving leading/trailing whitespace,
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

    let mut lines: Vec<&str> = full_translated.split('\n').collect();
    // If GTX appended a stray trailing empty line, trim only excess beyond items.len()
    while lines.len() > items.len() && lines.last().is_some_and(|l| l.trim().is_empty()) {
        lines.pop();
    }

    let mut translations = Vec::new();
    if items.len() == 1 {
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
    } else if lines.len() == items.len() {
        for (item, raw_tr) in items.iter().zip(lines.iter()) {
            let tr = raw_tr.trim();
            if tr.is_empty() {
                continue;
            }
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
    } else {
        // Fallback: align by index up to min len (still resilient if GTX merged/split a line)
        for (item, raw_tr) in items.iter().zip(lines.iter()) {
            let tr = raw_tr.trim();
            if tr.is_empty() {
                continue;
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
    fn deduplicates_preserves_whitespace_and_caches() {
        let mut cache = TranslationCache::new();
        let segs = vec![
            TranslateSegment { id: 1, text: "  Hello world ".into() },
            TranslateSegment { id: 2, text: "Hello\nworld".into() },
            TranslateSegment { id: 3, text: "12345".into() },
            TranslateSegment { id: 4, text: "https://example.org".into() },
            TranslateSegment { id: 5, text: "Settings".into() },
        ];
        let plan = plan_translation(&mut cache, "ru", &segs);
        assert_eq!(plan.skipped, 2);
        assert_eq!(plan.cache_hits, 0);
        assert_eq!(plan.batches.len(), 1);
        assert_eq!(plan.batches[0].items.len(), 2); // Hello world deduped across id 1 & 2!

        let gtx = r#"[ [["Привет мир\n","Hello world\n",null,null,10],["Настройки","Settings",null,null,10]], null, "en" ]"#;
        let applied = apply_gtx_response(&mut cache, "ru", &plan.batches[0].items, gtx, false).unwrap();
        assert_eq!(applied.detected_lang.as_deref(), Some("en"));
        assert_eq!(applied.translations.len(), 3);
        assert_eq!(applied.translations[0], TranslatedSegment { id: 1, text: "  Привет мир ".into() });
        assert_eq!(applied.translations[1], TranslatedSegment { id: 2, text: "Привет мир".into() });
        assert_eq!(applied.translations[2], TranslatedSegment { id: 5, text: "Настройки".into() });

        // Second pass hits Rust cache with 0 network batches!
        let plan2 = plan_translation(&mut cache, "ru", &segs);
        assert_eq!(plan2.cache_hits, 3);
        assert!(plan2.batches.is_empty());
        assert_eq!(plan2.immediate.len(), 3);
    }

    #[test]
    fn private_mode_never_populates_cache() {
        let mut cache = TranslationCache::new();
        let segs = vec![TranslateSegment { id: 1, text: "Secret page".into() }];
        let plan = plan_translation(&mut cache, "ru", &segs);
        let gtx = r#"[ [["Секретная страница","Secret page",null,null,10]], null, "en" ]"#;
        let applied = apply_gtx_response(&mut cache, "ru", &plan.batches[0].items, gtx, true).unwrap();
        assert_eq!(applied.translations[0].text, "Секретная страница");
        assert!(cache.is_empty());
    }
}
