use std::borrow::Cow;
use std::collections::HashSet;
use std::net::Ipv4Addr;
use std::sync::RwLock;

use url::Url;

use crate::error::LiteBoxCoreError;

const EXCLUDED_HOSTS: [&str; 12] = [
    "0.0.0.0",
    "broadcasthost",
    "ip6-allhosts",
    "ip6-allnodes",
    "ip6-allrouters",
    "ip6-localhost",
    "ip6-localnet",
    "ip6-loopback",
    "ip6-mcastprefix",
    "local",
    "localhost",
    "localhost.localdomain",
];

#[derive(Debug, Clone, uniffi::Record)]
pub struct ParsedHostsResult {
    pub hosts_newline_joined: String,
    pub host_count: u64,
}

/// Compact sorted UTF-8 string arena avoiding per-host heap `String` overhead across 22 sandboxes.
#[derive(Default)]
struct CompactHostTable {
    arena: String,
    spans: Vec<(u32, u16)>,
}

impl CompactHostTable {
    fn from_normalized_iter(iter: impl IntoIterator<Item = String>) -> Self {
        let mut items: Vec<String> = iter
            .into_iter()
            .filter(|s| !s.is_empty() && s.len() <= u16::MAX as usize)
            .collect();
        items.sort_unstable();
        items.dedup();

        let total_bytes = items
            .iter()
            .fold(0usize, |acc, s| acc.saturating_add(s.len()))
            .min(u32::MAX as usize);
        let mut arena = String::with_capacity(total_bytes);
        let mut spans = Vec::with_capacity(items.len());
        for item in items {
            let off = arena.len();
            if !off
                .checked_add(item.len())
                .is_some_and(|n| n <= u32::MAX as usize)
            {
                break;
            }
            let (Ok(off_u32), Ok(len_u16)) = (u32::try_from(off), u16::try_from(item.len())) else {
                break;
            };
            arena.push_str(&item);
            spans.push((off_u32, len_u16));
        }
        Self { arena, spans }
    }

    fn contains(&self, needle: &str) -> bool {
        self.spans
            .binary_search_by(|&(off, len)| {
                let start = off as usize;
                let end = start.saturating_add(len as usize);
                self.arena.get(start..end).unwrap_or("").cmp(needle)
            })
            .is_ok()
    }

    fn len(&self) -> u64 {
        self.spans.len() as u64
    }

    fn is_empty(&self) -> bool {
        self.spans.is_empty()
    }
}

#[derive(Default)]
struct PslRules {
    exact: CompactHostTable,
    wildcards: CompactHostTable,
    exceptions: CompactHostTable,
}

#[derive(Default)]
struct BlockerState {
    blocked_hosts: CompactHostTable,
    exception_hosts: CompactHostTable,
}

#[derive(uniffi::Object)]
pub struct ContentBlockerEngine {
    psl: PslRules,
    state: RwLock<BlockerState>,
}

fn normalize_psl_rule(rule: &str) -> Option<String> {
    let trimmed = rule.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.is_ascii() {
        Some(trimmed.to_ascii_lowercase())
    } else if let Ok(url::Host::Domain(domain)) = url::Host::parse(trimmed) {
        Some(domain)
    } else {
        None
    }
}

fn normalize_domain_host(host: &str) -> Option<Cow<'_, str>> {
    let trimmed = host.trim();
    // Accept a single trailing FQDN dot, while rejecting `example.com..` via `ends_with('.')`.
    let stripped = trimmed.strip_suffix('.').unwrap_or(trimmed);
    if stripped.is_empty()
        || stripped.starts_with('.')
        || stripped.ends_with('.')
        || stripped.contains("..")
        || stripped.starts_with('[')
        || stripped.ends_with(']')
        || stripped.contains(':')
        || stripped.bytes().any(|b| {
            b.is_ascii_whitespace()
                || b.is_ascii_control()
                || matches!(b, b'/' | b'\\' | b'?' | b'#' | b'@')
        })
    {
        return None;
    }

    if stripped.is_ascii() {
        if stripped.bytes().all(|b| b.is_ascii_digit() || b == b'.')
            && stripped.parse::<Ipv4Addr>().is_ok()
        {
            return None;
        }
        if stripped.bytes().any(|b| b.is_ascii_uppercase()) {
            Some(Cow::Owned(stripped.to_ascii_lowercase()))
        } else {
            Some(Cow::Borrowed(stripped))
        }
    } else {
        match url::Host::parse(stripped) {
            Ok(url::Host::Domain(domain))
                if !domain.is_empty()
                    && !domain.starts_with('.')
                    && !domain.ends_with('.')
                    && !domain.contains("..") =>
            {
                Some(Cow::Owned(domain))
            }
            _ => None,
        }
    }
}

