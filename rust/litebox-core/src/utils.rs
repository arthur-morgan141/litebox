use std::fmt::Write as _;
use std::net::Ipv4Addr;
use std::sync::{Arc, OnceLock};

use md5::{Digest, Md5};
use regex::Regex;
use url::Url;

use crate::blocker::ContentBlockerEngine;

const NON_HTTP_ALLOWED_PREFIXES: [&str; 12] = [
    "about:",
    "chrome://",
    "content://",
    "data:",
    "file://",
    "ftp://",
    "geo:",
    "javascript:",
    "mailto:",
    "rtsp://",
    "sms:",
    "tel:",
];

const ALL_ALLOWED_PREFIXES: [&str; 14] = [
    "http://",
    "https://",
    "about:",
    "chrome://",
    "content://",
    "data:",
    "file://",
    "ftp://",
    "geo:",
    "javascript:",
    "mailto:",
    "rtsp://",
    "sms:",
    "tel:",
];

fn invalid_filename_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r#"[&|\\?*<":>\[\]/']+"#).expect("valid static regex"))
}

fn spaces_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r" +").expect("valid static regex"))
}

fn first_url_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"https?://[-a-zA-Z0-9+&@#/%?=~_|!:,.;]*[-a-zA-Z0-9+&@#/%=~_|]")
            .expect("valid static regex")
    })
}

fn scheme_slash_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"^([a-zA-Z][a-zA-Z0-9+\-.]*):/+(.*)$").expect("valid static regex")
    })
}

/// Generates an 8-character lowercase hexadecimal CSPRNG identifier.
pub(crate) fn random_hex_8() -> String {
    format!("{:08x}", rand::random::<u32>())
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct UserAgentResolution {
    pub user_agent: String,
    pub sec_ch_ua_mobile: String,
    pub sec_ch_ua_platform: String,
    pub sec_ch_ua: String,
}

/// Generates a unique Lite-App storage key (`"{host}-{hex8}"` or `"{hex8}"`).
#[uniffi::export]
pub fn generate_lite_app_key(start_url: String) -> String {
    let short_id = random_hex_8();
    if let Ok(parsed) = Url::parse(start_url.trim()) {
        if let Some(host) = parsed.host_str() {
            if !host.is_empty() {
                return format!("{host}-{short_id}");
            }
        }
    }
    short_id
}

/// Sanitizes an arbitrary label into a safe filename capped at 128 Unicode scalar values.
#[uniffi::export]
pub fn sanitize_filename(name: String) -> String {
    let capped: String = name.chars().take(128).collect();
    let replaced = invalid_filename_re().replace_all(&capped, " ");
    spaces_re()
        .replace_all(&replaced, " ")
        .trim_matches(|c: char| c <= ' ')
        .to_string()
}

/// Extracts the first `http://` or `https://` URL substring from text, if present.
#[uniffi::export]
pub fn extract_first_url(text: String) -> Option<String> {
    first_url_re().find(&text).map(|m| m.as_str().to_string())
}

fn starts_with_any_ascii_ci(s: &str, prefixes: &[&str]) -> bool {
    prefixes.iter().any(|prefix| {
        s.get(..prefix.len())
            .is_some_and(|head| head.eq_ignore_ascii_case(prefix))
    })
}

fn normalize_scheme_slashes(trimmed: &str) -> String {
    if let Some(rest) = trimmed.strip_prefix("://") {
        return format!("https://{rest}");
    }
    if trimmed.starts_with("//") {
        return format!("https:{trimmed}");
    }
    if let Some(caps) = scheme_slash_re().captures(trimmed) {
        let Some(scheme_match) = caps.get(1) else {
            return trimmed.to_string();
        };
        let rest = caps.get(2).map_or("", |m| m.as_str());
        let scheme_lower = scheme_match.as_str().to_ascii_lowercase();
        return match scheme_lower.as_str() {
            "http" | "https" | "ftp" | "rtsp" | "chrome" | "content" => {
                format!("{scheme_lower}://{rest}")
            }
            "file" => {
                // Preserve `file://host/path` (2 slashes) and `file:///` (3+ slashes),
                // while normalizing single-slash `file:/path` to `file:///path`.
                let slash_count = trimmed
                    .get(scheme_match.end().saturating_add(1)..)
                    .map_or(0, |after_colon| {
                        after_colon.bytes().take_while(|&b| b == b'/').count()
                    });
                if slash_count == 2 {
                    format!("file://{rest}")
                } else {
                    format!("file:///{rest}")
                }
            }
            _ => trimmed.to_string(),
        };
    }
    trimmed.to_string()
}

fn extract_raw_host(candidate: &str) -> &str {
    let after_scheme = candidate
        .split_once("://")
        .map_or(candidate, |(_, rest)| rest);
    let authority = after_scheme.split(['/', '?', '#']).next().unwrap_or("");
    let host_port = authority.rsplit_once('@').map_or(authority, |(_, hp)| hp);
    if host_port.starts_with('[') {
        host_port
    } else {
        host_port.split_once(':').map_or(host_port, |(h, _)| h)
    }
}

fn is_valid_fallback_domain(host: &str) -> bool {
    let stripped = host.strip_suffix('.').unwrap_or(host);
    if stripped.is_empty() {
        return false;
    }
    let mut count = 0usize;
    let mut last = "";
    for label in stripped.split('.') {
        if label.is_empty() {
            return false;
        }
        count += 1;
        last = label;
    }
    if count < 2 || last.len() < 2 {
        return false;
    }
    let tld_lower = last.to_ascii_lowercase();
    tld_lower.bytes().all(|b| b.is_ascii_alphabetic())
        || (tld_lower.starts_with("xn--")
            && tld_lower.len() > 4
            && tld_lower
                .bytes()
                .skip(4)
                .all(|b| b.is_ascii_alphanumeric() || b == b'-'))
}

fn rfc3986_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for &b in input.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            let _ = write!(out, "%{b:02X}");
        }
    }
    out
}

