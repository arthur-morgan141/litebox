use url::Url;

use super::dom::{resolve_http_url, DomElement, DomTree, NodeId, NodeKind, MAX_DOM_DEPTH};
use super::{ArticleBlock, TextSpan};

#[derive(Debug, Clone, Default, PartialEq, Eq)]
struct InlineStyle {
    bold: bool,
    italic: bool,
    underline: bool,
    strikethrough: bool,
    monospace: bool,
    link_url: Option<String>,
}

#[derive(Debug, Clone, Copy)]
enum TargetKind {
    Paragraph,
    Heading(u8),
    Blockquote,
    ListItem { is_ordered: bool, ordinal: u32 },
}

// 275 WPM integer reading-time calculation.
pub(super) fn calculate_reading_time_minutes(word_count: u32) -> u32 {
    if word_count == 0 {
        return 0;
    }
    let duration_ms = u64::from(word_count).saturating_mul(60_000) / 275;
    duration_ms.div_ceil(60_000) as u32
}

// Depth-capped block walker + span coalescing.
pub(super) fn convert_to_blocks(
    tree: &DomTree,
    root: NodeId,
    base_url: &Url,
) -> (Vec<ArticleBlock>, u32, u32) {
    let mut builder = BlockBuilder {
        tree,
        base_url,
        blocks: Vec::new(),
        pending_spans: Vec::new(),
        last_was_space: true,
        target: TargetKind::Paragraph,
        list_stack: Vec::new(),
    };

    builder.walk_node(root, InlineStyle::default(), 0);
    builder.flush_pending();

    let mut word_count: u64 = 0;
    for block in &builder.blocks {
        let spans = match block {
            ArticleBlock::Text { spans, .. }
            | ArticleBlock::ListItem { spans, .. }
            | ArticleBlock::Blockquote { spans } => spans,
            ArticleBlock::Image { .. } | ArticleBlock::Divider => continue,
        };
        let mut block_text = String::new();
        for span in spans {
            block_text.push_str(&span.text);
        }
        word_count = word_count.saturating_add(block_text.split_whitespace().count() as u64);
    }

    let word_count_u32 = u32::try_from(word_count).unwrap_or(u32::MAX);
    let reading_time_minutes = calculate_reading_time_minutes(word_count_u32);
    (builder.blocks, word_count_u32, reading_time_minutes)
}

struct BlockBuilder<'a> {
    tree: &'a DomTree,
    base_url: &'a Url,
    blocks: Vec<ArticleBlock>,
    pending_spans: Vec<TextSpan>,
    last_was_space: bool,
    target: TargetKind,
    list_stack: Vec<(bool, u32)>,
}