impl ContentBlockerEngine {
    fn parse_psl_bytes(psl_bytes: &[u8]) -> Result<PslRules, LiteBoxCoreError> {
        if psl_bytes.is_empty() {
            return Err(LiteBoxCoreError::InvalidPublicSuffixList {
                reason: "PSL byte slice is empty".to_string(),
            });
        }

        let mut exact = Vec::new();
        let mut wildcards = Vec::new();
        let mut exceptions = Vec::new();

        // Check OkHttp binary PublicSuffixDatabase.list format:
        // [u32 BE public_len][public_rules_utf8][u32 BE exception_len][exception_rules_utf8]
        let parsed_binary = if psl_bytes.len() >= 8 {
            if let Some(pub_len_bytes) = psl_bytes
                .get(0..4)
                .and_then(|s| <[u8; 4]>::try_from(s).ok())
            {
                let pub_len = u32::from_be_bytes(pub_len_bytes) as usize;
                if let Some((exc_offset, exc_len_offset)) = 4usize
                    .checked_add(pub_len)
                    .and_then(|o| o.checked_add(4).map(|end| (o, end)))
                {
                    if let Some(exc_len_bytes) = psl_bytes
                        .get(exc_offset..exc_len_offset)
                        .and_then(|s| <[u8; 4]>::try_from(s).ok())
                    {
                        let exc_len = u32::from_be_bytes(exc_len_bytes) as usize;
                        if exc_len_offset.checked_add(exc_len) == Some(psl_bytes.len()) {
                            let pub_slice = psl_bytes.get(4..exc_offset).ok_or_else(|| {
                                LiteBoxCoreError::InvalidPublicSuffixList {
                                    reason: "Invalid binary PSL public section".to_string(),
                                }
                            })?;
                            let exc_slice = psl_bytes.get(exc_len_offset..).ok_or_else(|| {
                                LiteBoxCoreError::InvalidPublicSuffixList {
                                    reason: "Invalid binary PSL exception section".to_string(),
                                }
                            })?;
                            let pub_str = std::str::from_utf8(pub_slice).map_err(|e| {
                                LiteBoxCoreError::InvalidPublicSuffixList {
                                    reason: e.to_string(),
                                }
                            })?;
                            let exc_str = std::str::from_utf8(exc_slice).map_err(|e| {
                                LiteBoxCoreError::InvalidPublicSuffixList {
                                    reason: e.to_string(),
                                }
                            })?;
                            for line in pub_str.lines() {
                                Self::push_psl_rule(
                                    &mut exact,
                                    &mut wildcards,
                                    &mut exceptions,
                                    line.trim(),
                                    false,
                                );
                            }
                            for line in exc_str.lines() {
                                Self::push_psl_rule(
                                    &mut exact,
                                    &mut wildcards,
                                    &mut exceptions,
                                    line.trim(),
                                    true,
                                );
                            }
                            true
                        } else {
                            false
                        }
                    } else {
                        false
                    }
                } else {
                    false
                }
            } else {
                false
            }
        } else {
            false
        };

        if !parsed_binary {
            // Fallback: Mozilla plain-text public_suffix_list.dat
            let text = std::str::from_utf8(psl_bytes).map_err(|e| {
                LiteBoxCoreError::InvalidPublicSuffixList {
                    reason: e.to_string(),
                }
            })?;
            for raw_line in text.lines() {
                let line = raw_line.trim();
                if line.is_empty() || line.starts_with("//") {
                    continue;
                }
                if let Some(exc) = line.strip_prefix('!') {
                    Self::push_psl_rule(&mut exact, &mut wildcards, &mut exceptions, exc, true);
                } else {
                    Self::push_psl_rule(&mut exact, &mut wildcards, &mut exceptions, line, false);
                }
            }
        }

        let rules = PslRules {
            exact: CompactHostTable::from_normalized_iter(exact),
            wildcards: CompactHostTable::from_normalized_iter(wildcards),
            exceptions: CompactHostTable::from_normalized_iter(exceptions),
        };
        if rules.exact.is_empty() && rules.wildcards.is_empty() {
            return Err(LiteBoxCoreError::InvalidPublicSuffixList {
                reason: "No valid PSL rules parsed".to_string(),
            });
        }
        Ok(rules)
    }

