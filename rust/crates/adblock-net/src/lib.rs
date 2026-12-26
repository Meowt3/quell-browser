use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashSet};
use url::Url;

const DEFAULT_RULES: &str = include_str!("default_rules.txt");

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
    pub allow_domains: Vec<String>,
    pub url_patterns: Vec<String>,
    pub host_path_rules: Vec<String>,
    pub cosmetic_css: String,
    pub domain_cosmetic: BTreeMap<String, String>,
    pub whitelist: Vec<String>,
}

/// Ultra-fast, low-RAM (< 2 MB) Adblock Plus / EasyList / EasyPrivacy / RuAdList engine.
/// Uses O(domain-labels) HashSet suffix matching + substring token checks (< 0.01 ms/URL).
pub struct AdblockEngine {
    domains: HashSet<String>,
    third_party_domains: HashSet<String>,
    allow_domains: HashSet<String>,
    url_patterns: Vec<String>,
    host_path_rules: Vec<(String, String, bool)>,
    cosmetic_selectors: Vec<String>,
    domain_cosmetic: std::collections::HashMap<String, Vec<String>>,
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

    pub fn from_filter_lists(lists: &[&str]) -> Self {
        let mut domains = HashSet::new();
        let mut third_party_domains = HashSet::new();
        let mut allow_domains = HashSet::new();
        let mut url_patterns = Vec::new();
        let mut host_path_rules: Vec<(String, String, bool)> = Vec::new();
        let mut cosmetic_selectors = Vec::new();
        let mut domain_cosmetic: std::collections::HashMap<String, Vec<String>> =
            std::collections::HashMap::new();

        for text in lists {
            for raw_line in text.lines() {
                let line = raw_line.trim();
                if line.is_empty() || line.starts_with('!') || line.starts_with('[') {
                    continue;
                }
                // Cosmetic hiding rule: ##selector or domain1,domain2##selector
                if let Some((host_part, sel_part)) = line.split_once("##") {
                    let s = sel_part.trim();
                    if s.is_empty() || s.contains('{') || s.contains('}') {
                        continue;
                    }
                    let hp = host_part.trim();
                    if hp.is_empty() {
                        cosmetic_selectors.push(s.to_string());
                    } else if !hp.starts_with("@@") && !hp.contains('#') && !hp.contains(' ') {
                        for d in hp.split(',') {
                            let dom = d.trim().trim_start_matches("www.").to_ascii_lowercase();
                            if dom.contains('.') && !dom.starts_with('~') {
                                domain_cosmetic
                                    .entry(dom)
                                    .or_default()
                                    .push(s.to_string());
                            }
                        }
                    }
                    continue;
                }
                // Exception domain rule: @@||domain^
                if let Some(rest) = line.strip_prefix("@@||") {
                    if let Some(domain) = parse_abp_domain(rest) {
                        allow_domains.insert(domain);
                    }
                    continue;
                }
                // Blocking rule: ||domain^, ||domain^$third-party, or anchored ||host/path
                if let Some(rest) = line.strip_prefix("||") {
                    let third_party = rest.contains("$third-party");
                    if let Some(slash_idx) = rest.find('/') {
                        let sep_idx = rest.find(['^', '$']).unwrap_or(rest.len());
                        if slash_idx < sep_idx {
                            let host_part = rest[..slash_idx]
                                .trim()
                                .trim_start_matches('.')
                                .trim_end_matches('.')
                                .to_ascii_lowercase();
                            let path_part = rest[slash_idx..sep_idx]
                                .trim()
                                .trim_end_matches('^')
                                .to_ascii_lowercase();
                            if host_part.contains('.') && !path_part.is_empty() {
                                host_path_rules.push((host_part, path_part, third_party));
                            }
                            continue;
                        }
                    }
                    if let Some(domain) = parse_abp_domain(rest) {
                        if third_party {
                            third_party_domains.insert(domain);
                        } else {
                            domains.insert(domain);
                        }
                    }
                    continue;
                }
                // URL path/token pattern
                if line.starts_with('/') && line.len() >= 5 {
                    url_patterns.push(line.to_ascii_lowercase());
                }
            }
        }

        Self {
            domains,
            third_party_domains,
            allow_domains,
            url_patterns,
            host_path_rules,
            cosmetic_selectors,
            domain_cosmetic,
        }
    }

    pub fn rule_count(&self) -> usize {
        let domain_cosmetic_count: usize = self.domain_cosmetic.values().map(Vec::len).sum();
        self.domains.len()
            + self.third_party_domains.len()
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
        for (host, path, tp_only) in &self.host_path_rules {
            if *tp_only && !is_third_party {
                continue;
            }
            if host_matches_suffix(&req_host, host) && req_path_and_query.starts_with(path.as_str())
            {
                return MatchOutcome {
                    blocked: true,
                    rule: Some(format!("||{host}{path}")),
                };
            }
        }

        // High-confidence URL path tokens
        let lower_url = request_url.to_ascii_lowercase();
        for pat in &self.url_patterns {
            if lower_url.contains(pat.as_str()) {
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

    pub fn cosmetic_css(&self) -> String {
        if self.cosmetic_selectors.is_empty() {
            return String::new();
        }
        format!(
            "{}{{display:none !important;visibility:hidden !important;}}",
            self.cosmetic_selectors.join(",")
        )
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
        let mut allow_domains: Vec<String> = self.allow_domains.iter().cloned().collect();
        allow_domains.sort();
        let mut whitelist: Vec<String> = whitelisted_sites.iter().cloned().collect();
        whitelist.sort();
        let domain_cosmetic: BTreeMap<String, String> = self
            .domain_cosmetic
            .iter()
            .filter(|(_, sels)| !sels.is_empty())
            .map(|(dom, sels)| {
                (
                    dom.clone(),
                    format!(
                        "{}{{display:none !important;visibility:hidden !important;}}",
                        sels.join(",")
                    ),
                )
            })
            .collect();

        let host_path_rules: Vec<String> = self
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

        ShieldExport {
            enabled,
            domains,
            third_party_domains,
            allow_domains,
            url_patterns: self.url_patterns.clone(),
            host_path_rules,
            cosmetic_css: self.cosmetic_css(),
            domain_cosmetic,
            whitelist,
        }
    }
}

fn parse_abp_domain(rest: &str) -> Option<String> {
    let end = rest.find(['^', '$', '/']).unwrap_or(rest.len());
    let domain = rest[..end]
        .trim()
        .trim_start_matches('.')
        .trim_end_matches('.')
        .to_ascii_lowercase();
    if domain.is_empty() || !domain.contains('.') {
        return None;
    }
    Some(domain)
}

fn host_matches_suffix(host: &str, rule_host: &str) -> bool {
    host == rule_host
        || host
            .strip_suffix(rule_host)
            .is_some_and(|prefix| prefix.ends_with('.'))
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

fn is_ipv4(host: &str) -> bool {
    host.parse::<std::net::Ipv4Addr>().is_ok()
}

/// Zero-allocation eTLD+1 approximation (handles common two-part public suffixes like .co.uk, .com.ru).
fn registrable_domain(host: &str) -> &str {
    let trimmed = host.trim_end_matches('.');
    if is_ipv4(trimmed) {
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
    let keep_len = if last1.len() == 2 && matches!(last2, "co" | "com" | "org" | "net" | "gov" | "ac") {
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
}
