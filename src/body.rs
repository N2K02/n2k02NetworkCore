//! Bounded staging of a single HTTP response body. Do not publish a staged
//! file unless metadata, exact length, cancellation and integrity checks pass.
use std::io::{self, Read, Write};

/// Copy exactly the declared payload, rejecting short and oversized bodies.
/// The reader must represent a framed HTTP body, not a raw persistent socket.
/// The writer is staging only; partial output on failure must be discarded.
/// Blocking reads require transport-level cancellation and deadlines.
pub fn stage_body<R: Read, W: Write, F: FnMut() -> bool>(
    mut reader: R, mut staging: W, length: u64, mut cancelled: F,
) -> io::Result<u64> {
    let mut remaining = length;
    let mut buf = [0u8; 16 * 1024];
    while remaining > 0 {
        if cancelled() { return Err(io::ErrorKind::Interrupted.into()); }
        let wanted = remaining.min(buf.len() as u64) as usize;
        let n = match reader.read(&mut buf[..wanted]) {
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            other => other?,
        };
        if n == 0 { return Err(io::ErrorKind::UnexpectedEof.into()); }
        if n > wanted { return Err(io::ErrorKind::InvalidData.into()); }
        if cancelled() { return Err(io::ErrorKind::Interrupted.into()); }
        staging.write_all(&buf[..n])?;
        remaining -= n as u64;
    }
    loop {
        if cancelled() { return Err(io::ErrorKind::Interrupted.into()); }
        match reader.read(&mut buf[..1]) {
            Ok(0) => break,
            Ok(_) => return Err(io::ErrorKind::InvalidData.into()),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        }
    }
    if cancelled() { return Err(io::ErrorKind::Interrupted.into()); }
    staging.flush()?;
    Ok(length)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn exact_and_large() {
        for len in [0, 1, 16384, 16385, 65536] {
            let input = vec![42u8; len];
            let mut out = Vec::new();
            assert_eq!(stage_body(&input[..], &mut out, len as u64, || false).unwrap(), len as u64);
            assert_eq!(out, input);
        }
    }
    #[test] fn rejects_short_and_extra() {
        let mut out = Vec::new();
        assert_eq!(stage_body(&b"abc"[..], &mut out, 4, || false).unwrap_err().kind(), io::ErrorKind::UnexpectedEof);
        out.clear();
        assert_eq!(stage_body(&b"abcd"[..], &mut out, 3, || false).unwrap_err().kind(), io::ErrorKind::InvalidData);
        assert_eq!(out, b"abc");
    }
    #[test] fn cancellation_before_write() {
        let mut out = Vec::new();
        let mut checks = 0;
        let err = stage_body(&b"abc"[..], &mut out, 3, || { checks += 1; checks >= 2 }).unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::Interrupted);
        assert!(out.is_empty());
    }
    #[test] fn propagates_writer_error() {
        struct Broken;
        impl Write for Broken {
            fn write(&mut self, _: &[u8]) -> io::Result<usize> { Err(io::ErrorKind::BrokenPipe.into()) }
            fn flush(&mut self) -> io::Result<()> { Ok(()) }
        }
        assert_eq!(stage_body(&b"x"[..], Broken, 1, || false).unwrap_err().kind(), io::ErrorKind::BrokenPipe);
    }
}