    fn push_psl_rule(
        exact: &mut Vec<String>,
        wildcards: &mut Vec<String>,
        exceptions: &mut Vec<String>,
        rule: &str,
        is_exception: bool,
    ) {
        let trimmed = rule.trim();
        if trimmed.is_empty() {
            return;
        }
        if is_exception {
            if let Some(norm) = normalize_psl_rule(trimmed) {
                exceptions.push(norm);
            }
        } else if let Some(rest) = trimmed.strip_prefix("*.") {
            if let Some(norm) = normalize_psl_rule(rest) {
                wildcards.push(norm);
            }
        } else if let Some(norm) = normalize_psl_rule(trimmed) {
            exact.push(norm);
        }
    }

    fn match_psl_labels(&self, normalized: &str) -> Option<(usize, usize, bool)> {
        let dot_count = normalized.bytes().filter(|&b| b == b'.').count();
        let label_count = dot_count.saturating_add(1);
        if label_count < 2
            || normalized.starts_with('.')
            || normalized.ends_with('.')
            || normalized.contains("..")
        {
            return None;
        }

        let mut best_rule_labels: Option<usize> = None;
        let mut best_exception_labels: Option<usize> = None;
        let mut start = 0usize;

        for remaining_labels in (1..=label_count).rev() {
            let suffix = normalized.get(start..)?;
            if self.psl.exceptions.contains(suffix) {
                best_exception_labels = Some(remaining_labels);
                break;
            }
            if best_rule_labels.is_none() && self.psl.exact.contains(suffix) {
                best_rule_labels = Some(remaining_labels);
            }
            if let Some(dot_rel) = suffix.find('.') {
                let next_start = start.saturating_add(dot_rel).saturating_add(1);
                if best_rule_labels.is_none() {
                    if let Some(tail) = normalized.get(next_start..) {
                        if self.psl.wildcards.contains(tail) {
                            best_rule_labels = Some(remaining_labels);
                        }
                    }
                }
                start = next_start;
            }
        }

        let (prevailing_rule_len, matched_explicit_rule) =
            if let Some(exc_len) = best_exception_labels {
                (exc_len.saturating_sub(1).max(1), true)
            } else if let Some(rule_len) = best_rule_labels {
                (rule_len, true)
            } else {
                (1, false)
            };

        Some((label_count, prevailing_rule_len, matched_explicit_rule))
    }

    fn etld_plus_one_slice<'a>(&self, normalized: &'a str) -> Option<&'a str> {
        let (label_count, prevailing_rule_len, _) = self.match_psl_labels(normalized)?;
        if label_count <= prevailing_rule_len {
            return None;
        }
        let skip_labels = label_count - prevailing_rule_len - 1;
        if skip_labels == 0 {
            return Some(normalized);
        }
        let (dot_idx, _) = normalized.match_indices('.').nth(skip_labels - 1)?;
        normalized.get(dot_idx.saturating_add(1)..)
    }

    fn compute_etld_plus_one(&self, host: &str) -> Option<String> {
        let normalized = normalize_domain_host(host)?;
        self.etld_plus_one_slice(&normalized).map(str::to_string)
    }

    // Consumed by utils::normalize_url_or_search; kept panic-free for host validation.
    pub(crate) fn has_known_public_suffix(&self, host: &str) -> bool {
        let Some(normalized) = normalize_domain_host(host) else {
            return false;
        };
        let Some((label_count, prevailing_rule_len, matched_explicit_rule)) =
            self.match_psl_labels(&normalized)
        else {
            return false;
        };
        matched_explicit_rule && label_count > prevailing_rule_len
    }

    fn is_host_blocked_str(&self, host: &str, check_etld: bool) -> bool {
        let Some(domain) = normalize_domain_host(host) else {
            return false;
        };
        let Ok(guard) = self.state.read() else {
            return false;
        };
        if guard.exception_hosts.contains(&domain) {
            return false;
        }
        if guard.blocked_hosts.contains(&domain) {
            return true;
        }
        if check_etld {
            if let Some(etld) = self.etld_plus_one_slice(&domain) {
                if guard.exception_hosts.contains(etld) {
                    return false;
                }
                return guard.blocked_hosts.contains(etld);
            }
        }
        false
    }
}

