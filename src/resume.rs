//! Bounded binary journal for verified, durable spans. Not authentication:
//! the host must own the storage, revalidate resource identity and verify
//! staged content before reuse or publication. No URL or credential is stored.
use crate::{http::strong_etag, Span};

const MAGIC: &[u8; 4] = b"N2R1";
const MAX_TAG: usize = 1024;
const MAX_SPANS: usize = 32;
const MAX_BYTES: usize = 4 + 8 + 2 + MAX_TAG + 1 + MAX_SPANS * 16;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Journal {
    total: u64,
    etag: String,
    done: Vec<Span>,
}
impl Journal {
    pub fn new(total: u64, etag: &str) -> Option<Self> {
        if total == 0 || etag.len() > MAX_TAG || !strong_etag(etag) { return None; }
        Some(Self { total, etag: etag.to_owned(), done: Vec::new() })
    }
    pub fn matches(&self, total: u64, etag: &str) -> bool {
        self.total == total && self.etag == etag
    }
    pub fn completed(&self) -> &[Span] { &self.done }
    /// Accept only a non-overlapping span after the corresponding bytes have
    /// been validated and made durable. Adjacent spans are merged.
    pub fn record(&mut self, span: Span) -> bool {
        if span.start >= span.end || span.end > self.total { return false; }
        // Existing spans are sorted, disjoint and nonadjacent. Only immediate
        // neighbors can overlap or touch the insertion; validate before mutation.
        let i = self.done.partition_point(|s| s.start < span.start);
        if (i > 0 && self.done[i - 1].end > span.start) ||
            (i < self.done.len() && span.end > self.done[i].start) { return false; }
        let left = i > 0 && self.done[i - 1].end == span.start;
        let right = i < self.done.len() && span.end == self.done[i].start;
        match (left, right) {
            (true, true) => {
                let end = self.done[i].end;
                self.done[i - 1].end = end;
                self.done.remove(i);
            }
            (true, false) => self.done[i - 1].end = span.end,
            (false, true) => self.done[i].start = span.start,
            (false, false) => {
                if self.done.len() >= MAX_SPANS { return false; }
                self.done.insert(i, span);
            }
        }
        true
    }
    pub fn missing(&self) -> Vec<Span> {
        let mut cursor = 0;
        let mut missing = Vec::new();
        for s in &self.done {
            if cursor < s.start { missing.push(Span { start: cursor, end: s.start }); }
            cursor = s.end;
        }
        if cursor < self.total { missing.push(Span { start: cursor, end: self.total }); }
        missing
    }
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(MAX_BYTES);
        out.extend_from_slice(MAGIC);
        out.extend_from_slice(&self.total.to_le_bytes());
        out.extend_from_slice(&(self.etag.len() as u16).to_le_bytes());
        out.extend_from_slice(self.etag.as_bytes());
        out.push(self.done.len() as u8);
        for s in &self.done {
            out.extend_from_slice(&s.start.to_le_bytes());
            out.extend_from_slice(&s.end.to_le_bytes());
        }
        out
    }
    pub fn decode(bytes: &[u8]) -> Option<Self> {
        if bytes.len() > MAX_BYTES || bytes.get(..4)? != MAGIC { return None; }
        let total = u64::from_le_bytes(bytes.get(4..12)?.try_into().ok()?);
        let n = u16::from_le_bytes(bytes.get(12..14)?.try_into().ok()?) as usize;
        if n > MAX_TAG { return None; }
        let tag = std::str::from_utf8(bytes.get(14..14+n)?).ok()?;
        let mut journal = Self::new(total, tag)?;
        let count = *bytes.get(14+n)? as usize;
        if count > MAX_SPANS || bytes.len() != 15+n+count*16 { return None; }
        for s in bytes[15+n..].chunks_exact(16) {
            let start = u64::from_le_bytes(s[..8].try_into().ok()?);
            let end = u64::from_le_bytes(s[8..].try_into().ok()?);
            if start >= end || end > total ||
                journal.done.last().is_some_and(|p| p.end >= start) { return None; }
            // The wire format already requires canonical order. Avoid replaying
            // insertion logic or copying the completed-span vector per entry.
            journal.done.push(Span { start, end });
        }
        Some(journal)
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    fn s(start:u64,end:u64)->Span { Span{start,end} }
    #[test] fn roundtrip_and_resume() {
        let mut j=Journal::new(100,"\"v1\"").unwrap();
        assert!(j.record(s(50,75)));
        assert!(j.record(s(0,25)));
        assert!(j.record(s(25,50)));
        assert_eq!(j.completed(), &[s(0,75)]);
        assert_eq!(j.missing(),vec![s(75,100)]);
        assert_eq!(Journal::decode(&j.encode()),Some(j.clone()));
        assert!(!j.matches(100,"\"v2\""));
        assert!(!j.matches(99,"\"v1\""));
        assert!(j.record(s(75,100)));
        assert!(j.missing().is_empty());
    }
    #[test] fn malformed_and_truncated() {
        let mut j=Journal::new(100,"\"v\"").unwrap();
        assert!(j.record(s(0,10)));
        assert!(!j.record(s(9,20)));
        assert!(!j.record(s(90,101)));
        assert!(!j.record(s(20,20)));
        let bytes=j.encode();
        for n in 0..bytes.len(){ assert!(Journal::decode(&bytes[..n]).is_none()); }
        let mut extra=bytes.clone();extra.push(0);assert!(Journal::decode(&extra).is_none());
        let mut bad=bytes;bad[0]=0;assert!(Journal::decode(&bad).is_none());
        assert!(Journal::new(100,"W/\"v\"").is_none());
    }
    // Independent prior clone/sort/merge implementation, for exact parity.
    fn reference_record(journal: &mut Journal, span: Span) -> bool {
        if span.start >= span.end || span.end > journal.total ||
            journal.done.iter().any(|s| s.start < span.end && span.start < s.end) { return false; }
        let mut sorted = journal.done.clone();
        sorted.push(span);
        sorted.sort_unstable_by_key(|s| s.start);
        let mut merged: Vec<Span> = Vec::new();
        for s in sorted {
            if let Some(last) = merged.last_mut() {
                if last.end == s.start { last.end = s.end; continue; }
            }
            merged.push(s);
        }
        if merged.len() > MAX_SPANS { return false; }
        journal.done = merged;
        true
    }
    #[test] fn in_place_record_matches_prior_transactional_reference() {
        let mut seed = 71u64;
        for case in 0..256 {
            let total = if case % 3 == 0 { u64::MAX } else { 128 };
            let mut actual = Journal::new(total, "\"v\"").unwrap();
            let mut expected = actual.clone();
            for i in 0..256 {
                seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
                let start = if case % 3 == 0 && i % 2 == 0 {
                    u64::MAX - (seed % 128)
                } else { seed % 130 };
                let end = start.saturating_add((seed >> 32) % 9);
                let span = s(start, end);
                assert_eq!(actual.record(span), reference_record(&mut expected, span));
                assert_eq!(actual, expected);
                assert_eq!(actual.missing(), expected.missing());
                assert_eq!(Journal::decode(&actual.encode()), Some(actual.clone()));
            }
        }
    }
    #[test] fn full_journal_can_merge_without_allocating_and_rejects_noncanonical_wire() {
        let mut j = Journal::new(128, "\"v\"").unwrap();
        for i in 0..32 { assert!(j.record(s(i * 3, i * 3 + 1))); }
        let before = j.clone();
        assert!(!j.record(s(100, 101)));
        assert_eq!(j, before);
        assert!(j.record(s(1, 3)));
        assert_eq!(j.completed()[0], s(0, 4));
        assert_eq!(j.completed().len(), 31);
        assert!(j.record(s(5, 6)));
        assert_eq!(j.completed()[1], s(5, 7));
        let mut bytes = j.encode();
        let offset = 15 + j.etag.len();
        bytes[offset+16..offset+24].copy_from_slice(&4u64.to_le_bytes());
        assert!(Journal::decode(&bytes).is_none()); // adjacent
        bytes[offset+16..offset+24].copy_from_slice(&3u64.to_le_bytes());
        assert!(Journal::decode(&bytes).is_none()); // overlapping
        bytes[offset+16..offset+24].copy_from_slice(&7u64.to_le_bytes());
        assert!(Journal::decode(&bytes).is_none()); // empty
    }
    #[test] fn bounded_fragments_and_max_size() {
        let mut j=Journal::new(u64::MAX,"\"v\"").unwrap();
        for i in 0..32 { assert!(j.record(s(i*2,i*2+1))); }
        assert!(!j.record(s(64,65)));
        assert!(j.record(s(1,2)));
        assert!(j.record(s(u64::MAX-1,u64::MAX)));
        assert_eq!(Journal::decode(&j.encode()),Some(j));
    }
}
