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
        if span.start >= span.end || span.end > self.total ||
            self.done.iter().any(|s| s.start < span.end && span.start < s.end) { return false; }
        let mut sorted = self.done.clone();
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
        self.done = merged;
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
            if journal.done.last().is_some_and(|p| p.end >= start) ||
                !journal.record(Span { start, end }) { return None; }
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
    #[test] fn bounded_fragments_and_max_size() {
        let mut j=Journal::new(u64::MAX,"\"v\"").unwrap();
        for i in 0..32 { assert!(j.record(s(i*2,i*2+1))); }
        assert!(!j.record(s(64,65)));
        assert!(j.record(s(1,2)));
        assert!(j.record(s(u64::MAX-1,u64::MAX)));
        assert_eq!(Journal::decode(&j.encode()),Some(j));
    }
}
