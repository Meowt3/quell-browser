use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::sync::OnceLock;
use url::Url;

const DEFAULT_RULES: &str = include_str!("default_rules.txt");
const MAX_EXPORT_DOMAINS: usize = 12_000;
const MAX_EXPORT_TP_DOMAINS: usize = 4_000;
const MAX_EXPORT_POPUP_DOMAINS: usize = 4_000;
const MAX_EXPORT_ALLOW_DOMAINS: usize = 1_000;
const MAX_EXPORT_PATTERNS: usize = 200;
const MAX_EXPORT_HOST_PATH: usize = 800;
const MAX_EXPORT_COSMETIC: usize = 600;
const MAX_EXPORT_DOMAIN_COSMETIC: usize = 1_500;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct MatchOutcome {
    pub blocked: bool,
    pub rule: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ShieldExport {
    pub enabled: bool,
    pub domains: Vec<String>,
    pub third_party_domains: Vec<String>,
    #[serde(default)]
    pub popup_domains: Vec<String>,
    pub allow_domains: Vec<String>,
    pub url_patterns: Vec<String>,
    pub host_path_rules: Vec<String>,
    pub cosmetic_css: String,
    pub domain_cosmetic: BTreeMap<String, String>,
    pub whitelist: Vec<String>,
    #[serde(default)]
    pub private_whitelist: Vec<String>,
}

/// Ultra-fast, low-RAM (< 4 MB) uBlock/AdGuard/EasyList/RuAdList engine.
/// Supports domain, third-party, popup/document/all redirect blocking, host+path rules,
/// and CSS / native `:has()` cosmetic collapsing (< 0.01 ms/URL).
pub struct AdblockEngine {
    domains: HashSet<String>,
    third_party_domains: HashSet<String>,
    popup_domains: HashSet<String>,
    allow_domains: HashSet<String>,
    url_patterns: Vec<String>,
    host_path_rules: Vec<(String, String, bool)>,
    host_path_index: HashMap<String, Vec<(String, bool)>>,
    cosmetic_selectors: Vec<String>,
    domain_cosmetic: HashMap<String, Vec<String>>,
}

impl Default for AdblockEngine {
    fn default() -> Self {
        Self::new_default()
    }
}

impl AdblockEngine {
    pub fn new_default() -> Self {
        Self::from_filter_lists(&[DEFAULT_RULES])
    }

    /// Merges the built-in default rule set with downloaded subscription filter lists
    /// (e.g. Peter Lowe adservers, AdGuard Russian, EasyPrivacy).
    pub fn from_default_and_extra(extra_lists: &[&str]) -> Self {
        let mut combined = Vec::with_capacity(1 + extra_lists.len());
        combined.push(DEFAULT_RULES);
        combined.extend_from_slice(extra_lists);
        Self::from_filter_lists(&combined)
    }

    pub fn from_filter_lists(lists: &[&str]) -> Self {
        let mut domains = HashSet::new();
        let mut third_party_domains = HashSet::new();
        let mut popup_domains = HashSet::new();
        let mut allow_domains = HashSet::new();
        let mut url_patterns = Vec::new();
        let mut host_path_rules: Vec<(String, String, bool)> = Vec::new();
        let mut cosmetic_selectors = Vec::new();
        let mut domain_cosmetic: std::collections::HashMap<String, Vec<String>> =
            std::collections::HashMap::new();

        for text in lists {
            for raw_line in text.lines() {
                let line = raw_line.trim();
                if line.is_empty()
                    || line.starts_with('!')
                    || line.starts_with('[')
                    || line.contains("#@#")
                    || line.contains("#$#")
                    || line.contains("#%#")
                {
                    continue;
                }
                // Cosmetic hiding rule: `##selector`, `domain##selector`, or AdGuard `#?#`
                // (Accept `#?#` ONLY when selector is standard native CSS like `:has(...)`,
                // rejecting procedural non-CSS pseudo-classes via `is_safe_css_selector`.)
                let cosmetic_split = line.split_once("##").or_else(|| line.split_once("#?#"));
                if let Some((host_part, sel_part)) = cosmetic_split {
                    let s = sel_part.trim();
                    if !is_safe_css_selector(s) {
                        continue;
                    }
                    let hp = host_part.trim();
                    if hp.is_empty() {
                        cosmetic_selectors.push(s.to_string());
                    } else if !hp.starts_with("@@") && !hp.contains('#') && !hp.contains(' ') {
                        for d in hp.split(',') {
                            let dom = d
                                .trim()
                                .trim_start_matches("www.")
                                .trim_end_matches('.')
                                .to_ascii_lowercase();
                            if dom.contains('.') && !dom.starts_with('~') && !dom.contains('*') {
                                domain_cosmetic
                                    .entry(dom)
                                    .or_default()
                                    .push(s.to_string());
                            }
                        }
                    }
                    continue;
                }
                // Exception domain rule: @@||domain^ (ONLY bare domain exception rules — never path/wildcard scoped!)
                if let Some(rest) = line.strip_prefix("@@||") {
                    let body = match rest.split_once('$') {
                        Some((b, opts)) => {
                            let o = opts.trim().to_ascii_lowercase();
                            if !o.is_empty() && o != "document" && o != "doc" && o != "important" {
                                continue;
                            }
                            b
                        }
                        None => rest,
                    };
                    if body.contains('/') || body.contains('*') {
                        continue;
                    }
                    if let Some(domain) = parse_abp_domain(body) {
                        allow_domains.insert(domain);
                    }
                    continue;
                }
                // Blocking rule: ||domain^, ||domain^$third-party, ||domain^$popup/$document/$all, or anchored ||host/path
                if let Some(rest) = line.strip_prefix("||") {
                    let (body, mods) = match rest.split_once('$') {
                        Some((b, opts)) => match parse_rule_modifiers(opts) {
                            Some(m) => (b, m),
                            None => continue,
                        },
                        None => (rest, RuleMods::default()),
                    };
                    if let Some(slash_idx) = body.find('/') {
                        if mods.popup_only {
                            continue;
                        }
                        let sep_idx = body.find('^').unwrap_or(body.len());
                        if slash_idx < sep_idx {
                            let host_part = body[..slash_idx]
                                .trim()
                                .trim_start_matches('.')
                                .trim_end_matches('.')
                                .to_ascii_lowercase();
                            let path_part = body[slash_idx..sep_idx]
                                .trim()
                                .trim_end_matches('^')
                                .to_ascii_lowercase();
                            if host_part.contains('.')
                                && !host_part.contains('*')
                                && !path_part.is_empty()
                                && !path_part.contains('*')
                            {
                                host_path_rules.push((host_part, path_part, mods.third_party));
                            }
                        }
                        continue;
                    }
                    if let Some(domain) = parse_abp_domain(body) {
                        if mods.is_popup {
                            popup_domains.insert(domain.clone());
                        }
                        if !mods.popup_only {
                            if mods.third_party {
                                third_party_domains.insert(domain);
                            } else {
                                domains.insert(domain);
                            }
                        }
                    }
                    continue;
                }
                // URL path/token pattern (reject regex filters like /^https?:\/\/.../)
                if line.starts_with('/') && line.len() >= 5 && is_safe_path_token(line) {
                    url_patterns.push(line.to_ascii_lowercase());
                }
            }
        }

        let mut host_path_index: HashMap<String, Vec<(String, bool)>> = HashMap::new();
        for (host, path, tp) in &host_path_rules {
            host_path_index
                .entry(host.clone())
                .or_default()
                .push((path.clone(), *tp));
        }

        Self {
            domains,
            third_party_domains,
            popup_domains,
            allow_domains,
            url_patterns,
            host_path_rules,
            host_path_index,
            cosmetic_selectors,
            domain_cosmetic,
        }
    }

    pub fn rule_count(&self) -> usize {
        let domain_cosmetic_count: usize = self.domain_cosmetic.values().map(Vec::len).sum();
        self.domains.len()
            + self.third_party_domains.len()
            + self.popup_domains.len()
            + self.url_patterns.len()
            + self.host_path_rules.len()
            + self.cosmetic_selectors.len()
            + domain_cosmetic_count
    }

    /// Checks whether `request_url` loaded from `page_url` should be blocked.
    pub fn check(
        &self,
        request_url: &str,
        page_url: Option<&str>,
        whitelisted_sites: &HashSet<String>,
    ) -> MatchOutcome {
        let Ok(req) = Url::parse(request_url) else {
            return MatchOutcome {
                blocked: false,
                rule: None,
            };
        };
        if !matches!(req.scheme(), "http" | "https") {
            return MatchOutcome {
                blocked: false,
                rule: None,
            };
        }
        let Some(req_host) = req
            .host_str()
            .map(|h| h.trim_end_matches('.').to_ascii_lowercase())
        else {
            return MatchOutcome {
                blocked: false,
                rule: None,
            };
        };

        let page_host = page_url
            .and_then(|p| Url::parse(p).ok())
            .and_then(|u| u.host_str().map(|h| h.trim_end_matches('.').to_ascii_lowercase()));

        // Per-site user whitelist
        if let Some(ref ph) = page_host {
            if host_in_set(ph, whitelisted_sites) {
                return MatchOutcome {
                    blocked: false,
                    rule: None,
                };
            }
        }

        // Exception rules take priority
        if host_in_set(&req_host, &self.allow_domains) {
            return MatchOutcome {
                blocked: false,
                rule: None,
            };
        }

        // Always-block domains
        if let Some(matched) = find_matching_domain(&req_host, &self.domains) {
            return MatchOutcome {
                blocked: true,
                rule: Some(format!("||{matched}^")),
            };
        }

        // Third-party-only domains
        let is_third_party = match page_host.as_deref() {
            Some(ph) => !same_site(&req_host, ph),
            None => false,
        };
        if is_third_party {
            if let Some(matched) = find_matching_domain(&req_host, &self.third_party_domains) {
                return MatchOutcome {
                    blocked: true,
                    rule: Some(format!("||{matched}^$third-party")),
                };
            }
        }

        // Anchored ||host/path rules (prevents query-string and domain-suffix false positives)
        let req_path_and_query = match req.query() {
            Some(q) => format!("{}?{q}", req.path()).to_ascii_lowercase(),
            None => req.path().to_ascii_lowercase(),
        };
        let mut cur_host = req_host.as_str();
        loop {
            if let Some(rules) = self.host_path_index.get(cur_host) {
                for (path, tp_only) in rules {
                    if *tp_only && !is_third_party {
                        continue;
                    }
                    if req_path_and_query.starts_with(path.as_str()) {
                        return MatchOutcome {
                            blocked: true,
                            rule: Some(format!("||{cur_host}{path}")),
                        };
                    }
                }
            }
            match cur_host.split_once('.') {
                Some((_, rest)) => cur_host = rest,
                None => break,
            }
        }

        // High-confidence URL path tokens (match against pathname, not query string)
        let lower_path = req.path().to_ascii_lowercase();
        for pat in &self.url_patterns {
            if lower_path.contains(pat.as_str()) {
                return MatchOutcome {
                    blocked: true,
                    rule: Some(pat.clone()),
                };
            }
        }

        MatchOutcome {
            blocked: false,
            rule: None,
        }
    }

    /// Checks whether a top-level navigation (redirect or popup/popunder) triggered by `trigger_url`
    /// should be blocked. Direct user omnibox/bookmark navigation (`trigger_url == None`) is NEVER blocked.
    pub fn check_navigation(
        &self,
        request_url: &str,
        trigger_url: Option<&str>,
        is_popup: bool,
        whitelisted_sites: &HashSet<String>,
    ) -> MatchOutcome {
        let Some(trigger) = trigger_url.filter(|t| !t.trim().is_empty()) else {
            return MatchOutcome {
                blocked: false,
                rule: None,
            };
        };
        let Ok(req) = Url::parse(request_url) else {
            return MatchOutcome {
                blocked: false,
                rule: None,
            };
        };
        if !matches!(req.scheme(), "http" | "https") {
            return MatchOutcome {
                blocked: false,
                rule: None,
            };
        }
        let Some(req_host) = req
            .host_str()
            .map(|h| h.trim_end_matches('.').to_ascii_lowercase())
        else {
            return MatchOutcome {
                blocked: false,
                rule: None,
            };
        };
        let trigger_host = Url::parse(trigger)
            .ok()
            .and_then(|u| u.host_str().map(|h| h.trim_end_matches('.').to_ascii_lowercase()));

        if let Some(ref th) = trigger_host {
            if host_in_set(th, whitelisted_sites) {
                return MatchOutcome {
                    blocked: false,
                    rule: None,
                };
            }
        }
        if host_in_set(&req_host, &self.allow_domains) {
            return MatchOutcome {
                blocked: false,
                rule: None,
            };
        }
        let is_cross_site = match trigger_host.as_deref() {
            Some(th) => !same_site(&req_host, th),
            None => true,
        };
        if !is_cross_site && !is_popup {
            return MatchOutcome {
                blocked: false,
                rule: None,
            };
        }
        if let Some(matched) = find_matching_domain(&req_host, &self.popup_domains) {
            return MatchOutcome {
                blocked: true,
                rule: Some(format!("||{matched}^$popup")),
            };
        }
        if is_cross_site {
            if let Some(matched) = find_matching_domain(&req_host, &self.domains) {
                return MatchOutcome {
                    blocked: true,
                    rule: Some(format!("||{matched}^")),
                };
            }
            if let Some(matched) = find_matching_domain(&req_host, &self.third_party_domains) {
                return MatchOutcome {
                    blocked: true,
                    rule: Some(format!("||{matched}^$third-party")),
                };
            }
        }
        if is_popup && is_cross_site {
            let lower_path = req.path().to_ascii_lowercase();
            let lower_query = req.query().unwrap_or("").to_ascii_lowercase();
            for pat in &self.url_patterns {
                if lower_path.contains(pat.as_str()) {
                    return MatchOutcome {
                        blocked: true,
                        rule: Some(pat.clone()),
                    };
                }
            }
            if is_popunder_rotator_signature(&lower_path, &lower_query) {
                return MatchOutcome {
                    blocked: true,
                    rule: Some("heuristic:popunder-rotator".to_string()),
                };
            }
        }
        MatchOutcome {
            blocked: false,
            rule: None,
        }
    }

    pub fn cosmetic_css(&self) -> String {
        format_cosmetic_rules(&self.cosmetic_selectors)
    }

    pub fn export_for_extension(
        &self,
        enabled: bool,
        whitelisted_sites: &HashSet<String>,
    ) -> ShieldExport {
        let mut domains: Vec<String> = self.domains.iter().cloned().collect();
        domains.sort();
        let mut third_party_domains: Vec<String> =
            self.third_party_domains.iter().cloned().collect();
        third_party_domains.sort();
        let mut popup_domains: Vec<String> = self.popup_domains.iter().cloned().collect();
        popup_domains.sort();
        let mut allow_domains: Vec<String> = self.allow_domains.iter().cloned().collect();
        allow_domains.sort();
        let mut whitelist: Vec<String> = whitelisted_sites.iter().cloned().collect();
        whitelist.sort();

        // Always keep built-in default rules intact first when capping subscription exports
        static DEFAULT_ENGINE: OnceLock<AdblockEngine> = OnceLock::new();
        let base = if domains.len() > MAX_EXPORT_DOMAINS
            || third_party_domains.len() > MAX_EXPORT_TP_DOMAINS
            || popup_domains.len() > MAX_EXPORT_POPUP_DOMAINS
            || allow_domains.len() > MAX_EXPORT_ALLOW_DOMAINS
            || self.url_patterns.len() > MAX_EXPORT_PATTERNS
            || self.host_path_rules.len() > MAX_EXPORT_HOST_PATH
            || self.cosmetic_selectors.len() > MAX_EXPORT_COSMETIC
            || self.domain_cosmetic.len() > MAX_EXPORT_DOMAIN_COSMETIC
        {
            Some(DEFAULT_ENGINE.get_or_init(Self::new_default))
        } else {
            None
        };

        if let Some(b) = base {
            domains = cap_preserving_base(domains, &b.domains, MAX_EXPORT_DOMAINS);
            third_party_domains =
                cap_preserving_base(third_party_domains, &b.third_party_domains, MAX_EXPORT_TP_DOMAINS);
            popup_domains =
                cap_preserving_base(popup_domains, &b.popup_domains, MAX_EXPORT_POPUP_DOMAINS);
            allow_domains =
                cap_preserving_base(allow_domains, &b.allow_domains, MAX_EXPORT_ALLOW_DOMAINS);
        }

        let mut domain_cosmetic: BTreeMap<String, String> = BTreeMap::new();
        if let Some(b) = base {
            let mut keys: Vec<&String> = b.domain_cosmetic.keys().collect();
            keys.sort();
            for k in keys {
                if let Some(sels) = self.domain_cosmetic.get(k).filter(|s| !s.is_empty()) {
                    domain_cosmetic.insert(k.clone(), format_cosmetic_rules(sels));
                }
            }
        }
        let mut all_dcos_keys: Vec<&String> = self.domain_cosmetic.keys().collect();
        all_dcos_keys.sort();
        for k in all_dcos_keys {
            if domain_cosmetic.len() >= MAX_EXPORT_DOMAIN_COSMETIC {
                break;
            }
            if domain_cosmetic.contains_key(k) {
                continue;
            }
            if let Some(sels) = self.domain_cosmetic.get(k).filter(|s| !s.is_empty()) {
                domain_cosmetic.insert(k.clone(), format_cosmetic_rules(sels));
            }
        }

        let mut host_path_rules: Vec<String> = self
            .host_path_rules
            .iter()
            .map(|(h, p, tp)| {
                if *tp {
                    format!("tp|{h}{p}")
                } else {
                    format!("{h}{p}")
                }
            })
            .collect();
        host_path_rules.truncate(MAX_EXPORT_HOST_PATH);

        let mut url_patterns = self.url_patterns.clone();
        url_patterns.truncate(MAX_EXPORT_PATTERNS);

        let cosmetic_css = if self.cosmetic_selectors.len() > MAX_EXPORT_COSMETIC {
            format_cosmetic_rules(&self.cosmetic_selectors[..MAX_EXPORT_COSMETIC])
        } else {
            self.cosmetic_css()
        };

        ShieldExport {
            enabled,
            domains,
            third_party_domains,
            popup_domains,
            allow_domains,
            url_patterns,
            host_path_rules,
            cosmetic_css,
            domain_cosmetic,
            whitelist,
            private_whitelist: Vec::new(),
        }
    }
}

fn cap_preserving_base(
    sorted_all: Vec<String>,
    base_set: &HashSet<String>,
    cap: usize,
) -> Vec<String> {
    if sorted_all.len() <= cap {
        return sorted_all;
    }
    let mut out: Vec<String> = base_set.iter().cloned().collect();
    out.sort();
    for item in sorted_all {
        if out.len() >= cap {
            break;
        }
        if !base_set.contains(&item) {
            out.push(item);
        }
    }
    out
}

#[derive(Debug, Default, Clone, Copy)]
struct RuleMods {
    third_party: bool,
    is_popup: bool,
    popup_only: bool,
}

fn parse_rule_modifiers(opts: &str) -> Option<RuleMods> {
    let clean = opts.trim().to_ascii_lowercase();
    if clean.is_empty() {
        return Some(RuleMods::default());
    }
    let mut mods = RuleMods::default();
    let mut saw_all = false;
    let mut saw_popup_or_doc = false;
    let mut saw_other_type = false;

    for raw_tok in clean.split(',') {
        let tok = raw_tok.trim();
        if tok.is_empty() {
            continue;
        }
        match tok {
            "third-party" | "3p" => mods.third_party = true,
            "important" | "match-case" => {}
            "all" => {
                saw_all = true;
                mods.is_popup = true;
            }
            "popup" | "document" | "doc" => {
                saw_popup_or_doc = true;
                mods.is_popup = true;
            }
            // Reject domain-scoped, negated, badfilter, CSP, redirect, or narrow single-type rules
            // so we never turn narrow site-specific rules into global domain blocks.
            _ => {
                saw_other_type = true;
                break;
            }
        }
    }
    if saw_other_type {
        return None;
    }
    if saw_popup_or_doc && !saw_all {
        mods.popup_only = true;
    }
    Some(mods)
}

fn is_popunder_rotator_signature(lower_path: &str, lower_query: &str) -> bool {
    const PATH_SIGS: &[&str] = &[
        "/splash.php",
        "/popunder",
        "/afu.php",
        "/in/multitag",
        "/d/d.php",
        "/rtb/",
        "/p/pop",
        "/pop.php",
        "/click.php",
        "/go/pop",
    ];
    if PATH_SIGS.iter().any(|s| lower_path.contains(s)) {
        return true;
    }
    const QUERY_SIGS: &[&str] = &[
        "idzone=",
        "zoneid=",
        "zone_id=",
        "clickid=",
        "subid=",
        "banner_id=",
        "aff_id=",
        "partner_id=",
        "popunder=",
    ];
    QUERY_SIGS.iter().any(|q| lower_query.contains(q))
}

fn is_safe_path_token(line: &str) -> bool {
    if line.starts_with("/^") || line.contains('$') {
        return false;
    }
    line.bytes().all(|b| {
        b.is_ascii_alphanumeric()
            || matches!(b, b'/' | b'.' | b'-' | b'_' | b'?' | b'=' | b'&' | b'%' | b':')
    })
}

fn format_cosmetic_rules(selectors: &[String]) -> String {
    if selectors.is_empty() {
        return String::new();
    }
    // Emit one isolated rule per selector so a single unsupported selector can never invalidate others.
    let mut out = String::new();
    for sel in selectors {
        out.push_str(sel);
        out.push_str("{display:none!important;visibility:hidden!important;}");
    }
    out
}

fn is_safe_css_selector(sel: &str) -> bool {
    let trimmed = sel.trim();
    if trimmed.is_empty() || trimmed.len() > 260 {
        return false;
    }
    if trimmed.starts_with('^')
        || trimmed.starts_with('>')
        || trimmed.starts_with(',')
        || trimmed.ends_with(',')
        || trimmed.contains(",,")
    {
        return false;
    }
    let lower = trimmed.to_ascii_lowercase();
    let bad = [
        "{",
        "}",
        ":has-text(",
        ":style(",
        ":upward(",
        ":matches-css(",
        ":matches-css-before(",
        ":matches-css-after(",
        ":matches-path(",
        ":matches-attr(",
        ":matches-property(",
        ":min-text-length(",
        ":watch-attr(",
        ":others(",
        ":if(",
        ":if-not(",
        ":remove(",
        ":remove-attr(",
        ":nth-ancestor(",
        ":xpath(",
        ":-abp-",
        "[-abp-",
        "[-ext-",
        "+js(",
        "contains(",
        "##",
        "/*",
        "*/",
        ";",
        "\\",
    ];
    if bad.iter().any(|tok| lower.contains(tok)) {
        return false;
    }
    // Ensure balanced (), [] and quotes so malformed selectors never corrupt a ruleset.
    let mut parens = 0i32;
    let mut brackets = 0i32;
    let mut in_quote: Option<u8> = None;
    for b in sel.bytes() {
        if let Some(q) = in_quote {
            if b == q {
                in_quote = None;
            }
            continue;
        }
        match b {
            b'\'' | b'"' => in_quote = Some(b),
            b'(' => parens += 1,
            b')' => {
                parens -= 1;
                if parens < 0 {
                    return false;
                }
            }
            b'[' => brackets += 1,
            b']' => {
                brackets -= 1;
                if brackets < 0 {
                    return false;
                }
            }
            _ => {}
        }
    }
    in_quote.is_none() && parens == 0 && brackets == 0
}

fn parse_abp_domain(rest: &str) -> Option<String> {
    let end = rest.find(['^', '$', '/']).unwrap_or(rest.len());
    let domain = rest[..end]
        .trim()
        .trim_start_matches('.')
        .trim_end_matches('.')
        .to_ascii_lowercase();
    if domain.is_empty() || !domain.contains('.') || domain.contains('*') {
        return None;
    }
    Some(domain)
}

fn host_in_set(host: &str, set: &HashSet<String>) -> bool {
    find_matching_domain(host, set).is_some()
}

fn find_matching_domain<'a>(host: &'a str, set: &HashSet<String>) -> Option<&'a str> {
    let mut current = host.trim_end_matches('.');
    loop {
        if set.contains(current) {
            return Some(current);
        }
        let (_, rest) = current.split_once('.')?;
        current = rest;
    }
}