#[uniffi::export]
impl ContentBlockerEngine {
    #[uniffi::constructor]
    pub fn new(psl_bytes: Vec<u8>) -> Result<Self, LiteBoxCoreError> {
        let psl = Self::parse_psl_bytes(&psl_bytes)?;
        Ok(Self {
            psl,
            state: RwLock::new(BlockerState::default()),
        })
    }

    pub fn parse_hosts_text(&self, raw_hosts_text: String) -> ParsedHostsResult {
        let mut unique = HashSet::new();
        let mut ordered = Vec::new();
        let mut push_candidate = |candidate: &str| {
            let Some(normalized) = normalize_domain_host(candidate) else {
                return;
            };
            if EXCLUDED_HOSTS.contains(&normalized.as_ref()) {
                return;
            }
            let owned = normalized.into_owned();
            if unique.insert(owned.clone()) {
                ordered.push(owned);
            }
        };

        for raw_line in raw_hosts_text.lines() {
            let no_comment = raw_line.split('#').next().unwrap_or("").trim();
            if no_comment.is_empty() {
                continue;
            }
            let mut tokens = no_comment.split_whitespace();
            let Some(first) = tokens.next() else {
                continue;
            };
            // Drop column 0 (IP address) when 2+ tokens exist, keeping all host aliases on the line.
            if let Some(second) = tokens.next() {
                push_candidate(second);
                for candidate in tokens {
                    push_candidate(candidate);
                }
            } else {
                push_candidate(first);
            }
        }
        let host_count = ordered.len() as u64;
        ParsedHostsResult {
            hosts_newline_joined: ordered.join("\n"),
            host_count,
        }
    }

    pub fn replace_hosts(&self, merged_hosts_newline_separated: String) {
        let table = CompactHostTable::from_normalized_iter(
            merged_hosts_newline_separated
                .lines()
                .filter_map(|line| normalize_domain_host(line).map(Cow::into_owned)),
        );
        if let Ok(mut guard) = self.state.write() {
            guard.blocked_hosts = table;
        }
    }

    pub fn set_exception_hosts(&self, exception_hosts: Vec<String>) {
        let table = CompactHostTable::from_normalized_iter(
            exception_hosts
                .iter()
                .filter_map(|s| normalize_domain_host(s).map(Cow::into_owned)),
        );
        if let Ok(mut guard) = self.state.write() {
            guard.exception_hosts = table;
        }
    }

    pub fn is_blocked(&self, url_str: String, check_etld: bool) -> bool {
        let Ok(parsed) = Url::parse(&url_str) else {
            return false;
        };
        let Some(host) = parsed.host_str() else {
            return false;
        };
        self.is_host_blocked_str(host, check_etld)
    }

    pub fn is_host_blocked(&self, host: String, check_etld: bool) -> bool {
        self.is_host_blocked_str(&host, check_etld)
    }

    pub fn effective_tld_plus_one(&self, host: String) -> Option<String> {
        self.compute_etld_plus_one(&host)
    }

    pub fn host_count(&self) -> u64 {
        self.state
            .read()
            .map(|guard| guard.blocked_hosts.len())
            .unwrap_or(0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;

    const BUNDLED_PSL: &[u8] =
        include_bytes!("../../../app/src/main/assets/public_suffix_list.dat");

    fn build_okhttp_binary_psl(public_rules: &str, exception_rules: &str) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&(public_rules.len() as u32).to_be_bytes());
        out.extend_from_slice(public_rules.as_bytes());
        out.extend_from_slice(&(exception_rules.len() as u32).to_be_bytes());
        out.extend_from_slice(exception_rules.as_bytes());
        out
    }