impl BlockBuilder<'_> {
    fn walk_node(&mut self, id: NodeId, style: InlineStyle, depth: usize) {
        if depth > MAX_DOM_DEPTH {
            return;
        }
        let Some(node) = self.tree.node(id) else {
            return;
        };
        match &node.kind {
            NodeKind::Document => {
                for child in self.tree.children(id) {
                    self.walk_node(child, style.clone(), depth.saturating_add(1));
                }
            }
            NodeKind::Text(text) => {
                self.push_collapsed_text(text, &style);
            }
            NodeKind::Element(el) => self.walk_element(id, el, style, depth),
        }
    }

    fn walk_element(&mut self, id: NodeId, el: &DomElement, style: InlineStyle, depth: usize) {
        let next_depth = depth.saturating_add(1);
        match el.tag.as_str() {
            "br" => self.push_space(&style),
            "hr" => {
                self.flush_pending();
                self.blocks.push(ArticleBlock::Divider);
            }
            "img" => {
                self.flush_pending();
                self.emit_image(el);
            }
            "h1" | "h2" | "h3" | "h4" | "h5" | "h6" => {
                let level = match el.tag.as_str() {
                    "h1" => 1,
                    "h2" => 2,
                    "h3" => 3,
                    "h4" => 4,
                    "h5" => 5,
                    _ => 6,
                };
                self.flush_pending();
                let prev_target = self.target;
                self.target = TargetKind::Heading(level);
                for child in self.tree.children(id) {
                    self.walk_node(child, style.clone(), next_depth);
                }
                self.flush_pending();
                self.target = prev_target;
            }
            "pre" => {
                self.flush_pending();
                let mut pre_spans: Vec<TextSpan> = Vec::new();
                self.collect_preformatted(id, style, depth, &mut pre_spans);
                let has_content = pre_spans.iter().any(|s| !s.text.trim().is_empty());
                if has_content {
                    self.blocks.push(ArticleBlock::Text {
                        heading_level: 0,
                        is_preformatted: true,
                        spans: pre_spans,
                    });
                }
            }
            "blockquote" => {
                self.flush_pending();
                let prev_target = self.target;
                self.target = TargetKind::Blockquote;
                for child in self.tree.children(id) {
                    self.walk_node(child, style.clone(), next_depth);
                }
                self.flush_pending();
                self.target = prev_target;
            }
            "ul" | "ol" => {
                self.flush_pending();
                let prev_target = self.target;
                self.target = TargetKind::Paragraph;
                self.list_stack.push((el.tag == "ol", 0));
                for child in self.tree.children(id) {
                    self.walk_node(child, style.clone(), next_depth);
                }
                self.flush_pending();
                self.list_stack.pop();
                self.target = prev_target;
            }
            "li" => {
                self.flush_pending();
                let (is_ordered, ordinal) = if let Some((ord, count)) = self.list_stack.last_mut() {
                    *count = count.saturating_add(1);
                    (*ord, *count)
                } else {
                    (false, 1)
                };
                let prev_target = self.target;
                self.target = TargetKind::ListItem {
                    is_ordered,
                    ordinal,
                };
                for child in self.tree.children(id) {
                    self.walk_node(child, style.clone(), next_depth);
                }
                self.flush_pending();
                self.target = prev_target;
            }
            "p" | "div" | "section" | "article" | "main" | "figure" | "figcaption" | "header"
            | "footer" | "aside" | "nav" | "address" | "center" | "dl" | "dt" | "dd" | "table"
            | "thead" | "tbody" | "tfoot" | "tr" => {
                match self.target {
                    TargetKind::ListItem { .. } | TargetKind::Heading(_) => {
                        // Separate nested paragraphs/blocks inside <li> and headings with spaces instead of splitting blocks.
                        self.push_space(&style);
                        for child in self.tree.children(id) {
                            self.walk_node(child, style.clone(), next_depth);
                        }
                        self.push_space(&style);
                    }
                    TargetKind::Paragraph | TargetKind::Blockquote => {
                        self.flush_pending();
                        for child in self.tree.children(id) {
                            self.walk_node(child, style.clone(), next_depth);
                        }
                        self.flush_pending();
                    }
                }
            }
            "td" | "th" => {
                self.push_space(&style);
                for child in self.tree.children(id) {
                    self.walk_node(child, style.clone(), next_depth);
                }
                self.push_space(&style);
            }
            _ => {
                let next_style = self.apply_inline_style(el, style);
                for child in self.tree.children(id) {
                    self.walk_node(child, next_style.clone(), next_depth);
                }
            }
        }
    }

    fn apply_inline_style(&self, el: &DomElement, mut style: InlineStyle) -> InlineStyle {
        match el.tag.as_str() {
            "b" | "strong" => style.bold = true,
            "i" | "em" => style.italic = true,
            "u" | "ins" => style.underline = true,
            "s" | "del" | "strike" => style.strikethrough = true,
            "code" | "kbd" | "samp" | "tt" => style.monospace = true,
            "a" => {
                if let Some(raw_href) = el.attr("href") {
                    if let Some(resolved) = resolve_http_url(self.base_url, raw_href) {
                        style.link_url = Some(resolved);
                    }
                }
            }
            _ => {}
        }
        style
    }

    fn collect_preformatted(
        &mut self,
        id: NodeId,
        style: InlineStyle,
        depth: usize,
        out_spans: &mut Vec<TextSpan>,
    ) {
        if depth > MAX_DOM_DEPTH {
            return;
        }
        let Some(node) = self.tree.node(id) else {
            return;
        };
        match &node.kind {
            NodeKind::Document => {
                for child in self.tree.children(id) {
                    self.collect_preformatted(
                        child,
                        style.clone(),
                        depth.saturating_add(1),
                        out_spans,
                    );
                }
            }
            NodeKind::Text(text) => {
                let normalized = text.replace("\r\n", "\n").replace('\r', "\n");
                push_coalesced_span(out_spans, &normalized, &style);
            }
            NodeKind::Element(el) => {
                let next_depth = depth.saturating_add(1);
                match el.tag.as_str() {
                    "br" => push_coalesced_span(out_spans, "\n", &style),
                    "img" => self.emit_image(el),
                    "p" | "div" => {
                        if out_spans.last().is_some_and(|s| !s.text.ends_with('\n')) {
                            push_coalesced_span(out_spans, "\n", &style);
                        }
                        for child in self.tree.children(id) {
                            self.collect_preformatted(child, style.clone(), next_depth, out_spans);
                        }
                        if out_spans.last().is_some_and(|s| !s.text.ends_with('\n')) {
                            push_coalesced_span(out_spans, "\n", &style);
                        }
                    }
                    _ => {
                        let next_style = self.apply_inline_style(el, style);
                        for child in self.tree.children(id) {
                            self.collect_preformatted(
                                child,
                                next_style.clone(),
                                next_depth,
                                out_spans,
                            );
                        }
                    }
                }
            }
        }
    }

    fn emit_image(&mut self, el: &DomElement) {
        let Some(raw_src) = el.attr("src") else {
            return;
        };
        let Some(url) = resolve_http_url(self.base_url, raw_src) else {
            return;
        };
        let alt_text = el
            .attr("alt")
            .map(DomTree::collapse_whitespace)
            .filter(|s| !s.is_empty());
        self.blocks.push(ArticleBlock::Image { url, alt_text });
    }

    fn push_space(&mut self, style: &InlineStyle) {
        if !self.last_was_space && !self.pending_spans.is_empty() {
            push_coalesced_span(&mut self.pending_spans, " ", style);
            self.last_was_space = true;
        }
    }

    fn push_collapsed_text(&mut self, input: &str, style: &InlineStyle) {
        let mut buf = String::new();
        for ch in input.chars() {
            if ch.is_whitespace() {
                if !self.last_was_space {
                    buf.push(' ');
                    self.last_was_space = true;
                }
            } else {
                buf.push(ch);
                self.last_was_space = false;
            }
        }
        if !buf.is_empty() {
            push_coalesced_span(&mut self.pending_spans, &buf, style);
        }
    }

    fn flush_pending(&mut self) {
        while let Some(last) = self.pending_spans.last_mut() {
            while last.text.ends_with(' ') {
                last.text.pop();
            }
            if last.text.is_empty() {
                self.pending_spans.pop();
            } else {
                break;
            }
        }

        self.last_was_space = true;
        if self.pending_spans.is_empty() {
            return;
        }
        let spans = std::mem::take(&mut self.pending_spans);
        let block = match self.target {
            TargetKind::Paragraph => ArticleBlock::Text {
                heading_level: 0,
                is_preformatted: false,
                spans,
            },
            TargetKind::Heading(heading_level) => ArticleBlock::Text {
                heading_level,
                is_preformatted: false,
                spans,
            },
            TargetKind::Blockquote => ArticleBlock::Blockquote { spans },
            TargetKind::ListItem {
                is_ordered,
                ordinal,
            } => ArticleBlock::ListItem {
                is_ordered,
                ordinal,
                spans,
            },
        };
        self.blocks.push(block);
    }
}