/// Normalizes omnibox input into a navigable URL or search query URL using `search_template`.
#[uniffi::export]
pub fn normalize_url_or_search(
    input: String,
    search_template: String,
    blocker: Option<Arc<ContentBlockerEngine>>,
) -> Option<String> {
    let trimmed = input.trim_matches(|c: char| c <= ' ');
    if trimmed.is_empty() {
        return None;
    }

    // Step 1: extract embedded HTTP(S) URL if present (defer `http:///` / `https:///` to Step 2).
    if !starts_with_any_ascii_ci(trimmed, &["http:///", "https:///"]) {
        if let Some(found) = first_url_re().find(trimmed) {
            return Some(found.as_str().to_string());
        }
    }

    // Step 2: scheme-aware slash normalization and non-HTTP(S) allowlist pass-through.
    let normalized = normalize_scheme_slashes(trimmed);
    if starts_with_any_ascii_ci(&normalized, &NON_HTTP_ALLOWED_PREFIXES) {
        return Some(normalized);
    }

    // Step 3: validate candidate HTTP(S) URL against strict IPv4 or PSL/domain rules.
    if !trimmed.chars().any(char::is_whitespace) {
        let candidate = if normalized.contains("://")
            || starts_with_any_ascii_ci(&normalized, &ALL_ALLOWED_PREFIXES)
        {
            normalized
        } else {
            format!("https://{normalized}")
        };

        if let Ok(parsed) = Url::parse(&candidate) {
            if matches!(parsed.scheme(), "http" | "https") {
                let raw_host = extract_raw_host(&candidate);
                let host_accepted = raw_host.parse::<Ipv4Addr>().is_ok()
                    || match blocker.as_deref() {
                        Some(engine) => engine.has_known_public_suffix(raw_host),
                        None => is_valid_fallback_domain(raw_host),
                    };
                if host_accepted {
                    return Some(candidate);
                }
            }
        }
    }

    // Step 4: RFC 3986 UTF-8 search query fallback.
    if search_template.trim().is_empty() {
        return None;
    }
    let encoded = rfc3986_encode(trimmed);
    if search_template.contains("%s") {
        Some(search_template.replace("%s", &encoded))
    } else {
        Some(format!("{search_template}{encoded}"))
    }
}

/// Returns the 32-character lowercase hexadecimal MD5 digest of `url`.
#[uniffi::export]
pub fn url_cache_md5_32(url: String) -> String {
    let digest = Md5::digest(url.as_bytes());
    let mut out = String::with_capacity(32);
    for b in digest {
        let _ = write!(out, "{b:02x}");
    }
    out
}

