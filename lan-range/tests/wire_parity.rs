mod reference;
use n2k02_networkcore_lan::{parse, Policy, Range};

fn reference_range(v: reference::Range) -> Range {
    match v {
        reference::Range::Full => Range::Full,
        reference::Range::Part(start, end) => Range::Part(start, end),
        reference::Range::Unsatisfiable => Range::Unsatisfiable,
        reference::Range::Fallback => Range::Fallback,
    }
}
fn check(bytes: &[u8], total: i64) {
    for (policy, baseline) in [(Policy::Movie, reference::Policy::Movie), (Policy::Cast, reference::Policy::Cast)] {
        let actual = parse(bytes, total, policy);
        assert_eq!(actual, reference_range(reference::parse(bytes, total, baseline)), "{policy:?} total={total} bytes={bytes:?}");
        if let Range::Part(start, end) = actual {
            assert!(0 <= start && start <= end && end < total);
            let length = end.checked_sub(start).and_then(|delta| delta.checked_add(1)).unwrap();
            assert!(length <= total);
        }
    }
}

#[test]
fn old_parser_parity_numeric_whitespace_and_malformed() {
    let totals = [-1, 0, 1, 100, i64::MAX];
    let numbers = ["", "0", "00", "1", "99", "100", "9223372036854775806", "9223372036854775807", "9223372036854775808", "18446744073709551615", "-1", "+1", "x", "00000000000000000000000001"];
    let templates = ["bytes={A}-{B}", " bytes={A}-{B} ", "BYTES = {A} - {B}", "bytes={A}-{B},1-2", "bytes= {A} - {B} ", "bytes={A}-{B}\\0", "bytes={A}--{B}", "bytes={A}-{B}\\r\\n", "bytes={A}-{B},", "Bytes={A}-{B}"];
    for total in totals {
        for a in numbers {
            for b in numbers {
                for template in templates {
                    let header = template.replace("{A}", a).replace("{B}", b).replace("\\0", "\0").replace("\\r", "\r").replace("\\n", "\n");
                    check(header.as_bytes(), total);
                }
            }
        }
        for header in ["", " \t\r\n", "bytes=-", "bytes=é-1", "bytes=１-２", "\u{00a0}bytes=0-5\u{00a0}", "bytes=4-5\0", "bytes=\u{1f600}-2"] { check(header.as_bytes(), total); }
        check(&vec![b'0';4096], total);
        check(&vec![b'0';4097], total);
    }
    // Deterministic adversarial bytes independent of UTF-8/ASCII, preserving fallback.
    let mut rng = 0x42b781232e63_u64;
    for len in 0..120 {
        for _ in 0..450 {
            let mut bytes = vec![0;len];
            for b in &mut bytes {
                rng = rng.wrapping_mul(6364136223846793005).wrapping_add(1);
                *b = (rng >> 32) as u8;
            }
            check(&bytes, 100);
        }
    }
}

#[test]
fn movie_strict_cast_compat_wire_contract() {
    use Policy::*;
    use Range::*;
    for (header, strict, cast) in [(b"".as_slice(), Full, Full), (b"bytes=1-3", Part(1,3), Part(1,3)), (b"bytes=-5", Part(95,99), Part(95,99)), (b"bytes=100-", Unsatisfiable, Unsatisfiable), (b"bytes=1-0",Unsatisfiable,Unsatisfiable), (b"bytes=1-3,4-5", Unsatisfiable, Full), (b"BYTES = 1 - 3",Unsatisfiable,Part(1,3)), (b"bytes=1-9223372036854775808", Unsatisfiable,Part(1,99)), (b"bytes=-9223372036854775808",Unsatisfiable,Part(0,99)), (b"bytes=9223372036854775808-",Unsatisfiable,Unsatisfiable), (b"bytes=-0",Unsatisfiable,Unsatisfiable)] {
        assert_eq!(parse(header,100,Movie),strict);
        assert_eq!(parse(header,100,Cast),cast);
    }
    for policy in [Movie,Cast] {
        assert_eq!(parse("bytes=é-1".as_bytes(),100,policy), Fallback);
        assert_eq!(parse(&vec![b'0';4097],100,policy),Fallback);
        assert_eq!(parse(b"bytes=0-",0,policy),Unsatisfiable);
        assert_eq!(parse(b"bytes=9223372036854775806-",i64::MAX,policy),Part(i64::MAX-1,i64::MAX-1));
    }
}
