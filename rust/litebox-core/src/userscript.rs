use std::fmt::Write as _;

use url::Url;

use crate::error::LiteBoxCoreError;
use crate::utils::{random_hex_8, sanitize_filename};

const ICON_PRIORITY_KEYS: [&str; 5] =
    ["@icon64URL", "@icon64", "@iconURL", "@icon", "@defaulticon"];

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum UserScriptRunAt {
    DocumentStart,
    DocumentEnd,
    DocumentIdle,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct UserScriptHeaderEntry {
    pub key: String,
    pub values: Vec<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct UserScriptRecord {
    pub file_name: String,
    pub display_name: String,
    pub run_at: UserScriptRunAt,
    pub headers: Vec<UserScriptHeaderEntry>,
    pub script: String,
    pub icon_url: Option<String>,
    pub is_compatible: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ParseState {
    BeforeHeader,
    InHeader,
    Body,
}

fn first_non_empty_header_value<'a>(
    headers: &'a [UserScriptHeaderEntry],
    key: &str,
) -> Option<&'a str> {
    headers
        .iter()
        .find(|h| h.key == key)
        .and_then(|h| h.values.iter().find(|v| !v.trim().is_empty()))
        .map(String::as_str)
}

fn collect_non_empty_header_values<'a>(
    headers: &'a [UserScriptHeaderEntry],
    key: &str,
) -> Vec<&'a str> {
    headers
        .iter()
        .filter(|h| h.key == key)
        .flat_map(|h| h.values.iter())
        .map(String::as_str)
        .filter(|v| !v.trim().is_empty())
        .collect()
}

fn strip_script_extension(file_name: &str) -> &str {
    let lower = file_name.to_ascii_lowercase();
    for ext in [".user.js", ".js", ".es"] {
        if lower.ends_with(ext) {
            let stem_len = file_name.len().saturating_sub(ext.len());
            return file_name.get(..stem_len).unwrap_or(file_name);
        }
    }
    file_name
}

/// Parses a UserScript source string (with optional `==UserScript==` metadata block) into a `UserScriptRecord`.
#[uniffi::export]
pub fn parse_userscript(
    raw_source: String,
    file_name: Option<String>,
) -> Result<UserScriptRecord, LiteBoxCoreError> {
    let source = raw_source.strip_prefix('\u{feff}').unwrap_or(&raw_source);
    if source.trim().is_empty() {
        return Err(LiteBoxCoreError::ParseError {
            reason: "UserScript source is empty".to_string(),
        });
    }

    let mut state = ParseState::BeforeHeader;
    let mut headers: Vec<UserScriptHeaderEntry> = Vec::new();
    let mut plain_lines: Vec<&str> = Vec::new();
    let mut body_lines: Vec<&str> = Vec::new();

    for raw_line in source.split('\n') {
        let line = raw_line.strip_suffix('\r').unwrap_or(raw_line);
        match state {
            ParseState::BeforeHeader => {
                if line.contains("==UserScript==") {
                    state = ParseState::InHeader;
                } else {
                    plain_lines.push(line);
                }
            }
            ParseState::InHeader => {
                if line.contains("==/UserScript==") {
                    state = ParseState::Body;
                    continue;
                }
                let trimmed = line.trim_start();
                let after_slashes = trimmed.strip_prefix("//").unwrap_or(trimmed).trim();
                let collapsed = after_slashes
                    .split_whitespace()
                    .collect::<Vec<_>>()
                    .join(" ");
                let (key, val) = match collapsed.split_once(' ') {
                    Some((k, v)) => (k, v),
                    None => (collapsed.as_str(), ""),
                };
                if !key.starts_with('@') {
                    continue;
                }
                if let Some(entry) = headers.iter_mut().find(|e| e.key == key) {
                    entry.values.push(val.to_string());
                } else {
                    headers.push(UserScriptHeaderEntry {
                        key: key.to_string(),
                        values: vec![val.to_string()],
                    });
                }
            }
            ParseState::Body => {
                body_lines.push(line);
            }
        }
    }

    let script_body = match state {
        ParseState::InHeader => {
            return Err(LiteBoxCoreError::ParseError {
                reason: "Unterminated ==UserScript== metadata block".to_string(),
            });
        }
        ParseState::BeforeHeader => plain_lines.join("\n").trim_matches('\n').to_string(),
        ParseState::Body => body_lines.join("\n").trim_matches('\n').to_string(),
    };

    let first_name = first_non_empty_header_value(&headers, "@name");
    let resolved_file_name = match file_name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(explicit) => explicit.to_string(),
        None => {
            let base = first_name
                .map(|n| sanitize_filename(n.to_string()))
                .filter(|s| !s.is_empty())
                .unwrap_or_else(random_hex_8);
            if base.to_ascii_lowercase().ends_with(".user.js") {
                base
            } else {
                format!("{base}.user.js")
            }
        }
    };

    let display_name = match first_name {
        Some(name) => name.to_string(),
        None => strip_script_extension(&resolved_file_name).to_string(),
    };

    let run_at = first_non_empty_header_value(&headers, "@run-at")
        .map(|v| match v.trim() {
            "DOCUMENT_START" | "document-start" => UserScriptRunAt::DocumentStart,
            "DOCUMENT_END" | "document-end" => UserScriptRunAt::DocumentEnd,
            _ => UserScriptRunAt::DocumentIdle,
        })
        .unwrap_or(UserScriptRunAt::DocumentIdle);

    let icon_url = ICON_PRIORITY_KEYS
        .iter()
        .find_map(|key| first_non_empty_header_value(&headers, key))
        .map(str::to_string);

    let is_compatible = validate_compatibility_ref(&headers);

    Ok(UserScriptRecord {
        file_name: resolved_file_name,
        display_name,
        run_at,
        headers,
        script: script_body,
        icon_url,
        is_compatible,
    })
}

