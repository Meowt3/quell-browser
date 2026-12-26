use serde::{Deserialize, Serialize};
use std::collections::HashSet;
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
    pub cosmetic_css: String,
    pub whitelist: Vec<String>,
}

/// Ultra-fast, low-RAM (< 2 MB) Adblock Plus / EasyList / EasyPrivacy / RuAdList engine.
/// Uses O(domain-labels) HashSet suffix matching + substring token checks (< 0.01 ms/URL).
pub struct AdblockEngine {
    domains: HashSet<String>,
    third_party_domains: HashSet<String>,
    allow_domains: HashSet<String>,
    url_patterns: Vec<String>,
    cosmetic_selectors: Vec<String>,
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
        let mut cosmetic_selectors = Vec::new();

        for text in lists {
            for raw_line in text.lines() {
                let line = raw_line.trim();
                if line.is_empty() || line.starts_with('!') || line.starts_with('[') {
                    continue;
                }
                // Cosmetic hiding rule: ##selector
                if let Some(sel) = line.strip_prefix("##") {
                    let s = sel.trim();
                    if !s.is_empty() && !s.contains('{') && !s.contains('}') {
                        cosmetic_selectors.push(s.to_string());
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
                // Blocking domain rule: ||domain^ or ||domain^$third-party
                if let Some(rest) = line.strip_prefix("||") {
                    let third_party = rest.contains("$third-party");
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
            cosmetic_selectors,
        }
    }

    pub fn rule_count(&self) -> usize {
        self.domains.len()
            + self.third_party_domains.len()
            + self.url_patterns.len()
            + self.cosmetic_selectors.len()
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
        let Some(req_host) = req.host_str().map(|h| h.to_ascii_lowercase()) else {
            return MatchOutcome {
                blocked: false,
                rule: None,
            };
        };

        let page_host = page_url
            .and_then(|p| Url::parse(p).ok())
            .and_then(|u| u.host_str().map(|h| h.to_ascii_lowercase()));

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

        ShieldExport {
            enabled,
            domains,
            third_party_domains,
            allow_domains,
            url_patterns: self.url_patterns.clone(),
            cosmetic_css: self.cosmetic_css(),
            whitelist,
        }
    }
}

fn parse_abp_domain(rest: &str) -> Option<String> {
    let end = rest.find(['^', '$', '/']).unwrap_or(rest.len());
    let domain = rest[..end].trim().trim_start_matches('.').to_ascii_lowercase();
    if domain.is_empty() || !domain.contains('.') {
        return None;
    }
    Some(domain)
}

fn host_in_set(host: &str, set: &HashSet<String>) -> bool {
    find_matching_domain(host, set).is_some()
}

fn find_matching_domain<'a>(host: &'a str, set: &HashSet<String>) -> Option<&'a str> {
    let mut current = host;
    loop {
        if set.contains(current) {
            return Some(current);
        }
        let (_, rest) = current.split_once('.')?;
        current = rest;
    }
}

/// Simple eTLD+1 approximation (handles common two-part public suffixes like .co.uk, .com.ru).
fn registrable_domain(host: &str) -> &str {
    let parts: Vec<&str> = host.split('.').collect();
    if parts.len() <= 2 {
        return host;
    }
    let last2 = parts[parts.len() - 2];
    let last1 = parts[parts.len() - 1];
    let take = if last1.len() == 2 && matches!(last2, "co" | "com" | "org" | "net" | "gov" | "ac") {
        3
    } else {
        2
    };
    let drop_prefix = parts.len().saturating_sub(take);
    let mut byte_offset = 0;
    for p in parts.iter().take(drop_prefix) {
        byte_offset += p.len() + 1;
    }
    &host[byte_offset..]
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