fn is_ip_literal(host: &str) -> bool {
    let clean = host.trim_start_matches('[').trim_end_matches(']');
    clean.parse::<std::net::IpAddr>().is_ok()
}

/// Zero-allocation eTLD+1 approximation (handles common two-part public suffixes like .co.uk, .com.ru, .or.jp).
fn registrable_domain(host: &str) -> &str {
    let trimmed = host.trim_end_matches('.');
    if is_ip_literal(trimmed) {
        return trimmed;
    }
    let mut parts = trimmed.rsplit('.');
    let Some(last1) = parts.next() else {
        return trimmed;
    };
    let Some(last2) = parts.next() else {
        return trimmed;
    };
    let Some(last3) = parts.next() else {
        return trimmed;
    };
    let is_two_level = last1.len() == 2
        && matches!(
            (last1, last2),
            (_, "co" | "com" | "org" | "net" | "gov" | "ac" | "edu" | "mil")
                | ("jp", "or" | "ne" | "go" | "ad" | "gr")
                | ("ua", "in" | "kiev" | "dn" | "kh" | "od" | "lviv")
                | ("ru", "msk" | "spb")
                | ("uk", "me" | "ltd" | "plc")
        );
    let keep_len = if is_two_level {
        last3.len() + 1 + last2.len() + 1 + last1.len()
    } else {
        last2.len() + 1 + last1.len()
    };
    &trimmed[trimmed.len() - keep_len..]
}

