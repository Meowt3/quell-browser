use serde::{Deserialize, Serialize};
use url::Url;

pub const DEFAULT_SEARCH_TEMPLATE: &str = "https://duckduckgo.com/?q=%s";

const TRACKING_PARAMS: &[&str] = &[
    "utm_source",
    "utm_medium",
    "utm_campaign",
    "utm_term",
    "utm_content",
    "utm_id",
    "fbclid",
    "gclid",
    "dclid",
    "yclid",
    "ysclid",
    "mc_cid",
    "mc_eid",
    "igshid",
    "ref_src",
    "spm",
];

const BLOCKED_SCHEMES: &[&str] = &[
    "javascript",
    "data",
    "file",
    "content",
    "blob",
    "vbscript",
    "ms-msdt",
    "search-ms",
    "intent",
    "android-app",
    "market",
    "chrome",
    "about",
    "resource",
    "view-source",
    "filesystem",
];

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum ResolvedNavigation {
    OpenUrl { url: String },
    Search { url: String, query: String },
    Blocked { reason: String },
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct Suggestion {
    pub url: String,
    pub title: String,
    pub source: String, // "bookmark" | "history"
}

fn strip_c0_controls(raw: &str) -> String {
    raw.trim()
        .chars()
        .filter(|c| !((*c as u32) < 0x20 || *c == '\u{007F}'))
        .collect()
}

fn strip_controls_and_bidi(raw: &str) -> String {
    raw.chars()
        .filter(|c| {
            !c.is_control()
                && !matches!(
                    *c,
                    '\u{200E}'
                        | '\u{200F}'
                        | '\u{061C}'
                        | '\u{202A}'..='\u{202E}'
                        | '\u{2066}'..='\u{2069}'
                )
        })
        .collect()
}

pub fn is_blocked_scheme(raw: &str) -> Option<&'static str> {
    // Strip ASCII C0 controls (< 0x20, keeping regular space ' '!) before checking scheme syntax
    let sanitized = strip_c0_controls(raw);
    let (scheme, after) = sanitized.split_once(':')?;
    if scheme.is_empty()
        || !scheme
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'+' || b == b'-' || b == b'.')
    {
        return None;
    }
    let lower = scheme.to_ascii_lowercase();
    if matches!(lower.as_str(), "http" | "https") {
        return None;
    }
    if let Some(found) = BLOCKED_SCHEMES.iter().copied().find(|b| *b == lower) {
        return Some(found);
    }
    // Only treat unknown prefixes as blocked schemes when formatted like a URI (`scheme://...`);
    // allow normal search queries like "site:github.com rust", "std::vec::Vec", "rust Error: not found".
    if after.starts_with("//") {
        return Some("unsupported_scheme");
    }
    None
}

pub fn strip_tracking_params(raw_url: &str) -> String {
    let Ok(mut parsed) = Url::parse(raw_url) else {
        return raw_url.to_string();
    };
    if parsed.query().is_none() {
        return parsed.into();
    }
    let mut stripped_any = false;
    let kept: Vec<(String, String)> = parsed
        .query_pairs()
        .filter(|(k, _)| {
            let lk = k.to_ascii_lowercase();
            let is_tracker = TRACKING_PARAMS.contains(&lk.as_str());
            if is_tracker {
                stripped_any = true;
            }
            !is_tracker
        })
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();

    if !stripped_any {
        return raw_url.to_string();
    }
    if kept.is_empty() {
        parsed.set_query(None);
    } else {
        let mut ser = url::form_urlencoded::Serializer::new(String::new());
        for (k, v) in kept {
            ser.append_pair(&k, &v);
        }
        parsed.set_query(Some(&ser.finish()));
    }
    parsed.into()
}

/// Keep search history navigable in Gecko, but omit transient pages from site cards.
pub fn is_site_page(raw: &str) -> bool {
    let Ok(url) = Url::parse(raw) else { return false };
    if !matches!(url.scheme(), "http" | "https") {
        return false;
    }
    let Some(host) = url.host_str() else { return false };
    let host = host.trim_end_matches('.');
    let host = host.strip_prefix("www.").unwrap_or(host);
    let path = url.path().trim_end_matches('/');
    let has_query = |key: &str| url.query_pairs().any(|(k, v)| k == key && !v.is_empty());
    let search = match (host, path) {
        // AI Mode can open the same search route before the first query.
        ("google.com" | "google.ru" | "google.co.uk" | "google.de" | "google.com.tr",
            "" | "/webhp" | "/search") => true,
        ("duckduckgo.com" | "html.duckduckgo.com", "" | "/html" | "/lite")
        | ("qwant.com", "")
        | ("bing.com" | "search.brave.com" | "ecosia.org" | "kagi.com" | "mojeek.com", "/search") => has_query("q"),
        ("yandex.ru" | "yandex.com" | "ya.ru", "/search" | "/search/touch" | "/search/pad") => {
            has_query("text")
        }
        ("startpage.com", "/sp/search" | "/do/search" | "/search") => true,
        _ => false,
    };
    !search
}