    #[test]
    fn psl_binary_okhttp_format_parses_public_and_exception_rules() {
        let bytes = build_okhttp_binary_psl(
            "com\nco.uk\n*.ck\n*.kawasaki.jp\n",
            "www.ck\ncity.kawasaki.jp\n",
        );
        let engine = ContentBlockerEngine::new(bytes).expect("valid binary psl");
        assert_eq!(
            engine.effective_tld_plus_one("a.b.co.uk".into()),
            Some("b.co.uk".into())
        );
        assert_eq!(
            engine.effective_tld_plus_one("www.ck".into()),
            Some("www.ck".into())
        );
        assert_eq!(
            engine.effective_tld_plus_one("sub.www.ck".into()),
            Some("www.ck".into())
        );
        assert_eq!(engine.effective_tld_plus_one("foo.ck".into()), None);
        assert_eq!(
            engine.effective_tld_plus_one("bar.foo.ck".into()),
            Some("bar.foo.ck".into())
        );
        assert_eq!(
            engine.effective_tld_plus_one("city.kawasaki.jp".into()),
            Some("city.kawasaki.jp".into())
        );
        assert_eq!(
            engine.effective_tld_plus_one("a.city.kawasaki.jp".into()),
            Some("city.kawasaki.jp".into())
        );
        assert_eq!(
            engine.effective_tld_plus_one("foo.kawasaki.jp".into()),
            None
        );
    }

    #[test]
    fn psl_bundled_mozilla_asset_handles_icann_exceptions_and_idn() {
        let engine = ContentBlockerEngine::new(BUNDLED_PSL.to_vec()).expect("bundled psl parses");
        assert_eq!(
            engine.effective_tld_plus_one("sub.example.com.".into()),
            Some("example.com".into())
        );
        assert_eq!(engine.effective_tld_plus_one("example.com..".into()), None);
        assert_eq!(
            engine.effective_tld_plus_one("city.kawasaki.jp".into()),
            Some("city.kawasaki.jp".into())
        );
        assert_eq!(
            engine.effective_tld_plus_one("www.ck".into()),
            Some("www.ck".into())
        );
        assert_eq!(
            engine.effective_tld_plus_one("sub.пример.рф".into()),
            Some("xn--e1afmkfd.xn--p1ai".into())
        );
        assert_eq!(
            engine.effective_tld_plus_one("sub.xn--e1afmkfd.xn--p1ai".into()),
            Some("xn--e1afmkfd.xn--p1ai".into())
        );
        assert!(engine.has_known_public_suffix("example.com"));
        assert!(engine.has_known_public_suffix("city.kawasaki.jp"));
        assert!(!engine.has_known_public_suffix("co.uk"));
        assert!(!engine.has_known_public_suffix("v1.2"));
        assert!(!engine.has_known_public_suffix("notes.txt"));
        assert_eq!(
            engine.effective_tld_plus_one("foo.notatld".into()),
            Some("foo.notatld".into())
        );
    }

    #[test]
    fn psl_hostile_and_truncated_inputs_return_error_without_panic() {
        assert!(ContentBlockerEngine::new(Vec::new()).is_err());
        assert!(
            ContentBlockerEngine::new(vec![0xff, 0xff, 0xff, 0xff, 0x00, 0x00, 0x00, 0x00])
                .is_err()
        );
        assert!(ContentBlockerEngine::new(vec![0xff, 0xfe, 0xfd]).is_err());
        assert!(ContentBlockerEngine::new(b"// comments only\n\n".to_vec()).is_err());
    }

    #[test]
    fn parse_hosts_text_handles_multi_host_lines_and_all_12_excluded_hosts() {
        let engine = ContentBlockerEngine::new(b"com\norg\n".to_vec()).expect("valid psl");
        let raw = "\
            # comment line\n\
            127.0.0.1 localhost localhost.localdomain local broadcasthost\n\
            0.0.0.0 0.0.0.0 ip6-allhosts ip6-allnodes ip6-allrouters\n\
            ::1 ip6-localhost ip6-localnet ip6-loopback ip6-mcastprefix\n\
            0.0.0.0 ADS1.example.com ads2.example.com # inline comment\n\
            tracker.org\n\
            ads1.example.com\n";
        let parsed = engine.parse_hosts_text(raw.into());
        assert_eq!(parsed.host_count, 3);
        assert_eq!(
            parsed.hosts_newline_joined,
            "ads1.example.com\nads2.example.com\ntracker.org"
        );
    }

