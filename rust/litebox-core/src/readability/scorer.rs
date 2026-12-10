use std::collections::HashSet;
use std::sync::OnceLock;

use regex::Regex;
use url::Url;

use super::dom::{resolve_http_url, DomElement, DomTree, NodeId, NodeKind};

const MIN_GOOD_ARTICLE_CHARS: usize = 500;

const LAZY_IMAGE_ATTRS: [&str; 7] = [
    "data-src",
    "data-original",
    "data-actualsrc",
    "data-lazy-src",
    "data-delayed-url",
    "data-li-src",
    "data-pagespeed-lazy-src",
];

const PRESENTATIONAL_ATTRS: [&str; 10] = [
    "style",
    "align",
    "border",
    "width",
    "height",
    "cellpadding",
    "cellspacing",
    "valign",
    "bgcolor",
    "background",
];

const BLOCK_DESCENDANT_TAGS: [&str; 11] = [
    "a",
    "blockquote",
    "dl",
    "div",
    "img",
    "ol",
    "p",
    "pre",
    "table",
    "ul",
    "select",
];

#[derive(Debug, Clone, Copy)]
struct ScoringFlags {
    strip_unlikelys: bool,
    use_weight_classes: bool,
    clean_conditionally: bool,
}

const PASSES: [ScoringFlags; 3] = [
    ScoringFlags {
        strip_unlikelys: true,
        use_weight_classes: true,
        clean_conditionally: true,
    },
    ScoringFlags {
        strip_unlikelys: false,
        use_weight_classes: true,
        clean_conditionally: true,
    },
    ScoringFlags {
        strip_unlikelys: false,
        use_weight_classes: false,
        clean_conditionally: false,
    },
];

pub(super) struct ScoredArticle {
    pub tree: DomTree,
    pub root: NodeId,
    pub byline: Option<String>,
}

fn byline_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)byline|author|dateline|writtenby|p-author").expect("valid static regex")
    })
}

fn unlikely_candidates_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(
            r"(?i)banner|breadcrumbs|combx|comment|community|cover-wrap|disqus|extra|foot|header|legends|menu|related|remark|replies|rss|shoutbox|sidebar|skyscraper|social|sponsor|supplemental|ad-break|agegate|pagination|pager|popup|yom-remote",
        )
        .expect("valid static regex")
    })
}

fn ok_maybe_candidate_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)and|article|body|column|main|shadow").expect("valid static regex")
    })
}

fn positive_class_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(
            r"(?i)article|body|content|entry|hentry|h-entry|main|page|pagination|post|text|blog|story",
        )
        .expect("valid static regex")
    })
}

fn negative_class_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(
            r"(?i)hidden|^hid$|hid$|hid-|combx|comment|com-|contact|foot|footer|footnote|masthead|media|meta|outbrain|promo|related|scroll|share|shoutbox|sidebar|skyscraper|sponsor|shopping|tags|tool|widget",
        )
        .expect("valid static regex")
    })
}

fn sentence_end_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"\.( |$)").expect("valid static regex"))
}

// 3-pass Readability scoring loop keeping best >= 500-char or longest result.
pub(super) fn score_and_clean(
    precleaned: &DomTree,
    base_url: &Url,
    article_title: &str,
) -> Option<ScoredArticle> {
    let mut best: Option<(usize, ScoredArticle)> = None;

    for flags in PASSES {
        let tree = precleaned.clone();
        if let Some(candidate) = run_pass(tree, base_url, article_title, flags) {
            let char_len = candidate.tree.inner_text(candidate.root).chars().count();
            if char_len >= MIN_GOOD_ARTICLE_CHARS {
                return Some(candidate);
            }
            if best
                .as_ref()
                .is_none_or(|(best_len, _)| char_len > *best_len)
            {
                best = Some((char_len, candidate));
            }
        }
    }

    best.map(|(_, article)| article)
}