pub fn resolve_input(raw: &str, search_template: Option<&str>) -> ResolvedNavigation {
    let input = raw.trim();
    if input.is_empty() {
        return ResolvedNavigation::Blocked {
            reason: "empty_input".to_string(),
        };
    }
    if let Some(scheme) = is_blocked_scheme(input) {
        return ResolvedNavigation::Blocked {
            reason: format!("blocked_scheme:{scheme}"),
        };
    }

    // Direct http(s) URL (reject userinfo spoofing like user:pass@host)
    if let Ok(parsed) = Url::parse(input) {
        if matches!(parsed.scheme(), "http" | "https") && parsed.host_str().is_some() {
            if !parsed.username().is_empty() || parsed.password().is_some() {
                return ResolvedNavigation::Blocked {
                    reason: "userinfo_not_allowed".to_string(),
                };
            }
            return ResolvedNavigation::OpenUrl {
                url: strip_tracking_params(parsed.as_str()),
            };
        }
    }

    // Domain-like or local IP/localhost input without scheme (no whitespace, no userinfo '@' in authority)
    let authority = input.split(['/', '?', '#', '\\']).next().unwrap_or(input);
    if !input.chars().any(char::is_whitespace) && !authority.contains('@') && looks_like_host(input) {
        let default_scheme = if is_local_host(input) { "http" } else { "https" };
        let candidate = format!("{default_scheme}://{input}");
        if let Ok(parsed) = Url::parse(&candidate) {
            if parsed.host_str().is_some()
                && parsed.username().is_empty()
                && parsed.password().is_none()
            {
                return ResolvedNavigation::OpenUrl {
                    url: strip_tracking_params(parsed.as_str()),
                };
            }
        }
    }

    // Fallback: search query (strip control and BiDi override/isolate chars)
    let clean_query = strip_controls_and_bidi(input);
    let template = search_template.unwrap_or(DEFAULT_SEARCH_TEMPLATE);
    let encoded: String = url::form_urlencoded::byte_serialize(clean_query.as_bytes()).collect();
    let search_url = template.replace("%s", &encoded);
    ResolvedNavigation::Search {
        url: search_url,
        query: clean_query,
    }
}

fn extract_host_only(input: &str) -> &str {
    let host_part = input.split(['/', '?', '#', '\\']).next().unwrap_or(input);
    let no_userinfo = host_part
        .rsplit_once('@')
        .map(|(_, h)| h)
        .unwrap_or(host_part);
    if let Some(rest) = no_userinfo.strip_prefix('[') {
        if let Some((v6, _)) = rest.split_once(']') {
            return v6;
        }
    }
    no_userinfo.split(':').next().unwrap_or(no_userinfo)
}

fn is_ip_local(ip: std::net::IpAddr) -> bool {
    match ip {
        std::net::IpAddr::V4(v4) => v4.is_loopback() || v4.is_private() || v4.is_link_local(),
        std::net::IpAddr::V6(v6) => {
            v6.is_loopback()
                || (v6.segments()[0] & 0xfe00) == 0xfc00
                || (v6.segments()[0] & 0xffc0) == 0xfe80
        }
    }
}

fn is_local_host(input: &str) -> bool {
    let host = extract_host_only(input).trim_end_matches('.');
    if host.eq_ignore_ascii_case("localhost") || host.to_ascii_lowercase().ends_with(".local") {
        return true;
    }
    host.parse::<std::net::IpAddr>()
        .map(is_ip_local)
        .unwrap_or(false)
}

fn looks_like_host(input: &str) -> bool {
    let authority = input.split(['/', '?', '#', '\\']).next().unwrap_or(input);
    if authority.contains('@') {
        return false;
    }
    let host_only = extract_host_only(input).trim_end_matches('.');
    if host_only.eq_ignore_ascii_case("localhost")
        || host_only.parse::<std::net::IpAddr>().is_ok()
    {
        return true;
    }
    let Some((_, tld)) = host_only.rsplit_once('.') else {
        return false;
    };
    !host_only.starts_with('.')
        && !host_only.contains("..")
        && tld.len() >= 2
        && tld.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
        && tld.bytes().any(|b| b.is_ascii_alphabetic())
}

