use std::sync::OnceLock;

use regex::Regex;
use scraper::{Html, Selector};
use serde_json::Value;
use url::Url;

use crate::error::LiteBoxCoreError;
use crate::utils::parse_icon_size;

use super::dom::{resolve_http_url, DomTree};
use super::{PageMetadata, WebManifestResult};

fn sel_link() -> Option<&'static Selector> {
    static SEL: OnceLock<Option<Selector>> = OnceLock::new();
    SEL.get_or_init(|| Selector::parse("link").ok()).as_ref()
}

fn sel_meta() -> Option<&'static Selector> {
    static SEL: OnceLock<Option<Selector>> = OnceLock::new();
    SEL.get_or_init(|| Selector::parse("meta").ok()).as_ref()
}

fn sel_h1() -> Option<&'static Selector> {
    static SEL: OnceLock<Option<Selector>> = OnceLock::new();
    SEL.get_or_init(|| Selector::parse("h1").ok()).as_ref()
}

fn sel_h1_h2() -> Option<&'static Selector> {
    static SEL: OnceLock<Option<Selector>> = OnceLock::new();
    SEL.get_or_init(|| Selector::parse("h1, h2").ok()).as_ref()
}

fn sel_title() -> Option<&'static Selector> {
    static SEL: OnceLock<Option<Selector>> = OnceLock::new();
    SEL.get_or_init(|| Selector::parse("title").ok()).as_ref()
}

fn sel_id_title() -> Option<&'static Selector> {
    static SEL: OnceLock<Option<Selector>> = OnceLock::new();
    SEL.get_or_init(|| Selector::parse("#title").ok()).as_ref()
}

fn title_separator_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r" [|\-/>»] ").expect("valid static regex"))
}

fn resolve_http_url_opt(base: Option<&Url>, raw: &str) -> Option<String> {
    if let Some(base_url) = base {
        return resolve_http_url(base_url, raw);
    }
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let parsed = Url::parse(trimmed).ok()?;
    if matches!(parsed.scheme(), "http" | "https") && parsed.has_host() {
        Some(parsed.into())
    } else {
        None
    }
}

fn rel_has_token(rel: Option<&str>, token: &str) -> bool {
    rel.is_some_and(|val| {
        val.split_whitespace()
            .any(|part| part.eq_ignore_ascii_case(token))
    })
}

fn first_selector_text(doc: &Html, selector: Option<&Selector>) -> Option<String> {
    let sel = selector?;
    for el in doc.select(sel) {
        let joined: String = el.text().collect::<Vec<_>>().join(" ");
        let collapsed = DomTree::collapse_whitespace(&joined);
        if !collapsed.is_empty() {
            return Some(collapsed);
        }
    }
    None
}

fn meta_content(doc: &Html, attr_key: &str, attr_value: &str) -> Option<String> {
    let sel = sel_meta()?;
    for el in doc.select(sel) {
        let matches_key = el
            .value()
            .attr(attr_key)
            .is_some_and(|v| v.trim().eq_ignore_ascii_case(attr_value));
        if matches_key {
            if let Some(content) = el.value().attr("content") {
                let trimmed = content.trim();
                if !trimmed.is_empty() {
                    return Some(trimmed.to_string());
                }
            }
        }
    }
    None
}

fn push_unique(vec: &mut Vec<String>, item: String) {
    if !vec.iter().any(|existing| existing == &item) {
        vec.push(item);
    }
}

fn trim_trailing_pipe_site_suffix(title: &str) -> String {
    let mut char_len = 0usize;
    let mut last_pipe_idx = None;
    for (idx, c) in title.chars().enumerate() {
        char_len += 1;
        if c == '|' {
            last_pipe_idx = Some(idx);
        }
    }
    if let Some(pipe_idx) = last_pipe_idx {
        if pipe_idx > char_len / 2 {
            let prefix: String = title.chars().take(pipe_idx).collect();
            let trimmed = prefix.trim();
            if !trimmed.is_empty() {
                return trimmed.to_string();
            }
        }
    }
    title.to_string()
}

fn favicon_rel_priority(rel: Option<&str>) -> u8 {
    if rel_has_token(rel, "apple-touch-icon") {
        3
    } else if rel_has_token(rel, "apple-touch-icon-precomposed") {
        2
    } else if rel_has_token(rel, "icon") {
        1
    } else {
        0
    }
}

fn extract_best_favicon_url_opt(doc: &Html, base_url: Option<&Url>) -> Option<String> {
    let mut best: Option<(u32, u8, String)> = None;

    if let Some(link_sel) = sel_link() {
        for el in doc.select(link_sel) {
            let priority = favicon_rel_priority(el.value().attr("rel"));
            if priority == 0 {
                continue;
            }
            let Some(raw_href) = el.value().attr("href") else {
                continue;
            };
            let Some(resolved) = resolve_http_url_opt(base_url, raw_href) else {
                continue;
            };
            let size = parse_icon_size(el.value().attr("sizes").map(str::to_string));
            let rank = (size, priority);
            if best
                .as_ref()
                .is_none_or(|(best_size, best_prio, _)| rank > (*best_size, *best_prio))
            {
                best = Some((size, priority, resolved));
            }
        }
    }

    if let Some((_, _, url)) = best {
        return Some(url);
    }

    base_url
        .filter(|u| matches!(u.scheme(), "http" | "https") && u.has_host())
        .and_then(|u| u.join("/favicon.ico").ok())
        .map(Into::into)
}