fn run_pass(
    mut tree: DomTree,
    base_url: &Url,
    article_title: &str,
    flags: ScoringFlags,
) -> Option<ScoredArticle> {
    let body_id = tree.body().unwrap_or_else(|| tree.root());
    let byline = prepare_nodes_and_extract_byline(&mut tree, body_id, flags.strip_unlikelys);

    let mut scores: Vec<Option<f64>> = vec![None; tree.node_count()];
    let mut candidates: Vec<NodeId> = Vec::new();
    score_paragraphs(
        &tree,
        body_id,
        flags.use_weight_classes,
        &mut scores,
        &mut candidates,
    );

    for &cand_id in &candidates {
        let ld = tree.link_density(cand_id);
        if let Some(Some(score)) = scores.get_mut(cand_id) {
            *score *= 1.0 - ld;
        }
    }

    let mut top_candidates: Vec<(NodeId, f64)> = candidates
        .iter()
        .filter_map(|&id| scores.get(id).and_then(|s| *s).map(|score| (id, score)))
        .collect();
    top_candidates.sort_by(|a, b| b.1.total_cmp(&a.1));
    top_candidates.truncate(5);

    let article_content = tree.alloc_node(NodeKind::Element(DomElement {
        tag: "div".to_string(),
        attrs: Vec::new(),
    }));

    if let Some(&(top_id, top_score)) = top_candidates.first().filter(|&&(id, _)| id != body_id) {
        let parent_id = tree.node(top_id).and_then(|n| n.parent).unwrap_or(body_id);
        let siblings = tree.children(parent_id);
        let sibling_threshold = 10.0_f64.max(top_score * 0.2);
        let top_class = tree
            .attr(top_id, "class")
            .map(|c| c.trim().to_string())
            .unwrap_or_default();

        for sib_id in siblings {
            let mut append = sib_id == top_id;
            if !append {
                if let Some(sib_el) = tree.element(sib_id) {
                    let sib_class = sib_el.attr("class").map(str::trim).unwrap_or("");
                    let class_bonus = if !top_class.is_empty() && sib_class == top_class {
                        top_score * 0.2
                    } else {
                        0.0
                    };
                    let sib_score = scores.get(sib_id).and_then(|s| *s);
                    if sib_score.is_some_and(|s| s + class_bonus >= sibling_threshold) {
                        append = true;
                    } else if sib_el.tag == "p" {
                        let ld = tree.link_density(sib_id);
                        let text = tree.inner_text(sib_id);
                        let len = text.chars().count();
                        if (len > 80 && ld < 0.25)
                            || (len > 0
                                && len <= 80
                                && ld == 0.0
                                && sentence_end_re().is_match(&text))
                        {
                            append = true;
                        }
                    }
                }
            }
            if append {
                tree.detach(sib_id);
                tree.append_child(article_content, sib_id);
            }
        }
    } else {
        for child_id in tree.children(body_id) {
            tree.detach(child_id);
            tree.append_child(article_content, child_id);
        }
    }

    // Attach container to body_id so DomTree::element(article_content) succeeds in post-clean.
    tree.append_child(body_id, article_content);
    prep_article(
        &mut tree,
        article_content,
        base_url,
        article_title,
        flags,
        &scores,
    );

    Some(ScoredArticle {
        tree,
        root: article_content,
        byline,
    })
}

fn prepare_nodes_and_extract_byline(
    tree: &mut DomTree,
    body_id: NodeId,
    strip_unlikelys: bool,
) -> Option<String> {
    let mut byline: Option<String> = None;
    let mut stack = tree.children(body_id);
    stack.reverse();

    while let Some(id) = stack.pop() {
        let Some(el) = tree.element(id).cloned() else {
            continue;
        };

        if byline.is_none() && is_byline_candidate(&el) {
            let text = tree.inner_text(id);
            let char_len = text.chars().count();
            if (1..=99).contains(&char_len) {
                byline = Some(text);
                tree.detach(id);
                continue;
            }
        }

        if strip_unlikelys && is_unlikely_candidate(&el) {
            tree.detach(id);
            continue;
        }

        if el.tag == "div" && !has_block_descendant(tree, id) {
            tree.rename_tag(id, "p");
        }

        for child in tree.children(id).into_iter().rev() {
            stack.push(child);
        }
    }

    byline
}

fn is_byline_candidate(el: &DomElement) -> bool {
    let has_rel_author = el.attr("rel").is_some_and(|rel| {
        rel.split_whitespace()
            .any(|token| token.eq_ignore_ascii_case("author"))
    });
    if has_rel_author {
        return true;
    }
    let class_val = el.attr("class").unwrap_or("");
    let id_val = el.attr("id").unwrap_or("");
    if class_val.is_empty() && id_val.is_empty() {
        return false;
    }
    let match_str = format!("{class_val} {id_val}");
    byline_re().is_match(&match_str)
}