pub fn rank_suggestions(
    prefix: &str,
    bookmarks: &[(String, String)],
    history: &[(String, String)],
    limit: usize,
) -> Vec<Suggestion> {
    let q = prefix.trim().to_lowercase();
    let mut seen = std::collections::HashSet::new();
    let mut results = Vec::new();

    for (url, title) in bookmarks {
        if results.len() >= limit {
            break;
        }
        if (q.is_empty() || url.to_lowercase().contains(&q) || title.to_lowercase().contains(&q))
            && seen.insert(url.clone())
        {
            results.push(Suggestion {
                url: url.clone(),
                title: if title.is_empty() {
                    url.clone()
                } else {
                    title.clone()
                },
                source: "bookmark".to_string(),
            });
        }
    }
    for (url, title) in history {
        if results.len() >= limit {
            break;
        }
        if (q.is_empty() || url.to_lowercase().contains(&q) || title.to_lowercase().contains(&q))
            && seen.insert(url.clone())
        {
            results.push(Suggestion {
                url: url.clone(),
                title: if title.is_empty() {
                    url.clone()
                } else {
                    title.clone()
                },
                source: "history".to_string(),
            });
        }
    }
    results
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strips_tracking_params_but_keeps_real_query() {
        let cleaned = strip_tracking_params(
            "https://example.org/item?id=42&utm_source=tg&fbclid=abc&page=2&yclid=999",
        );
        assert_eq!(cleaned, "https://example.org/item?id=42&page=2");
        // Clean URLs without trackers must stay byte-for-byte untouched (preserves signed queries)
        let untouched = "https://example.org/doc?flag&q=hello%20world&sig=abc";
        assert_eq!(strip_tracking_params(untouched), untouched);
        assert_eq!(
            resolve_input("youtube.com/@channel", None),
            ResolvedNavigation::OpenUrl {
                url: "https://youtube.com/@channel".to_string()
            }
        );
        assert!(!is_site_page("https://yandex.ru/search/touch/?text=rust"));
    }

    #[test]
    fn blocks_dangerous_schemes() {
        assert!(matches!(
            resolve_input("javascript:alert(1)", None),
            ResolvedNavigation::Blocked { .. }
        ));
        assert!(matches!(
            resolve_input("file:///etc/passwd", None),
            ResolvedNavigation::Blocked { .. }
        ));
        assert!(matches!(
            resolve_input("java\nscript:alert(1)", None),
            ResolvedNavigation::Blocked { .. }
        ));
        assert!(matches!(
            resolve_input("blob:https://example.org/123", None),
            ResolvedNavigation::Blocked { .. }
        ));
    }

    #[test]
    fn resolves_local_ipv4_and_localhost_over_http() {
        assert_eq!(
            resolve_input("192.168.1.1", None),
            ResolvedNavigation::OpenUrl {
                url: "http://192.168.1.1/".to_string()
            }
        );
        assert_eq!(
            resolve_input("localhost:8080/test", None),
            ResolvedNavigation::OpenUrl {
                url: "http://localhost:8080/test".to_string()
            }
        );
        assert_eq!(
            resolve_input("example.org?utm_source=x&k=1#sec", None),
            ResolvedNavigation::OpenUrl {
                url: "https://example.org/?k=1#sec".to_string()
            }
        );
    }

    #[test]
    fn distinguishes_domains_from_search_queries() {
        assert_eq!(
            resolve_input("rust-lang.org", None),
            ResolvedNavigation::OpenUrl {
                url: "https://rust-lang.org/".to_string()
            }
        );
        assert!(matches!(
            resolve_input("quell browser rust", None),
            ResolvedNavigation::Search { .. }
        ));
    }

    #[test]
    fn hardens_userinfo_c0_schemes_and_local_prefix_domains() {
        // Public domains starting with 10./127./192.168. must stay HTTPS
        assert_eq!(
            resolve_input("10.com", None),
            ResolvedNavigation::OpenUrl {
                url: "https://10.com/".to_string()
            }
        );
        assert_eq!(
            resolve_input("127.example.org", None),
            ResolvedNavigation::OpenUrl {
                url: "https://127.example.org/".to_string()
            }
        );
        assert_eq!(
            resolve_input("192.168.evil.com", None),
            ResolvedNavigation::OpenUrl {
                url: "https://192.168.evil.com/".to_string()
            }
        );
        // Email must fall back to search, userinfo URLs blocked
        assert!(matches!(
            resolve_input("user@example.com", None),
            ResolvedNavigation::Search { .. }
        ));
        assert!(matches!(
            resolve_input("http://127.0.0.1@evil.com/", None),
            ResolvedNavigation::Blocked { .. }
        ));
        // C0-prefixed and non-http schemes blocked
        assert!(matches!(
            resolve_input("\x01javascript:alert(1)", None),
            ResolvedNavigation::Blocked { .. }
        ));
        assert!(matches!(
            resolve_input("intent://scan/#Intent;end", None),
            ResolvedNavigation::Blocked { .. }
        ));
        // Ordinary search queries containing ':' must still route to Search (never blocked!)
        for q in [
            "site:github.com rust",
            "filetype:pdf report",
            "std::vec::Vec",
            "rust Error: not found",
            "C++: smart pointers",
            "12:30pm",
        ] {
            assert!(
                matches!(resolve_input(q, None), ResolvedNavigation::Search { .. }),
                "expected Search for query: {q}"
            );
        }
    }
}