/// Serializes a `UserScriptRecord` into canonical LF-delimited `// ==UserScript==` format.
#[uniffi::export]
pub fn serialize_userscript(script: UserScriptRecord) -> String {
    let mut out = String::from("// ==UserScript==\n");
    for entry in &script.headers {
        if entry.values.is_empty() {
            let _ = writeln!(out, "// {}", entry.key);
        } else {
            for val in &entry.values {
                if val.is_empty() {
                    let _ = writeln!(out, "// {}", entry.key);
                } else {
                    let _ = writeln!(out, "// {} {}", entry.key, val);
                }
            }
        }
    }
    out.push_str("// ==/UserScript==\n\n");
    out.push_str(&script.script);
    out.push_str("\n\n");
    out
}

fn validate_compatibility_ref(headers: &[UserScriptHeaderEntry]) -> bool {
    let has_require = headers
        .iter()
        .filter(|h| h.key == "@require")
        .flat_map(|h| h.values.iter())
        .any(|v| !v.trim().is_empty());
    let has_unsupported_grant = headers
        .iter()
        .filter(|h| h.key == "@grant")
        .flat_map(|h| h.values.iter())
        .any(|v| v.trim() != "none");
    !has_require && !has_unsupported_grant
}

/// Returns `true` iff `@require` has no non-blank entries and all `@grant` entries equal `"none"`.
#[uniffi::export]
pub fn validate_userscript_compatibility(headers: Vec<UserScriptHeaderEntry>) -> bool {
    validate_compatibility_ref(&headers)
}

fn host_matches(host: &str, host_pat: &str) -> bool {
    if host_pat == "*" {
        return true;
    }
    if let Some(domain) = host_pat.strip_prefix("*.") {
        if domain.is_empty() {
            return false;
        }
        if host.eq_ignore_ascii_case(domain) {
            return true;
        }
        if let Some(idx) = host.len().checked_sub(domain.len() + 1) {
            if let Some(tail) = host.get(idx..) {
                return tail.starts_with('.')
                    && tail
                        .get(1..)
                        .is_some_and(|d| d.eq_ignore_ascii_case(domain));
            }
        }
        return false;
    }
    host.eq_ignore_ascii_case(host_pat)
}

