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

pub fn is_blocked_scheme(raw: &str) -> Option<&'static str> {
    // WHATWG URL parser strips ASCII tabs/newlines inside schemes; normalize before checking
    let sanitized: String = raw
        .trim()
        .chars()
        .filter(|c| !matches!(c, '\t' | '\n' | '\r'))
        .collect();
    let (scheme, _) = sanitized.split_once(':')?;
    if !scheme
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'+' || b == b'-' || b == b'.')
    {
        return None;
    }
    let lower = scheme.to_ascii_lowercase();
    BLOCKED_SCHEMES
        .iter()
        .copied()
        .find(|blocked| *blocked == lower)
}

pub fn strip_tracking_params(raw_url: &str) -> String {
    let Ok(mut parsed) = Url::parse(raw_url) else {
        return raw_url.to_string();
    };
    if parsed.query().is_none() {
        return parsed.into();
    }
    let kept: Vec<(String, String)> = parsed
        .query_pairs()
        .filter(|(k, _)| {
            let lk = k.to_ascii_lowercase();
            !TRACKING_PARAMS.contains(&lk.as_str())
        })
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();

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

    // Direct http(s) URL
    if let Ok(parsed) = Url::parse(input) {
        if matches!(parsed.scheme(), "http" | "https") && parsed.host_str().is_some() {
            return ResolvedNavigation::OpenUrl {
                url: strip_tracking_params(parsed.as_str()),
            };
        }
    }

    // Domain-like or local IPv4/localhost input without scheme (no whitespace)
    if !input.chars().any(char::is_whitespace) && looks_like_host(input) {
        let default_scheme = if is_local_host(input) { "http" } else { "https" };
        let candidate = format!("{default_scheme}://{input}");
        if let Ok(parsed) = Url::parse(&candidate) {
            if parsed.host_str().is_some() {
                return ResolvedNavigation::OpenUrl {
                    url: strip_tracking_params(parsed.as_str()),
                };
            }
        }
    }

    // Fallback: search query
    let template = search_template.unwrap_or(DEFAULT_SEARCH_TEMPLATE);
    let encoded: String = url::form_urlencoded::byte_serialize(input.as_bytes()).collect();
    let search_url = template.replace("%s", &encoded);
    ResolvedNavigation::Search {
        url: search_url,
        query: input.to_string(),
    }
}

fn extract_host_only(input: &str) -> &str {
    let host_part = input.split(['/', '?', '#']).next().unwrap_or(input);
    host_part.split(':').next().unwrap_or(host_part)
}

fn is_ipv4(host: &str) -> bool {
    let mut count = 0;
    for part in host.split('.') {
        if part.is_empty() || part.parse::<u8>().is_err() {
            return false;
        }
        count += 1;
    }
    count == 4
}

fn is_local_host(input: &str) -> bool {
    let host = extract_host_only(input);
    host.eq_ignore_ascii_case("localhost")
        || host.starts_with("127.")
        || host.starts_with("192.168.")
        || host.starts_with("10.")
        || host.ends_with(".local")
}

fn looks_like_host(input: &str) -> bool {
    let host_only = extract_host_only(input);
    if host_only.eq_ignore_ascii_case("localhost") || is_ipv4(host_only) {
        return true;
    }
    let Some((_, tld)) = host_only.rsplit_once('.') else {
        return false;
    };
    !host_only.starts_with('.')
        && !host_only.contains("..")
        && tld.len() >= 2
        && tld.bytes().all(|b| b.is_ascii_alphabetic() || b.is_ascii_digit())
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
}
