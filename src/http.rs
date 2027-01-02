//! Strict response checks for identity-encoded, validator-bound range requests.
use crate::Span;
pub fn strong_etag(tag: &str) -> bool {
    let b = tag.as_bytes();
    b.len() >= 2 && b.first() == Some(&b'"') && b.last() == Some(&b'"')
        && b[1..b.len()-1].iter().all(|&x| x == 0x21 || (0x23..=0x7e).contains(&x) || x >= 0x80)
}
fn number(s: &str) -> Option<u64> {
    if s.is_empty() { return None; }
    let mut value = 0u64;
    for b in s.bytes() {
        if !b.is_ascii_digit() { return None; }
        value = value.checked_mul(10)?.checked_add(u64::from(b - b'0'))?;
    }
    Some(value)
}
pub fn content_range(s: &str) -> Option<(Span, u64)> {
    let (range, total) = s.strip_prefix("bytes ")?.split_once('/')?;
    let (start, last) = range.split_once('-')?;
    let (start, last, total) = (number(start)?, number(last)?, number(total)?);
    let end = last.checked_add(1)?;
    if start >= end || end > total { return None; }
    Some((Span {start, end}, total))
}
/// Caller must reject duplicate/conflicting headers and count actual body bytes
/// before committing a span; this validates response metadata only.
pub fn valid_response(status: u16, range: &str, length: Option<u64>,
    encoding: Option<&str>, expected: Span, total: u64, etag: &str,
    expected_etag: &str) -> bool {
    status == 206 && strong_etag(expected_etag) && etag == expected_etag
        && content_range(range) == Some((expected, total))
        && length == expected.end.checked_sub(expected.start)
        && encoding.map_or(true, |v| v.eq_ignore_ascii_case("identity"))
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn checked_decimal_matches_previous_parser() {
        fn previous(s: &str) -> Option<u64> {
            if s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit()) { return None; }
            s.parse().ok()
        }
        for n in 0..=65535u64 {
            let s = n.to_string();
            assert_eq!(number(&s), previous(&s));
            let padded = format!("000{s}");
            assert_eq!(number(&padded), previous(&padded));
        }
        for s in ["", "+0", "-0", " 1", "1 ", "1\n", "1.0", "١", "１２", "0x1",
            "18446744073709551615", "18446744073709551616", "999999999999999999999999",
            "0000000000000000000000000000000000001", "184467440737095516150"] {
            assert_eq!(number(s), previous(s));
        }
        let mut seed = 37u64;
        for _ in 0..4096 {
            seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
            let s = seed.to_string();
            assert_eq!(number(&s), previous(&s));
        }
    }
    #[test] fn strict_ranges() {
        assert_eq!(content_range("bytes 0-9/10"), Some((Span{start:0,end:10},10)));
        for bad in ["bytes 0-10/10","bytes 9-0/10","bytes */10","bytes 0-1/*",
            "bytes +0-1/10","bytes 0-18446744073709551615/18446744073709551615"] {
            assert_eq!(content_range(bad),None);
        }
    }
    #[test] fn validators() {
        assert!(strong_etag("\"abc\""));
        for bad in ["W/\"abc\"","abc","\"a b\"","\"a\"b\"","\"a\n\""] {
            assert!(!strong_etag(bad));
        }
        let s=Span{start:0,end:10};
        assert!(valid_response(206,"bytes 0-9/10",Some(10),None,s,10,"\"a\"","\"a\""));
        assert!(!valid_response(200,"bytes 0-9/10",Some(10),None,s,10,"\"a\"","\"a\""));
        assert!(!valid_response(206,"bytes 0-9/10",Some(9),None,s,10,"\"a\"","\"a\""));
        assert!(!valid_response(206,"bytes 0-9/10",Some(10),Some("gzip"),s,10,"\"a\"","\"a\""));
        assert!(!valid_response(206,"bytes 0-9/10",Some(10),None,s,10,"\"b\"","\"a\""));
    }
}