pub(super) fn extract_best_favicon_url(doc: &Html, base_url: &Url) -> Option<String> {
    extract_best_favicon_url_opt(doc, Some(base_url))
}

pub(super) fn extract_page_metadata_impl(html: &str, base_url: &str) -> PageMetadata {
    let doc = Html::parse_document(html);
    let parsed_base = Url::parse(base_url.trim()).ok();

    let mut canonical_url = None;
    let mut rss_feed_urls = Vec::new();
    let mut atom_feed_urls = Vec::new();
    let mut manifest_url = None;

    if let Some(link_sel) = sel_link() {
        for el in doc.select(link_sel) {
            let rel = el.value().attr("rel");
            let href = el.value().attr("href");
            if canonical_url.is_none() && rel_has_token(rel, "canonical") {
                if let Some(raw) = href {
                    canonical_url = resolve_http_url_opt(parsed_base.as_ref(), raw);
                }
            }
            if manifest_url.is_none() && rel_has_token(rel, "manifest") {
                if let Some(raw) = href {
                    manifest_url = resolve_http_url_opt(parsed_base.as_ref(), raw);
                }
            }
            if let Some(link_type) = el.value().attr("type") {
                let mime = link_type.split(';').next().unwrap_or("").trim();
                if mime.eq_ignore_ascii_case("application/rss+xml") {
                    if let Some(raw) = href {
                        if let Some(resolved) = resolve_http_url_opt(parsed_base.as_ref(), raw) {
                            push_unique(&mut rss_feed_urls, resolved);
                        }
                    }
                } else if mime.eq_ignore_ascii_case("application/atom+xml") {
                    if let Some(raw) = href {
                        if let Some(resolved) = resolve_http_url_opt(parsed_base.as_ref(), raw) {
                            push_unique(&mut atom_feed_urls, resolved);
                        }
                    }
                }
            }
        }
    }

    if canonical_url.is_none() {
        canonical_url = parsed_base
            .as_ref()
            .filter(|u| matches!(u.scheme(), "http" | "https") && u.has_host())
            .map(|u| u.as_str().to_string());
    }

    let title = first_selector_text(&doc, sel_h1())
        .or_else(|| first_selector_text(&doc, sel_title()))
        .or_else(|| meta_content(&doc, "name", "title"))
        .or_else(|| meta_content(&doc, "property", "og:title"))
        .or_else(|| meta_content(&doc, "name", "twitter:title"))
        .map(|t| trim_trailing_pipe_site_suffix(&t));

    let description = meta_content(&doc, "name", "description")
        .or_else(|| meta_content(&doc, "property", "og:description"))
        .or_else(|| meta_content(&doc, "name", "twitter:description"));

    let site_name = meta_content(&doc, "property", "og:site_name")
        .or_else(|| meta_content(&doc, "name", "application-name"));

    let theme_color_hex = meta_content(&doc, "name", "theme-color");

    let published_at = meta_content(&doc, "itemprop", "dateCreated")
        .or_else(|| meta_content(&doc, "property", "article:published_time"));

    let favicon_url = extract_best_favicon_url_opt(&doc, parsed_base.as_ref());

    PageMetadata {
        title,
        description,
        site_name,
        theme_color_hex,
        published_at,
        canonical_url,
        favicon_url,
        rss_feed_urls,
        atom_feed_urls,
        manifest_url,
    }
}

