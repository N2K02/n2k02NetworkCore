// Frozen pre-extraction implementation, from blob e4930f2784b490ae61c85b090a07ab80a76200b9.
// Public exports are test-only; expressions are identical to the original parser.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Policy { Movie, Cast }
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Range { Full, Part(i64, i64), Unsatisfiable, Fallback }

fn movie_space(c: u8) -> bool { matches!(c, 9..=13 | 28..=32) }
fn http_space(c: u8) -> bool { matches!(c, 9..=13 | 32) }
fn trim_start(mut s: &[u8], pred: fn(u8) -> bool) -> &[u8] {
    while let Some((&first, rest)) = s.split_first() {
        if !pred(first) { break; }
        s = rest;
    }
    s
}
fn trim_end(mut s: &[u8], pred: fn(u8) -> bool) -> &[u8] {
    while let Some((&last, rest)) = s.split_last() {
        if !pred(last) { break; }
        s = rest;
    }
    s
}
fn trim(s: &[u8], pred: fn(u8) -> bool) -> &[u8] { trim_end(trim_start(s, pred), pred) }

/// Reject overflow without allocating or parsing a huge integer. Leading zeros remain valid.
fn decimal(s: &[u8]) -> Option<i64> {
    if s.is_empty() { return None; }
    s.iter().try_fold(0i64, |n, &d| {
        if !d.is_ascii_digit() { return None; }
        n.checked_mul(10)?.checked_add((d - b'0') as i64)
    })
}
fn split_header(header: &[u8], policy: Policy) -> Option<(&[u8], &[u8])> {
    let body = match policy {
        Policy::Movie => trim(header, movie_space).strip_prefix(b"bytes=")?,
        Policy::Cast => {
            let h = trim(header, http_space);
            let unit = h.get(..5)?;
            if !unit.eq_ignore_ascii_case(b"bytes") { return None; }
            trim_start(&h[5..], http_space).strip_prefix(b"=")?
        }
    };
    let dash = body.iter().position(|&b| b == b'-')?;
    let (left, right) = (&body[..dash], &body[dash + 1..]);
    let (left, right) = match policy {
        Policy::Movie => (left, right),
        Policy::Cast => (trim(left, http_space), trim(right, http_space)),
    };
    if !left.iter().all(u8::is_ascii_digit) || !right.iter().all(u8::is_ascii_digit) {
        return None;
    }
    if left.is_empty() && right.is_empty() { return None; }
    Some((left, right))
}

pub fn parse(header: &[u8], total: i64, policy: Policy) -> Range {
    if total <= 0 { return Range::Unsatisfiable; }
    // Preserve the managed parser's exact Unicode whitespace behavior and avoid unbounded JNI work.
    if header.len() > 4096 || !header.is_ascii() { return Range::Fallback; }
    if policy == Policy::Movie && trim(header, movie_space).is_empty() { return Range::Full; }
    let Some((left, right)) = split_header(header, policy) else {
        return if policy == Policy::Movie { Range::Unsatisfiable } else { Range::Full };
    };
    if left.is_empty() {
        let suffix = match decimal(right) {
            Some(n) => n,
            None if policy == Policy::Cast => i64::MAX,
            None => return Range::Unsatisfiable,
        };
        if suffix == 0 { return Range::Unsatisfiable; }
        return Range::Part(total.saturating_sub(suffix).max(0), total - 1);
    }
    let Some(start) = decimal(left) else { return Range::Unsatisfiable; };
    if start >= total { return Range::Unsatisfiable; }
    let end = if right.is_empty() { total - 1 } else {
        match decimal(right) {
            Some(n) => n.min(total - 1),
            None if policy == Policy::Cast => total - 1,
            None => return Range::Unsatisfiable,
        }
    };
    if end < start { Range::Unsatisfiable } else { Range::Part(start, end) }
}