fn wildcard_match(text: &str, pattern: &str) -> bool {
    let segments: Vec<&str> = pattern.split('*').collect();
    if segments.len() == 1 {
        return text == pattern;
    }
    let Some((&first, middle_and_last)) = segments.split_first() else {
        return false;
    };
    let Some((&last, middle)) = middle_and_last.split_last() else {
        return false;
    };

    let Some(after_prefix) = text.strip_prefix(first) else {
        return false;
    };
    // Strip suffix from `after_prefix` so prefix and suffix cannot overlap the same characters.
    let Some(mut remaining) = after_prefix.strip_suffix(last) else {
        return false;
    };

    for &seg in middle {
        if seg.is_empty() {
            continue;
        }
        let Some(pos) = remaining.find(seg) else {
            return false;
        };
        let Some(rest) = remaining.get(pos + seg.len()..) else {
            return false;
        };
        remaining = rest;
    }
    true
}

fn parse_http_target(url_str: &str) -> Option<(Url, String)> {
    let parsed = Url::parse(url_str.trim()).ok()?;
    // Restrict injection matching to HTTP(S) URLs to prevent *://*/* or ruleless scripts firing on internal schemes.
    if !matches!(parsed.scheme(), "http" | "https") {
        return None;
    }
    let host = parsed.host_str()?;
    if host.is_empty() {
        return None;
    }
    let target_path_query = match parsed.query() {
        Some(q) => format!("{}?{}", parsed.path(), q),
        None => parsed.path().to_string(),
    };
    Some((parsed, target_path_query))
}

fn match_parsed_url(scheme: &str, host: &str, target_path_query: &str, pattern: &str) -> bool {
    let pat = pattern.trim();
    let Some((scheme_pat, rest)) = pat.split_once("://") else {
        return false;
    };
    if scheme_pat.trim().is_empty() || rest.trim().is_empty() || rest.contains("://") {
        return false;
    }

    let Some((host_pat, raw_path_pat)) = rest.split_once('/') else {
        return false;
    };
    if host_pat.is_empty() || host_pat.ends_with(".*") {
        return false;
    }

    if scheme_pat != "*" && !scheme_pat.eq_ignore_ascii_case(scheme) {
        return false;
    }
    if !host_matches(host, host_pat) {
        return false;
    }

    let path_pat = format!("/{raw_path_pat}");
    wildcard_match(target_path_query, &path_pat)
}

fn match_userscript_url_ref(url_str: &str, pattern: &str) -> bool {
    let Some((parsed, target_path_query)) = parse_http_target(url_str) else {
        return false;
    };
    let Some(host) = parsed.host_str() else {
        return false;
    };
    match_parsed_url(parsed.scheme(), host, &target_path_query, pattern)
}

/// Matches an HTTP(S) target URL against a `@match`/`@include`/`@exclude` pattern without regexes.
#[uniffi::export]
pub fn match_userscript_url(url_str: String, pattern: String) -> bool {
    match_userscript_url_ref(&url_str, &pattern)
}