fn is_unlikely_candidate(el: &DomElement) -> bool {
    if matches!(el.tag.as_str(), "body" | "html" | "a") {
        return false;
    }
    let class_val = el.attr("class").unwrap_or("");
    let id_val = el.attr("id").unwrap_or("");
    if class_val.is_empty() && id_val.is_empty() {
        return false;
    }
    let match_str = format!("{class_val} {id_val}");
    unlikely_candidates_re().is_match(&match_str) && !ok_maybe_candidate_re().is_match(&match_str)
}

fn has_block_descendant(tree: &DomTree, root_id: NodeId) -> bool {
    let mut stack = tree.children(root_id);
    while let Some(id) = stack.pop() {
        if let Some(el) = tree.element(id) {
            if BLOCK_DESCENDANT_TAGS.contains(&el.tag.as_str()) {
                return true;
            }
        }
        for child in tree.children(id) {
            stack.push(child);
        }
    }
    false
}

fn initialize_node_score(tree: &DomTree, id: NodeId, use_weight_classes: bool) -> f64 {
    let Some(el) = tree.element(id) else {
        return 0.0;
    };
    let tag_weight = match el.tag.as_str() {
        "div" => 5.0,
        "pre" | "td" | "blockquote" => 3.0,
        "address" | "ol" | "ul" | "dl" | "dd" | "dt" | "li" | "form" => -3.0,
        "h1" | "h2" | "h3" | "h4" | "h5" | "h6" | "th" => -5.0,
        _ => 0.0,
    };
    let class_weight = if use_weight_classes {
        get_class_weight(el)
    } else {
        0.0
    };
    tag_weight + class_weight
}

fn get_class_weight(el: &DomElement) -> f64 {
    let mut weight = 0.0;
    if let Some(cls) = el.attr("class").filter(|s| !s.trim().is_empty()) {
        if negative_class_re().is_match(cls) {
            weight -= 25.0;
        }
        if positive_class_re().is_match(cls) {
            weight += 25.0;
        }
    }
    if let Some(id_attr) = el.attr("id").filter(|s| !s.trim().is_empty()) {
        if negative_class_re().is_match(id_attr) {
            weight -= 25.0;
        }
        if positive_class_re().is_match(id_attr) {
            weight += 25.0;
        }
    }
    weight
}

fn score_paragraphs(
    tree: &DomTree,
    body_id: NodeId,
    use_weight_classes: bool,
    scores: &mut [Option<f64>],
    candidates: &mut Vec<NodeId>,
) {
    let mut stack = vec![body_id];
    while let Some(id) = stack.pop() {
        for child in tree.children(id).into_iter().rev() {
            stack.push(child);
        }

        let Some(el) = tree.element(id) else {
            continue;
        };
        if !matches!(
            el.tag.as_str(),
            "section" | "h2" | "h3" | "h4" | "h5" | "h6" | "p" | "td" | "pre"
        ) {
            continue;
        }

        let inner_text = tree.inner_text(id);
        let char_len = inner_text.chars().count();
        if char_len < 25 {
            continue;
        }
        let commas = inner_text.chars().filter(|&c| c == ',').count();
        let content_score = 1.0 + (commas as f64) + ((char_len / 100).min(3) as f64);

        for (level, anc_id) in tree.ancestors(id).into_iter().enumerate() {
            if level >= 3 {
                break;
            }
            let Some(anc_el) = tree.element(anc_id) else {
                break;
            };
            if anc_el.tag == "html" {
                break;
            }
            if scores.get(anc_id).is_some_and(Option::is_none) {
                let init = initialize_node_score(tree, anc_id, use_weight_classes);
                if let Some(slot) = scores.get_mut(anc_id) {
                    *slot = Some(init);
                }
                candidates.push(anc_id);
            }
            let divider = match level {
                0 => 1.0,
                1 => 2.0,
                _ => (level as f64) * 3.0,
            };
            if let Some(Some(anc_score)) = scores.get_mut(anc_id) {
                *anc_score += content_score / divider;
            }
        }
    }
}