fn same_site(a: &str, b: &str) -> bool {
    registrable_domain(a) == registrable_domain(b)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    #[test]
    fn blocks_easylist_and_ruadlist_domains_and_patterns() {
        let engine = AdblockEngine::new_default();
        let empty = HashSet::new();

        assert!(engine
            .check(
                "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
                Some("https://example.org/"),
                &empty
            )
            .blocked);
        assert!(engine
            .check(
                "https://mc.yandex.ru/metrika/tag.js",
                Some("https://habr.com/"),
                &empty
            )
            .blocked);
        assert!(engine
            .check(
                "https://yastatic.net/pcode/adfox/loader.js",
                Some("https://lenta.ru/"),
                &empty
            )
            .blocked);
        // First-party content must NOT be blocked
        assert!(!engine
            .check(
                "https://en.wikipedia.org/wiki/Rust",
                Some("https://en.wikipedia.org/"),
                &empty
            )
            .blocked);
    }

    #[test]
    fn respects_third_party_modifier_and_site_whitelist() {
        let engine = AdblockEngine::new_default();
        let empty = HashSet::new();

        // Third-party tracker blocked on unrelated site, allowed first-party
        assert!(engine
            .check(
                "https://connect.facebook.net/en_US/fbevents.js",
                Some("https://news.example.com/"),
                &empty
            )
            .blocked);
        assert!(!engine
            .check(
                "https://www.googletagmanager.com/ns.html",
                Some("https://googletagmanager.com/"),
                &empty
            )
            .blocked);

        // Whitelisted host disables blocking on that page
        let mut wl = HashSet::new();
        wl.insert("example.org".to_string());
        assert!(!engine
            .check(
                "https://doubleclick.net/ad.js",
                Some("https://sub.example.org/article"),
                &wl
            )
            .blocked);
    }

    #[test]
    fn exception_rule_overrides_block_rule() {
        let engine = AdblockEngine::from_filter_lists(&[
            "||ads.example.com^\n@@||safe.ads.example.com^\n##.ad-box",
        ]);
        let empty = HashSet::new();
        assert!(engine
            .check("https://ads.example.com/x.js", Some("https://site.test/"), &empty)
            .blocked);
        assert!(!engine
            .check(
                "https://safe.ads.example.com/x.js",
                Some("https://site.test/"),
                &empty
            )
            .blocked);
        assert!(engine.cosmetic_css().contains(".ad-box"));
    }

    #[test]
    fn path_scoped_abp_rule_does_not_block_entire_domain() {
        let engine = AdblockEngine::from_filter_lists(&["||yandex.ru/ads/^\n||yastatic.net/pcode/"]);
        let empty = HashSet::new();
        assert!(engine
            .check("https://yandex.ru/ads/system/context.js", Some("https://habr.com/"), &empty)
            .blocked);
        assert!(!engine
            .check("https://yandex.ru/search/?text=rust", Some("https://yandex.ru/"), &empty)
            .blocked);
        assert!(engine
            .check("https://yastatic.net/pcode/adfox/loader.js", Some("https://lenta.ru/"), &empty)
            .blocked);
        assert!(!engine
            .check("https://yastatic.net/s3/static/app.js", Some("https://yandex.ru/"), &empty)
            .blocked);
        // Must NOT match query strings or suffix-spoofed domains
        assert!(!engine
            .check(
                "https://example.org/login?next=https://yandex.ru/ads/foo",
                Some("https://example.org/"),
                &empty
            )
            .blocked);
        assert!(!engine
            .check("https://notyastatic.net/pcode/app.js", Some("https://example.org/"), &empty)
            .blocked);
        // Trailing dot and IPv4 edge cases
        assert!(engine
            .check("https://sub.yandex.ru./ads/banner.js", Some("https://habr.com/"), &empty)
            .blocked);
        assert!(!same_site("1.2.3.4", "5.6.3.4"));
    }

    #[test]
    fn mobile_ads_are_scoped_to_the_publisher() {
        let engine = AdblockEngine::new_default();
        let empty = HashSet::new();
        let export = engine.export_for_extension(true, &empty);
        for (domain, selector) in [
            ("yummyanime.tv", "/_p.gif"),
            ("startpage.com", ".pa-amp"),
            ("startpage.com", "exoclick-native-impression"),
            ("pornhub.com", ".hd:has(ins.adsbytrafficjunky)"),
            ("pornhub.com", "#customSkinCTA"),
        ] {
            assert!(export.domain_cosmetic[domain].contains(selector));
            assert!(!export.cosmetic_css.contains(selector));
        }
        let site = "https://www.startpage.com/sp/search";
        let ad = "https://www.startpage.com/sp/afs/ads?adsafe=high";
        assert!(engine.check(ad, Some(site), &empty).blocked);
        assert!(export.host_path_rules.iter().any(|r| r == "startpage.com/sp/afs/"));
        assert!(!engine.check(site, Some(site), &empty).blocked);
        assert!(!engine.check("https://other.test/sp/afs/ads", Some(site), &empty).blocked);
        assert!(!engine.check(ad, Some(site), &HashSet::from(["startpage.com".into()])).blocked);
    }

    #[test]
    fn exports_domain_scoped_cosmetic_css_cleanly() {
        let engine = AdblockEngine::from_filter_lists(&[
            "habr.com##.header-banner-wrapper\nhabr.com##.my-feed-filter__banner",
        ]);
        let export = engine.export_for_extension(true, &HashSet::new());
        assert_eq!(export.domain_cosmetic.len(), 1);
        let css = export
            .domain_cosmetic
            .get("habr.com")
            .expect("habr.com domain cosmetic entry");
        assert!(css.contains(".header-banner-wrapper"));
        assert!(css.contains(".my-feed-filter__banner"));
    }

    #[test]
    fn matches_faster_than_100_microseconds_per_url() {
        let engine = AdblockEngine::new_default();
        let empty = HashSet::new();
        let samples = [
            "https://en.wikipedia.org/static/images/logo.png",
            "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
            "https://mc.yandex.ru/watch/123456",
            "https://cdn.example.org/app.bundle.js",
            "https://ads.adfox.ru/246100/getCode",
        ];
        let start = Instant::now();
        let iters = 2_000;
        let mut blocked = 0usize;
        for i in 0..iters {
            if engine
                .check(samples[i % samples.len()], Some("https://news.site/"), &empty)
                .blocked
            {
                blocked += 1;
            }
        }
        let elapsed = start.elapsed();
        let avg_us = elapsed.as_secs_f64() * 1_000_000.0 / (iters as f64);
        assert_eq!(blocked, (iters * 3) / 5);
        assert!(
            avg_us < 100.0,
            "Adblock matching too slow: {avg_us:.2} us/URL (budget < 100 us)"
        );
    }

    #[test]
    fn merges_extra_subscription_lists_cleanly() {
        let engine = AdblockEngine::from_default_and_extra(&[
            "||extra-tracker.example^\n||partner-ads.example^$third-party",
        ]);
        let empty = HashSet::new();
        assert!(engine
            .check("https://sub.extra-tracker.example/x.js", Some("https://news.site/"), &empty)
            .blocked);
        assert!(engine
            .check("https://partner-ads.example/a.js", Some("https://news.site/"), &empty)
            .blocked);
        assert!(!engine
            .check(
                "https://partner-ads.example/a.js",
                Some("https://partner-ads.example/"),
                &empty
            )
            .blocked);
    }

    #[test]
    fn rejects_unsupported_modifiers_extended_css_and_regex() {
        let engine = AdblockEngine::from_filter_lists(&[
            "||yandex.ru^$script,domain=foo.ru\n\
             ||vk.com^$image,domain=bar.ru\n\
             ||safe.example^$popup\n\
             /^https?:\\/\\/regex\\.example/\n\
             example.com##div:has-text(Promo)\n\
             example.com##div:style(color:red)\n\
             example.com##.real-ad-box\n",
        ]);
        let empty = HashSet::new();
        assert!(!engine
            .check("https://yandex.ru/", Some("https://other.ru/"), &empty)
            .blocked);
        assert!(!engine
            .check("https://vk.com/", Some("https://other.ru/"), &empty)
            .blocked);
        assert!(!engine
            .check("https://safe.example/", Some("https://other.ru/"), &empty)
            .blocked);
        assert_eq!(engine.url_patterns.len(), 0);
        // Trailing-slash multi-segment path tokens in DEFAULT_RULES must remain active
        assert!(AdblockEngine::new_default()
            .url_patterns
            .iter()
            .any(|p| p == "/pcode/adfox/"));
        let export = engine.export_for_extension(true, &empty);
        let css = export.domain_cosmetic.get("example.com").unwrap();
        assert!(css.contains(".real-ad-box"));
        assert!(!css.contains("has-text"));
        assert!(!css.contains(":style"));
    }

    #[test]
    fn skips_path_scoped_exceptions_and_caret_slash_domain_blocks() {
        let engine = AdblockEngine::from_filter_lists(&[
            "||mc.yandex.ru^\n\
             ||adservice.google.com^\n\
             @@||yandex.ru/maps/\n\
             @@||google.com/recaptcha/api.js\n\
             ||cdn.example.org^/ads/banner.js\n\
             example.net##.ok-box\n\
             example.net##.bad/*unclosed\n\
             example.net##.bad;color:red\n\
             example.net##.bad\\escape\n",
        ]);
        let empty = HashSet::new();
        // Path-scoped @@|| exceptions must NOT whitelist entire root domains
        assert!(engine
            .check("https://mc.yandex.ru/watch/1", Some("https://site.ru/"), &empty)
            .blocked);
        assert!(engine
            .check("https://adservice.google.com/adsid/google/ui", Some("https://site.ru/"), &empty)
            .blocked);
        // ||domain^/path must NOT fall through to blocking the whole domain
        assert!(!engine
            .check("https://cdn.example.org/app.js", Some("https://site.org/"), &empty)
            .blocked);
        // CSS comments, semicolons, backslashes, HTML filters (##^), and extended pseudo-classes must be rejected
        let engine2 = AdblockEngine::from_filter_lists(&[
            "example.net##.ok-box\n\
             example.net##^script:has-text(ad)\n\
             example.net##div:matches-css-before(content:ad)\n\
             example.net##,bad-leading\n",
        ]);
        let css2 = engine2
            .export_for_extension(true, &empty)
            .domain_cosmetic
            .get("example.net")
            .cloned()
            .unwrap_or_default();
        assert!(css2.contains(".ok-box"));
        assert!(!css2.contains("script"));
        assert!(!css2.contains("matches-css-before"));
        assert!(!css2.contains("bad-leading"));
        // CSS comments, semicolons, backslashes must be rejected
        let export = engine.export_for_extension(true, &empty);
        let css = export.domain_cosmetic.get("example.net").unwrap();
        assert!(css.contains(".ok-box"));
        assert!(!css.contains(".bad"));
        assert!(!css.contains("color:red"));
        assert!(!css.contains("/*"));
        assert!(!css.contains('\\'));
    }

    #[test]
    fn blocks_popup_and_cross_site_casino_redirects_without_blocking_omnibox() {
        let engine = AdblockEngine::new_default();
        let empty = HashSet::new();
        // Casino / ExoClick / JuicyAds popunder redirect from nhentai must be blocked
        assert!(engine
            .check_navigation(
                "https://syndication.realsrv.com/splash.php?idzone=123",
                Some("https://nhentai.net/g/12345/"),
                true,
                &empty
            )
            .blocked);
        assert!(engine
            .check_navigation(
                "https://1xbet.com/promo",
                Some("https://nhentai.net/g/12345/"),
                true,
                &empty
            )
            .blocked);
        // Main-frame click-hijack redirect to ad network must be blocked
        assert!(engine
            .check_navigation(
                "https://a.magsrv.com/ad-provider.js",
                Some("https://nhentai.net/"),
                false,
                &empty
            )
            .blocked);
        // Direct user navigation from address bar (trigger_url = None) is NEVER blocked
        assert!(!engine
            .check_navigation("https://1xbet.com/", None, false, &empty)
            .blocked);
        // Same-site navigation on nhentai is NEVER blocked
        assert!(!engine
            .check_navigation(
                "https://nhentai.net/g/12345/2/",
                Some("https://nhentai.net/g/12345/1/"),
                false,
                &empty
            )
            .blocked);
        // Brand-new random disposable casino rotator popup must be caught by heuristic
        assert!(engine
            .check_navigation(
                "https://random-rotator-991.top/afu.php?zoneid=881234",
                Some("https://nhentai.net/g/12345/"),
                true,
                &empty
            )
            .blocked);
        // Legitimate cross-site OAuth popup must NOT be blocked
        assert!(!engine
            .check_navigation(
                "https://accounts.google.com/o/oauth2/v2/auth?client_id=abc",
                Some("https://example.org/login"),
                true,
                &empty
            )
            .blocked);
        // Native CSS `:has()` in AdGuard `#?#` rules is accepted cleanly
        let e2 = AdblockEngine::from_filter_lists(&[
            "site.test#?#.box:has(> iframe[src*=\"magsrv.com\"])\n\
             site.test#?#.box:has-text(Ad)\n",
        ]);
        let css = e2.export_for_extension(true, &empty).domain_cosmetic["site.test"].clone();
        assert!(css.contains(":has("));
        assert!(!css.contains("has-text"));
    }
}