/// Selects compatible scripts matching `run_at` and `page_url` (`@match` overrides `@include`; `@exclude` rejects).
#[uniffi::export]
pub fn select_matching_scripts(
    scripts: Vec<UserScriptRecord>,
    page_url: String,
    run_at: UserScriptRunAt,
) -> Vec<UserScriptRecord> {
    let Some((parsed, target_path_query)) = parse_http_target(&page_url) else {
        return Vec::new();
    };
    let scheme = parsed.scheme();
    let Some(host) = parsed.host_str() else {
        return Vec::new();
    };

    scripts
        .into_iter()
        .filter(|s| {
            if s.run_at != run_at || !s.is_compatible || !validate_compatibility_ref(&s.headers) {
                return false;
            }
            let matches = collect_non_empty_header_values(&s.headers, "@match");
            let includes = collect_non_empty_header_values(&s.headers, "@include");
            let excludes = collect_non_empty_header_values(&s.headers, "@exclude");

            let included = if !matches.is_empty() {
                matches
                    .iter()
                    .any(|pat| match_parsed_url(scheme, host, &target_path_query, pat))
            } else if !includes.is_empty() {
                includes
                    .iter()
                    .any(|pat| match_parsed_url(scheme, host, &target_path_query, pat))
            } else {
                excludes.is_empty()
            };

            if !included {
                return false;
            }
            !excludes
                .iter()
                .any(|pat| match_parsed_url(scheme, host, &target_path_query, pat))
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_userscript_extracts_metadata_icon_priority_run_at_and_roundtrips() {
        let src = "\
// ==UserScript==\r\n\
// @name       Dark   Mode: Pro?\r\n\
// @version    1.0\r\n\
// @run-at     document-start\r\n\
// @match      https://*.example.com/*\r\n\
// @match      https://example.org/app/*\r\n\
// @noframes\r\n\
// @icon       https://example.com/icon.png\r\n\
// @icon64URL  https://example.com/icon64.png\r\n\
// @grant      none\r\n\
// ==/UserScript==\r\n\
\r\n\
console.log('ready');\r\n";

        let parsed = parse_userscript(src.into(), None).expect("valid script");
        assert_eq!(parsed.display_name, "Dark Mode: Pro?");
        assert_eq!(parsed.file_name, "Dark Mode Pro.user.js");
        assert_eq!(parsed.run_at, UserScriptRunAt::DocumentStart);
        assert_eq!(
            parsed.icon_url.as_deref(),
            Some("https://example.com/icon64.png")
        );
        assert!(parsed.is_compatible);
        assert_eq!(parsed.script, "console.log('ready');");

        let serialized = serialize_userscript(parsed.clone());
        assert!(serialized.starts_with("// ==UserScript==\n"));
        assert!(serialized.contains("// @noframes\n"));
        let reparsed =
            parse_userscript(serialized, Some(parsed.file_name.clone())).expect("roundtrip");
        assert_eq!(reparsed.display_name, parsed.display_name);
        assert_eq!(reparsed.run_at, parsed.run_at);
        assert_eq!(reparsed.icon_url, parsed.icon_url);
        assert_eq!(reparsed.script, parsed.script);
        assert_eq!(reparsed.headers.len(), parsed.headers.len());
    }

    #[test]
    fn parse_userscript_handles_bom_empty_sanitized_name_plain_js_and_errors() {
        // Review Focus #5: UTF-8 BOM, CRLF, tight //@name, empty sanitized name fallback
        let bom_src = "\u{feff}// ==UserScript==\r\n//@name ??? / ***\r\n// @run-at DOCUMENT_END\r\n// ==/UserScript==\r\nconsole.log(1);";
        let rec = parse_userscript(bom_src.into(), None).expect("bom script parses");
        assert!(rec.file_name.ends_with(".user.js"));
        assert_eq!(rec.file_name.len(), 8 + ".user.js".len());
        assert_eq!(rec.run_at, UserScriptRunAt::DocumentEnd);

        // Plain JS without header block
        let plain =
            parse_userscript("alert(1);".into(), Some("custom.js".into())).expect("plain js");
        assert_eq!(plain.display_name, "custom");
        assert!(plain.headers.is_empty());
        assert_eq!(plain.run_at, UserScriptRunAt::DocumentIdle);
        assert!(plain.is_compatible);

        // Errors
        assert!(matches!(
            parse_userscript("   \n ".into(), None),
            Err(LiteBoxCoreError::ParseError { .. })
        ));
        assert!(matches!(
            parse_userscript(
                "// ==UserScript==\n// @name Broken\nconsole.log(1);".into(),
                None
            ),
            Err(LiteBoxCoreError::ParseError { .. })
        ));
    }

    #[test]
    fn validate_compatibility_rejects_require_and_non_none_grant() {
        let req = parse_userscript(
            "// ==UserScript==\n// @name A\n// @require https://cdn/a.js\n// ==/UserScript==\n1;"
                .into(),
            None,
        )
        .expect("parses");
        assert!(!req.is_compatible);

        let grant = parse_userscript(
            "// ==UserScript==\n// @name B\n// @grant GM_xmlhttpRequest\n// ==/UserScript==\n1;"
                .into(),
            None,
        )
        .expect("parses");
        assert!(!grant.is_compatible);
    }

    #[test]
    fn match_userscript_url_enforces_wildcards_http_only_and_no_overlap() {
        assert!(match_userscript_url(
            "https://example.com/".into(),
            "*://*/*".into()
        ));
        assert!(match_userscript_url(
            "https://example.com/a/b?k=v".into(),
            "https://*.example.com/a/*?k=*".into()
        ));
        assert!(match_userscript_url(
            "https://sub.example.com/a".into(),
            "https://*.example.com/*".into()
        ));
        assert!(!match_userscript_url(
            "https://notexample.com/a".into(),
            "https://*.example.com/*".into()
        ));
        assert!(!match_userscript_url(
            "https://example.com/a".into(),
            "https://example.*/*".into()
        ));
        assert!(!match_userscript_url(
            "https://example.com/a".into(),
            "https://example.com".into()
        ));
        assert!(!match_userscript_url(
            "https://example.com/a".into(),
            "https://a://b/c".into()
        ));

        // HTTP(S)-only security boundary
        assert!(!match_userscript_url(
            "file:///etc/hosts".into(),
            "*://*/*".into()
        ));
        assert!(!match_userscript_url(
            "content://com.litebox/doc".into(),
            "*://*/*".into()
        ));
        assert!(!match_userscript_url(
            "chrome://settings/".into(),
            "*://*/*".into()
        ));
        assert!(!match_userscript_url(
            "ftp://example.com/a".into(),
            "*://*/*".into()
        ));

        // Review Focus #3: non-overlapping prefix/suffix and multi-wildcard linear check
        assert!(match_userscript_url(
            "https://example.com/a".into(),
            "https://example.com/*a".into()
        ));
        assert!(!match_userscript_url(
            "https://example.com/a".into(),
            "https://example.com/a*a".into()
        ));
        assert!(match_userscript_url(
            "https://example.com/aa".into(),
            "https://example.com/a*a".into()
        ));
        let long_path = format!("https://example.com/{}", "a".repeat(2000));
        assert!(!match_userscript_url(
            long_path,
            "https://example.com/*a*a*a*a*a*b".into()
        ));
    }

    #[test]
    fn select_matching_scripts_applies_run_at_precedence_exclude_and_runtime_compatibility() {
        let match_overrides_include = parse_userscript(
            "// ==UserScript==\n// @name M\n// @run-at DOCUMENT_START\n// @match https://a.com/*\n// @include https://b.com/*\n// ==/UserScript==\n1;".into(),
            None,
        ).expect("ok");
        let include_only = parse_userscript(
            "// ==UserScript==\n// @name I\n// @run-at DOCUMENT_START\n// @include https://b.com/*\n// @exclude https://b.com/admin/*\n// ==/UserScript==\n2;".into(),
            None,
        ).expect("ok");
        let match_all = parse_userscript(
            "// ==UserScript==\n// @name All\n// @run-at DOCUMENT_START\n// ==/UserScript==\n3;"
                .into(),
            None,
        )
        .expect("ok");
        let exclude_only = parse_userscript(
            "// ==UserScript==\n// @name ExOnly\n// @run-at DOCUMENT_START\n// @exclude https://evil.com/*\n// ==/UserScript==\n4;".into(),
            None,
        ).expect("ok");
        let mut tampered = parse_userscript(
            "// ==UserScript==\n// @name Bad\n// @run-at DOCUMENT_START\n// @grant GM_setValue\n// ==/UserScript==\n5;".into(),
            None,
        ).expect("ok");
        tampered.is_compatible = true; // Simulate tampered record where headers are incompatible

        let scripts = vec![
            match_overrides_include,
            include_only,
            match_all,
            exclude_only,
            tampered,
        ];

        let on_b = select_matching_scripts(
            scripts.clone(),
            "https://b.com/home".into(),
            UserScriptRunAt::DocumentStart,
        );
        let names_b: Vec<&str> = on_b.iter().map(|s| s.display_name.as_str()).collect();
        assert_eq!(names_b, vec!["I", "All"]);

        let on_b_admin = select_matching_scripts(
            scripts.clone(),
            "https://b.com/admin/panel".into(),
            UserScriptRunAt::DocumentStart,
        );
        let names_admin: Vec<&str> = on_b_admin.iter().map(|s| s.display_name.as_str()).collect();
        assert_eq!(names_admin, vec!["All"]);

        let on_idle = select_matching_scripts(
            scripts,
            "https://b.com/home".into(),
            UserScriptRunAt::DocumentIdle,
        );
        assert!(on_idle.is_empty());
    }

    #[test]
    fn select_matching_scripts_enforces_http_https_boundary_for_ruleless_and_plain_scripts() {
        let ruleless = parse_userscript(
            "// ==UserScript==\n// @name All\n// ==/UserScript==\n1;".into(),
            None,
        )
        .expect("ok");
        let plain_js =
            parse_userscript("console.log('plain');".into(), Some("plain.js".into())).expect("ok");
        let scripts = vec![ruleless, plain_js];

        for allowed_url in ["https://example.com/", "http://example.com/"] {
            let matched = select_matching_scripts(
                scripts.clone(),
                allowed_url.into(),
                UserScriptRunAt::DocumentIdle,
            );
            let names: Vec<&str> = matched.iter().map(|s| s.display_name.as_str()).collect();
            assert_eq!(names, vec!["All", "plain"], "failed for {allowed_url}");
        }

        for disallowed_url in [
            "about:blank",
            "file:///etc/hosts",
            "content://com.litebox/doc",
            "chrome://settings/",
            "not a url",
            "https://",
        ] {
            let matched = select_matching_scripts(
                scripts.clone(),
                disallowed_url.into(),
                UserScriptRunAt::DocumentIdle,
            );
            assert!(
                matched.is_empty(),
                "expected no scripts on {disallowed_url}, got {}",
                matched.len()
            );
        }
    }

    #[test]
    fn parse_and_match_edge_cases_cover_icon_priority_extensions_and_grants() {
        // Icon priority chain: @icon64URL > @icon64 > @iconURL > @icon > @defaulticon
        let with_icon64 = parse_userscript(
            "// ==UserScript==\n// @defaulticon https://e/5.png\n// @icon https://e/4.png\n// @iconURL https://e/3.png\n// @icon64 https://e/2.png\n// ==/UserScript==\n1;".into(),
            Some("MyScript.USER.JS".into()),
        ).expect("ok");
        assert_eq!(with_icon64.icon_url.as_deref(), Some("https://e/2.png"));
        assert_eq!(with_icon64.display_name, "MyScript");

        let with_default_icon = parse_userscript(
            "// ==UserScript==\n// @defaulticon https://e/5.png\n// @run-at document-end\n// ==/UserScript==\n1;".into(),
            Some("Helper.ES".into()),
        ).expect("ok");
        assert_eq!(
            with_default_icon.icon_url.as_deref(),
            Some("https://e/5.png")
        );
        assert_eq!(with_default_icon.display_name, "Helper");
        assert_eq!(with_default_icon.run_at, UserScriptRunAt::DocumentEnd);

        // Blank @require is tolerated; blank @grant (not "none") is rejected
        assert!(validate_userscript_compatibility(vec![
            UserScriptHeaderEntry {
                key: "@require".into(),
                values: vec!["   ".into()],
            },
            UserScriptHeaderEntry {
                key: "@grant".into(),
                values: vec![" none ".into()],
            },
        ]));
        assert!(!validate_userscript_compatibility(vec![
            UserScriptHeaderEntry {
                key: "@grant".into(),
                values: vec!["".into()],
            },
        ]));

        // Wildcard subdomain matches bare apex domain and exact path without '*'
        assert!(match_userscript_url(
            "https://Example.COM/exact".into(),
            "HTTPS://*.example.com/exact".into()
        ));
        assert!(!match_userscript_url(
            "https://example.com/exact/extra".into(),
            "https://*.example.com/exact".into()
        ));
        assert!(!match_userscript_url(
            "https://example.com/a".into(),
            "https://*./a".into()
        ));
    }
}