pub(super) fn extract_article_title(doc: &Html, base_url: &Url) -> String {
    let orig_title = first_selector_text(doc, sel_title())
        .or_else(|| first_selector_text(doc, sel_id_title()))
        .unwrap_or_default();

    let h1s: Vec<String> = sel_h1()
        .into_iter()
        .flat_map(|sel| doc.select(sel))
        .map(|el| {
            let joined = el.text().collect::<Vec<_>>().join(" ");
            DomTree::collapse_whitespace(&joined)
        })
        .filter(|s| !s.is_empty())
        .collect();

    let headings: Vec<String> = sel_h1_h2()
        .into_iter()
        .flat_map(|sel| doc.select(sel))
        .map(|el| {
            let joined = el.text().collect::<Vec<_>>().join(" ");
            DomTree::collapse_whitespace(&joined)
        })
        .filter(|s| !s.is_empty())
        .collect();

    let mut cur_title = orig_title.clone();
    if !cur_title.is_empty() {
        let sep_re = title_separator_re();
        let mut hierarchical_separators = false;
        if sep_re.is_match(&cur_title) {
            hierarchical_separators =
                cur_title.contains(" / ") || cur_title.contains(" > ") || cur_title.contains(" » ");
            let last_match = sep_re.find_iter(&cur_title).last();
            if let Some(m) = last_match {
                let candidate = cur_title.get(..m.start()).unwrap_or("").trim();
                if candidate.split_whitespace().count() >= 3 {
                    cur_title = candidate.to_string();
                } else if let Some(first_m) = sep_re.find(&cur_title) {
                    let after = cur_title.get(first_m.end()..).unwrap_or("").trim();
                    if !after.is_empty() {
                        cur_title = after.to_string();
                    }
                }
            }
        } else if cur_title.contains(": ") && !headings.iter().any(|h| h == &cur_title) {
            if let Some((_, after_last)) = cur_title.rsplit_once(": ") {
                let trimmed = after_last.trim();
                if trimmed.split_whitespace().count() >= 3 {
                    cur_title = trimmed.to_string();
                } else if let Some((_, after_first)) = cur_title.split_once(": ") {
                    let trimmed_first = after_first.trim();
                    if trimmed_first.split_whitespace().count() >= 3 {
                        cur_title = trimmed_first.to_string();
                    }
                }
            }
        }

        let char_len = cur_title.chars().count();
        if (!(15..=150).contains(&char_len)
            || (!hierarchical_separators
                && cur_title.split_whitespace().count() <= 4
                && orig_title.split_whitespace().count() > 4))
            && h1s.len() == 1
        {
            if let Some(only_h1) = h1s.first() {
                return only_h1.clone();
            }
        }

        if !cur_title.is_empty() {
            return cur_title;
        }
    }

    meta_content(doc, "property", "og:title")
        .or_else(|| meta_content(doc, "name", "twitter:title"))
        .or_else(|| h1s.into_iter().next())
        .or_else(|| base_url.host_str().map(str::to_string))
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "Untitled".to_string())
}

pub(super) fn extract_banner_image_url(doc: &Html, base_url: &Url) -> Option<String> {
    meta_content(doc, "property", "og:image")
        .or_else(|| meta_content(doc, "name", "twitter:image"))
        .or_else(|| meta_content(doc, "property", "twitter:image"))
        .and_then(|raw| resolve_http_url(base_url, &raw))
}

pub(super) fn extract_author_meta(doc: &Html) -> Option<String> {
    meta_content(doc, "name", "author").or_else(|| meta_content(doc, "property", "author"))
}

fn non_empty_json_str(map: &serde_json::Map<String, Value>, key: &str) -> Option<String> {
    map.get(key)
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

pub(super) fn parse_web_manifest_impl(
    manifest_json: &str,
    manifest_url: &str,
) -> Result<WebManifestResult, LiteBoxCoreError> {
    let base = Url::parse(manifest_url.trim()).map_err(|e| LiteBoxCoreError::InvalidUrl {
        reason: format!("invalid manifest URL: {e}"),
    })?;
    if !matches!(base.scheme(), "http" | "https") || !base.has_host() {
        return Err(LiteBoxCoreError::InvalidUrl {
            reason: format!("manifest URL must use http or https: {}", base.scheme()),
        });
    }

    let parsed: Value =
        serde_json::from_str(manifest_json).map_err(|e| LiteBoxCoreError::InvalidManifest {
            reason: format!("invalid JSON manifest: {e}"),
        })?;
    let Some(obj) = parsed.as_object() else {
        return Err(LiteBoxCoreError::InvalidManifest {
            reason: "web manifest root must be a JSON object".to_string(),
        });
    };

    let name = non_empty_json_str(obj, "name").or_else(|| non_empty_json_str(obj, "short_name"));
    let theme_color_hex = non_empty_json_str(obj, "theme_color");
    let background_color_hex = non_empty_json_str(obj, "background_color");
    let lang = non_empty_json_str(obj, "lang");
    let display = non_empty_json_str(obj, "display");
    let orientation = non_empty_json_str(obj, "orientation");

    let mut best_icon: Option<(u32, String)> = None;
    if let Some(icons) = obj.get("icons").and_then(Value::as_array) {
        for icon in icons {
            let Some(icon_obj) = icon.as_object() else {
                continue;
            };
            let Some(raw_src) = icon_obj.get("src").and_then(Value::as_str) else {
                continue;
            };
            let Some(resolved_src) = resolve_http_url(&base, raw_src) else {
                continue;
            };
            let sizes = icon_obj
                .get("sizes")
                .and_then(Value::as_str)
                .map(str::to_string);
            let score = parse_icon_size(sizes);
            if best_icon
                .as_ref()
                .is_none_or(|(best_score, _)| score > *best_score)
            {
                best_icon = Some((score, resolved_src));
            }
        }
    }

    Ok(WebManifestResult {
        name,
        theme_color_hex,
        background_color_hex,
        lang,
        display,
        orientation,
        best_icon_url: best_icon.map(|(_, url)| url),
    })
}