    #[test]
    fn is_host_blocked_respects_exceptions_etld_ipv6_oversized_and_concurrency() {
        let engine =
            Arc::new(ContentBlockerEngine::new(b"com\nco.uk\n".to_vec()).expect("valid psl"));
        let oversized = format!("{}.com", "a".repeat(70_000));
        engine.replace_hosts(format!("ads.example.com\ntracker.co.uk\n{oversized}\n"));
        assert_eq!(engine.host_count(), 2);
        assert!(!engine.is_host_blocked("sub.ads.example.com".into(), false));
        assert!(engine.is_host_blocked("ads.example.com".into(), false));
        assert!(engine.is_host_blocked("SUB.TRACKER.CO.UK".into(), true));
        assert!(!engine.is_host_blocked("[::1]".into(), true));
        assert!(!engine.is_host_blocked("::1".into(), true));
        assert!(!engine.is_host_blocked("127.0.0.1".into(), true));
        assert!(!engine.is_blocked("https://[::1]:8443/path".into(), true));
        assert!(engine.is_blocked("https://sub.tracker.co.uk/pixel.gif".into(), true));

        engine.set_exception_hosts(vec!["safe.tracker.co.uk".into()]);
        assert!(!engine.is_host_blocked("safe.tracker.co.uk".into(), true));
        assert!(engine.is_host_blocked("other.tracker.co.uk".into(), true));

        engine.set_exception_hosts(vec!["tracker.co.uk".into()]);
        assert!(!engine.is_host_blocked("other.tracker.co.uk".into(), true));

        let reader = Arc::clone(&engine);
        let handle = std::thread::spawn(move || {
            for _ in 0..200 {
                let _ = reader.is_host_blocked("ads.example.com".into(), true);
            }
        });
        for _ in 0..50 {
            engine.replace_hosts("ads.example.com\n".into());
        }
        handle.join().expect("reader thread joined");
    }

    #[test]
    fn host_normalization_handles_trailing_fqdn_dots_and_idn_across_blocker_apis() {
        let engine = ContentBlockerEngine::new(BUNDLED_PSL.to_vec()).expect("bundled psl");

        // Trailing FQDN dots in blocked hosts and exception_hosts
        engine.replace_hosts("ads.example.com\ntracker.co.uk\n".into());
        engine.set_exception_hosts(vec!["safe.tracker.co.uk".into()]);
        assert!(engine.is_host_blocked("ads.example.com.".into(), false));
        assert!(engine.is_blocked("https://ads.example.com./pixel.gif".into(), false));
        assert!(!engine.is_host_blocked("safe.tracker.co.uk.".into(), true));
        assert!(engine.is_host_blocked("other.tracker.co.uk.".into(), true));

        // IDN normalization across parse_hosts_text, replace_hosts, set_exception_hosts, is_blocked, is_host_blocked
        let parsed_idn = engine.parse_hosts_text("0.0.0.0 пример.рф ads.example.com.\n".into());
        assert_eq!(parsed_idn.host_count, 2);
        assert_eq!(
            parsed_idn.hosts_newline_joined,
            "xn--e1afmkfd.xn--p1ai\nads.example.com"
        );

        engine.set_exception_hosts(Vec::new());
        engine.replace_hosts("пример.рф\n".into());
        assert!(engine.is_blocked("https://пример.рф/page".into(), false));
        assert!(engine.is_host_blocked("пример.рф".into(), false));
        assert!(engine.is_host_blocked("пример.рф.".into(), false));
        assert!(engine.is_host_blocked("sub.пример.рф".into(), true));

        engine.set_exception_hosts(vec!["пример.рф".into()]);
        assert!(!engine.is_blocked("https://пример.рф/page".into(), false));
        assert!(!engine.is_host_blocked("пример.рф".into(), false));
    }
}