/// Parses HTML `<link sizes="...">` tokens and returns the maximum edge length in pixels.
#[uniffi::export]
pub fn parse_icon_size(sizes_attr: Option<String>) -> u32 {
    let Some(attr) = sizes_attr else {
        return 0;
    };
    let mut best = 0u32;
    for token in attr.split_whitespace() {
        let lower = token.to_ascii_lowercase();
        if let Some((w, h)) = lower.split_once('x') {
            if let (Ok(wi), Ok(hi)) = (w.parse::<u32>(), h.parse::<u32>()) {
                best = best.max(wi.max(hi));
            }
        }
    }
    best
}

fn sanitize_header_value(value: &str) -> String {
    let cleaned: String = value
        .chars()
        .map(|c| if c.is_ascii_control() { ' ' } else { c })
        .collect();
    cleaned.trim().to_string()
}

/// Resolves `User-Agent` and `Sec-CH-UA*` headers with ASCII control-character sanitization.
#[uniffi::export]
pub fn resolve_user_agent(
    chrome_major_version: String,
    setting_value: Option<String>,
) -> UserAgentResolution {
    let sanitized_major = sanitize_header_value(&chrome_major_version);
    let major = if sanitized_major.is_empty() {
        "131"
    } else {
        sanitized_major.as_str()
    };
    let sec_ch_ua = format!(
        "\"Google Chrome\";v=\"{major}\", \"Chromium\";v=\"{major}\", \"Not?A_Brand\";v=\"99\""
    );
    match setting_value.as_deref() {
        None | Some("mobile") => UserAgentResolution {
            user_agent: format!(
                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/{major}.0.0.0 Mobile Safari/537.36"
            ),
            sec_ch_ua_mobile: "?1".to_string(),
            sec_ch_ua_platform: "\"Android\"".to_string(),
            sec_ch_ua,
        },
        Some("desktop") => UserAgentResolution {
            user_agent: format!(
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/{major}.0.0.0 Safari/537.36"
            ),
            sec_ch_ua_mobile: "?0".to_string(),
            sec_ch_ua_platform: "\"Linux\"".to_string(),
            sec_ch_ua,
        },
        Some(custom) => {
            let clean_custom = sanitize_header_value(custom);
            let sec_ch_ua_mobile = if clean_custom.contains("Mobile") {
                "?1"
            } else {
                "?0"
            }
            .to_string();
            let sec_ch_ua_platform = if clean_custom.contains("Android") {
                "\"Android\""
            } else if clean_custom.contains("Linux") {
                "\"Linux\""
            } else if clean_custom.contains("iPhone") || clean_custom.contains("iPad") {
                "\"iOS\""
            } else if clean_custom.contains("Macintosh") {
                "\"macOS\""
            } else if clean_custom.contains("Windows") {
                "\"Windows\""
            } else {
                "\"Android\""
            }
            .to_string();
            UserAgentResolution {
                user_agent: clean_custom,
                sec_ch_ua_mobile,
                sec_ch_ua_platform,
                sec_ch_ua,
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SEARCH: &str = "https://duckduckgo.com/?q=%s";

    fn test_blocker() -> Arc<ContentBlockerEngine> {
        Arc::new(
            ContentBlockerEngine::new(b"com\nco.uk\norg\n*.ck\n!www.ck\n".to_vec())
                .expect("valid psl"),
        )
    }

    #[test]
    fn generate_lite_app_key_uses_random_8_hex_and_host_prefix() {
        let k1 = generate_lite_app_key("https://News.Example.com/path".into());
        let k2 = generate_lite_app_key("https://News.Example.com/path".into());
        let suffix1 = k1.strip_prefix("news.example.com-").expect("host prefix");
        assert_eq!(suffix1.len(), 8);
        assert!(suffix1.chars().all(|c| matches!(c, '0'..='9' | 'a'..='f')));
        assert_ne!(k1, k2);

        let fallback = generate_lite_app_key("not a url".into());
        assert_eq!(fallback.len(), 8);
        assert!(fallback.chars().all(|c| matches!(c, '0'..='9' | 'a'..='f')));
    }

    #[test]
    fn sanitize_filename_extract_url_md5_and_icon_size_match_spec() {
        assert_eq!(
            sanitize_filename("\x01  My: App / v1? [test] 'x'  \x07".into()),
            "My App v1 test x"
        );
        assert_eq!(sanitize_filename("a".repeat(200)).chars().count(), 128);
        assert_eq!(sanitize_filename("???/***".into()), "");
        assert_eq!(
            extract_first_url("Check https://example.com/a?b=1&c=2#top now!".into()),
            Some("https://example.com/a?b=1&c=2#top".into())
        );
        assert_eq!(extract_first_url("no url here".into()), None);
        assert_eq!(
            url_cache_md5_32("".into()),
            "d41d8cd98f00b204e9800998ecf8427e"
        );
        assert_eq!(parse_icon_size(Some("48x48 192X128 any bad".into())), 192);
        assert_eq!(parse_icon_size(Some("any".into())), 0);
        assert_eq!(parse_icon_size(None), 0);
    }

    #[test]
    fn normalize_url_or_search_handles_all_14_schemes_and_scheme_aware_slashes() {
        let b = Some(test_blocker());
        assert_eq!(
            normalize_url_or_search("  \t\n ".into(), SEARCH.into(), b.clone()),
            None
        );
        assert_eq!(
            normalize_url_or_search(
                "read https://example.com/x today".into(),
                SEARCH.into(),
                b.clone()
            ),
            Some("https://example.com/x".into())
        );
        assert_eq!(
            normalize_url_or_search("://example.com/a".into(), SEARCH.into(), b.clone()),
            Some("https://example.com/a".into())
        );
        assert_eq!(
            normalize_url_or_search("//example.com/b".into(), SEARCH.into(), b.clone()),
            Some("https://example.com/b".into())
        );
        // Review Focus #2: uppercase authority scheme & wrong slash counts
        assert_eq!(
            normalize_url_or_search(
                "HTTP:///Example.COM:8080/p?q=1".into(),
                SEARCH.into(),
                b.clone()
            ),
            Some("http://Example.COM:8080/p?q=1".into())
        );
        assert_eq!(
            normalize_url_or_search("http:/example.com/path".into(), SEARCH.into(), b.clone()),
            Some("http://example.com/path".into())
        );
        assert_eq!(
            normalize_url_or_search("http:///example.com/path".into(), SEARCH.into(), b.clone()),
            Some("http://example.com/path".into())
        );
        assert_eq!(
            normalize_url_or_search("https:///example.com/path".into(), SEARCH.into(), b.clone()),
            Some("https://example.com/path".into())
        );
        // file:/// preserved, file://host/path preserved, file:/path -> file:///path
        assert_eq!(
            normalize_url_or_search("file:///sdcard/index.html".into(), SEARCH.into(), b.clone()),
            Some("file:///sdcard/index.html".into())
        );
        assert_eq!(
            normalize_url_or_search(
                "file://localhost/sdcard/index.html".into(),
                SEARCH.into(),
                b.clone()
            ),
            Some("file://localhost/sdcard/index.html".into())
        );
        assert_eq!(
            normalize_url_or_search("file:/sdcard/index.html".into(), SEARCH.into(), b.clone()),
            Some("file:///sdcard/index.html".into())
        );
        // Opaque & non-HTTP allowed schemes preserved untouched
        for allowed in [
            "about:blank",
            "chrome://version",
            "content://com.litebox/doc",
            "data:text/html,<h1>Hi</h1>",
            "ftp://files.example.com/a",
            "geo:37.7,-122.4",
            "javascript:/foo",
            "mailto:user@example.com",
            "rtsp://stream.example.com/live",
            "sms:+12345",
            "tel:+12345",
        ] {
            assert_eq!(
                normalize_url_or_search(allowed.into(), SEARCH.into(), b.clone()),
                Some(allowed.into()),
                "failed for {allowed}"
            );
        }
    }

    #[test]
    fn normalize_url_or_search_classifies_ipv4_psl_unlisted_schemes_and_rfc3986_search() {
        let b = Some(test_blocker());
        assert_eq!(
            normalize_url_or_search("example.com/path?a=1".into(), SEARCH.into(), b.clone()),
            Some("https://example.com/path?a=1".into())
        );
        assert_eq!(
            normalize_url_or_search("192.168.1.1:8080/admin".into(), SEARCH.into(), b.clone()),
            Some("https://192.168.1.1:8080/admin".into())
        );
        // Review Focus #2: shorthand numeric / hex IPs must search, not become IPv4
        assert_eq!(
            normalize_url_or_search("12345".into(), SEARCH.into(), b.clone()),
            Some("https://duckduckgo.com/?q=12345".into())
        );
        assert_eq!(
            normalize_url_or_search("0x7f000001".into(), SEARCH.into(), b.clone()),
            Some("https://duckduckgo.com/?q=0x7f000001".into())
        );
        // Unknown TLD with PSL blocker falls back to search; unlisted scheme falls back to search
        assert_eq!(
            normalize_url_or_search("v1.2".into(), SEARCH.into(), b.clone()),
            Some("https://duckduckgo.com/?q=v1.2".into())
        );
        assert_eq!(
            normalize_url_or_search("foo://example.com".into(), SEARCH.into(), b.clone()),
            Some("https://duckduckgo.com/?q=foo%3A%2F%2Fexample.com".into())
        );
        // RFC 3986 UTF-8 encoding + append template + empty template
        assert_eq!(
            normalize_url_or_search("rust & café ~1".into(), SEARCH.into(), b.clone()),
            Some("https://duckduckgo.com/?q=rust%20%26%20caf%C3%A9%20~1".into())
        );
        assert_eq!(
            normalize_url_or_search(
                "hello world".into(),
                "https://search.local/?q=".into(),
                None
            ),
            Some("https://search.local/?q=hello%20world".into())
        );
        assert_eq!(
            normalize_url_or_search("hello world".into(), "  ".into(), None),
            None
        );
        // Blocker = None fallback accepts valid domain TLD
        assert_eq!(
            normalize_url_or_search("example.org".into(), SEARCH.into(), None),
            Some("https://example.org".into())
        );
    }

    #[test]
    fn resolve_user_agent_handles_presets_5_custom_platforms_and_crlf_sanitization() {
        let m = resolve_user_agent("".into(), None);
        assert!(m.user_agent.contains("Chrome/131.0.0.0 Mobile"));
        assert_eq!(m.sec_ch_ua_mobile, "?1");
        assert_eq!(m.sec_ch_ua_platform, "\"Android\"");

        let d = resolve_user_agent("132\r\nX-Inject: 1".into(), Some("desktop".into()));
        assert!(!d.user_agent.contains('\r') && !d.user_agent.contains('\n'));
        assert!(!d.sec_ch_ua.contains('\r') && !d.sec_ch_ua.contains('\n'));
        assert_eq!(d.sec_ch_ua_mobile, "?0");
        assert_eq!(d.sec_ch_ua_platform, "\"Linux\"");

        let ctrl = resolve_user_agent(
            "131\0\x1f".into(),
            Some("Custom\0\x0b\x1f\x7fBrowser".into()),
        );
        assert!(!ctrl.user_agent.chars().any(|c| c.is_ascii_control()));
        assert!(!ctrl.sec_ch_ua.chars().any(|c| c.is_ascii_control()));
        assert!(ctrl.sec_ch_ua.contains("v=\"131\""));
        assert_eq!(ctrl.user_agent, "Custom    Browser");

        let cases = [
            ("Custom Android Mobile\r\n", "?1", "\"Android\""),
            ("Mozilla/5.0 (X11; Linux x86_64)", "?0", "\"Linux\""),
            (
                "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0) Mobile",
                "?1",
                "\"iOS\"",
            ),
            ("Mozilla/5.0 (iPad; CPU OS 18_0)", "?0", "\"iOS\""),
            (
                "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_7)",
                "?0",
                "\"macOS\"",
            ),
            ("Mozilla/5.0 (Windows NT 10.0; Win64)", "?0", "\"Windows\""),
            ("CustomBrowser/1.0 mobile", "?0", "\"Android\""), // case-sensitive "Mobile"
        ];
        for (ua, exp_mobile, exp_platform) in cases {
            let res = resolve_user_agent("131".into(), Some(ua.into()));
            assert!(!res.user_agent.contains('\r') && !res.user_agent.contains('\n'));
            assert_eq!(res.sec_ch_ua_mobile, exp_mobile, "mobile mismatch for {ua}");
            assert_eq!(
                res.sec_ch_ua_platform, exp_platform,
                "platform mismatch for {ua}"
            );
        }
    }
}