fn push_coalesced_span(spans: &mut Vec<TextSpan>, text: &str, style: &InlineStyle) {
    if text.is_empty() {
        return;
    }
    if let Some(last) = spans.last_mut() {
        if last.bold == style.bold
            && last.italic == style.italic
            && last.underline == style.underline
            && last.strikethrough == style.strikethrough
            && last.monospace == style.monospace
            && last.link_url == style.link_url
        {
            last.text.push_str(text);
            return;
        }
    }
    spans.push(TextSpan {
        text: text.to_string(),
        bold: style.bold,
        italic: style.italic,
        underline: style.underline,
        strikethrough: style.strikethrough,
        monospace: style.monospace,
        link_url: style.link_url.clone(),
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn convert_to_blocks_appends_trailing_space_after_td_and_th() {
        let mut tree = DomTree::from_html("<html><body></body></html>");
        let base = Url::parse("https://example.com/").expect("valid url");
        let root = tree.alloc_node(NodeKind::Element(DomElement {
            tag: "div".to_string(),
            attrs: Vec::new(),
        }));
        tree.append_child(0, root);

        for (cell_tag, first, second) in [("td", "Cell", "After"), ("th", "Head", "Tail")] {
            let tr = tree.alloc_node(NodeKind::Element(DomElement {
                tag: "tr".to_string(),
                attrs: Vec::new(),
            }));
            let cell = tree.alloc_node(NodeKind::Element(DomElement {
                tag: cell_tag.to_string(),
                attrs: Vec::new(),
            }));
            let t1 = tree.alloc_node(NodeKind::Text(first.to_string()));
            let t2 = tree.alloc_node(NodeKind::Text(second.to_string()));
            tree.append_child(cell, t1);
            tree.append_child(tr, cell);
            tree.append_child(tr, t2);
            tree.append_child(root, tr);
        }

        let (blocks, word_count, _) = convert_to_blocks(&tree, root, &base);
        let texts: Vec<String> = blocks
            .iter()
            .filter_map(|b| match b {
                ArticleBlock::Text { spans, .. } => {
                    Some(spans.iter().map(|s| s.text.as_str()).collect::<String>())
                }
                _ => None,
            })
            .collect();
        assert_eq!(texts, vec!["Cell After", "Head Tail"]);
        assert_eq!(word_count, 4);
    }
}