fn prep_article(
    tree: &mut DomTree,
    article_content: NodeId,
    base_url: &Url,
    article_title: &str,
    flags: ScoringFlags,
    scores: &[Option<f64>],
) {
    let descendants = collect_descendant_elements(tree, article_content);
    for id in descendants {
        for attr in PRESENTATIONAL_ATTRS {
            tree.remove_attr(id, attr);
        }
    }

    promote_media_and_resolve_urls(tree, article_content, base_url);
    remove_noise_tags(tree, article_content);

    if flags.clean_conditionally {
        let data_tables = collect_data_tables(tree, article_content);
        let post_order = collect_post_order_elements(tree, article_content);
        for id in post_order {
            if id == article_content {
                continue;
            }
            let Some(tag) = tree.element(id).map(|e| e.tag.as_str()) else {
                continue;
            };
            if !matches!(tag, "table" | "ul" | "div") {
                continue;
            }
            if tag == "table" && data_tables.contains(&id) {
                continue;
            }
            if tree
                .ancestors(id)
                .into_iter()
                .any(|anc| data_tables.contains(&anc))
            {
                continue;
            }
            if should_clean_conditionally(tree, id, flags.use_weight_classes, scores) {
                tree.detach(id);
            }
        }
    }

    deduplicate_title_headings(tree, article_content, article_title);
}

fn collect_descendant_elements(tree: &DomTree, root_id: NodeId) -> Vec<NodeId> {
    let mut out = Vec::new();
    let mut stack = vec![root_id];
    while let Some(id) = stack.pop() {
        if tree.element(id).is_some() {
            out.push(id);
        }
        for child in tree.children(id).into_iter().rev() {
            stack.push(child);
        }
    }
    out
}

fn collect_post_order_elements(tree: &DomTree, root_id: NodeId) -> Vec<NodeId> {
    let mut out = Vec::new();
    let mut stack = vec![(root_id, false)];
    while let Some((id, visited)) = stack.pop() {
        if visited {
            if tree.element(id).is_some() {
                out.push(id);
            }
            continue;
        }
        stack.push((id, true));
        for child in tree.children(id).into_iter().rev() {
            stack.push((child, false));
        }
    }
    out
}

fn promote_media_and_resolve_urls(tree: &mut DomTree, root_id: NodeId, base_url: &Url) {
    let mut seen_img_srcs: HashSet<String> = HashSet::new();
    let ids = collect_descendant_elements(tree, root_id);

    for id in ids {
        let Some(el) = tree.element(id).cloned() else {
            continue;
        };
        if el.tag == "amp-img" {
            tree.rename_tag(id, "img");
        }
        let is_img = tree.element(id).is_some_and(|e| e.tag == "img");
        if is_img {
            let mut resolved_src = el
                .attr("src")
                .and_then(|raw| resolve_http_url(base_url, raw));
            if resolved_src.is_none() {
                for lazy_attr in LAZY_IMAGE_ATTRS {
                    if let Some(raw) = el.attr(lazy_attr) {
                        if let Some(resolved) = resolve_http_url(base_url, raw) {
                            resolved_src = Some(resolved);
                            break;
                        }
                    }
                }
            }
            match resolved_src {
                Some(valid_src) if seen_img_srcs.insert(valid_src.clone()) => {
                    tree.set_attr(id, "src", valid_src);
                }
                _ => tree.detach(id),
            }
        } else if el.tag == "a" {
            if let Some(raw_href) = el.attr("href") {
                if let Some(resolved_href) = resolve_http_url(base_url, raw_href) {
                    tree.set_attr(id, "href", resolved_href);
                } else {
                    tree.remove_attr(id, "href");
                }
            }
        }
    }
}

fn remove_noise_tags(tree: &mut DomTree, root_id: NodeId) {
    let mut to_detach = Vec::new();
    let mut stack = tree.children(root_id);
    while let Some(id) = stack.pop() {
        if let Some(el) = tree.element(id) {
            if matches!(
                el.tag.as_str(),
                "form"
                    | "fieldset"
                    | "object"
                    | "embed"
                    | "footer"
                    | "link"
                    | "share"
                    | "iframe"
                    | "input"
                    | "textarea"
                    | "select"
                    | "button"
            ) {
                to_detach.push(id);
                continue;
            }
        }
        for child in tree.children(id) {
            stack.push(child);
        }
    }
    for id in to_detach {
        tree.detach(id);
    }
}

fn collect_data_tables(tree: &DomTree, root_id: NodeId) -> HashSet<NodeId> {
    let mut data_tables = HashSet::new();
    for id in collect_descendant_elements(tree, root_id) {
        if tree.element(id).is_some_and(|e| e.tag == "table") && is_data_table(tree, id) {
            data_tables.insert(id);
        }
    }
    data_tables
}

fn is_data_table(tree: &DomTree, table_id: NodeId) -> bool {
    let Some(table_el) = tree.element(table_id) else {
        return false;
    };
    if table_el
        .attr("role")
        .is_some_and(|r| r.eq_ignore_ascii_case("presentation"))
        || table_el.attr("datatable").is_some_and(|d| d == "0")
    {
        return false;
    }

    let mut rows = 0usize;
    let mut max_cols = 0usize;
    let mut stack = tree.children(table_id);

    while let Some(id) = stack.pop() {
        let Some(el) = tree.element(id) else {
            continue;
        };
        if el.tag == "table" {
            continue;
        }
        if matches!(el.tag.as_str(), "th" | "caption") {
            return true;
        }
        if el.tag == "tr" {
            rows += 1;
            let mut cols = 0usize;
            for cell_id in tree.children(id) {
                if let Some(cell_el) = tree.element(cell_id) {
                    if matches!(cell_el.tag.as_str(), "td" | "th") {
                        let span = cell_el
                            .attr("colspan")
                            .and_then(|s| s.trim().parse::<usize>().ok())
                            .unwrap_or(1)
                            .max(1);
                        cols = cols.saturating_add(span);
                    }
                }
            }
            max_cols = max_cols.max(cols);
            if rows > 10 || max_cols > 4 {
                return true;
            }
        }
        for child in tree.children(id) {
            stack.push(child);
        }
    }

    false
}

fn should_clean_conditionally(
    tree: &DomTree,
    id: NodeId,
    use_weight_classes: bool,
    scores: &[Option<f64>],
) -> bool {
    let Some(el) = tree.element(id) else {
        return false;
    };
    let is_list = matches!(el.tag.as_str(), "ul" | "ol");
    let weight = if use_weight_classes {
        get_class_weight(el)
    } else {
        0.0
    };
    let content_score = scores.get(id).and_then(|s| *s).unwrap_or(0.0);
    if weight + content_score < 0.0 {
        return true;
    }

    let text = tree.inner_text(id);
    let commas = text.chars().filter(|&c| c == ',').count();
    if commas >= 10 {
        return false;
    }

    let mut p_count = 0usize;
    let mut img_count = 0usize;
    let mut li_count = 0usize;
    let mut has_structural = false;

    let mut stack = tree.children(id);
    while let Some(cid) = stack.pop() {
        if let Some(cel) = tree.element(cid) {
            match cel.tag.as_str() {
                "p" => p_count += 1,
                "img" => img_count += 1,
                "li" => li_count += 1,
                "h1" | "h2" | "h3" | "h4" | "h5" | "h6" | "hr" | "pre" | "blockquote" => {
                    has_structural = true;
                }
                _ => {}
            }
        }
        for child in tree.children(cid) {
            stack.push(child);
        }
    }

    let content_len = text.chars().count();
    let link_density = tree.link_density(id);
    let adjusted_li = li_count as isize - 100;

    (img_count > 1 && (p_count as f64) / (img_count as f64) < 0.5)
        || (!is_list && adjusted_li > (p_count as isize))
        || (!is_list && content_len < 25 && (img_count == 0 || img_count > 2) && !has_structural)
        || (weight < 25.0 && link_density > 0.2)
        || (weight >= 25.0 && link_density > 0.5)
}

fn deduplicate_title_headings(tree: &mut DomTree, root_id: NodeId, article_title: &str) {
    let norm_title = DomTree::collapse_whitespace(article_title);
    if norm_title.is_empty() {
        return;
    }
    let ids = collect_descendant_elements(tree, root_id);
    for id in ids {
        let Some(el) = tree.element(id) else {
            continue;
        };
        if matches!(el.tag.as_str(), "h1" | "h2" | "h3" | "h4" | "h5" | "h6") {
            let heading_text = tree.inner_text(id);
            if heading_text.eq_ignore_ascii_case(&norm_title) {
                tree.detach(id);
            }
        }
    }
}
