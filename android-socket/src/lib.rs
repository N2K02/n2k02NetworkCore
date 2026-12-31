//! Experimental Android NDK transport primitives.
//! Only call with an authorized, validated Android Network handle.
//! Not an HTTP client, VPN policy controller, or cancellable transport.
#![deny(unsafe_op_in_unsafe_fn)]

#[cfg(target_os = "android")]
mod android {
    use socket2::{Domain, Protocol, Socket, Type};
    use std::{ffi::CString, io, net::{Ipv4Addr, Ipv6Addr, SocketAddr, SocketAddrV6, TcpStream},
        os::fd::AsRawFd, ptr, time::{Duration, Instant}};

    #[link(name = "android")]
    extern "C" {
        fn android_setsocknetwork(network: u64, fd: libc::c_int) -> libc::c_int;
        fn android_getaddrinfofornetwork(network: u64, node: *const libc::c_char,
            service: *const libc::c_char, hints: *const libc::addrinfo,
            result: *mut *mut libc::addrinfo) -> libc::c_int;
    }

    struct AddrList(*mut libc::addrinfo);
    impl Drop for AddrList {
        fn drop(&mut self) {
            if !self.0.is_null() {
                // SAFETY: ownership came from successful getaddrinfo.
                unsafe { libc::freeaddrinfo(self.0) };
            }
        }
    }

    /// DNS is explicitly scoped to this network. Android's synchronous DNS
    /// call can block; run off the UI thread. No DNS cancellation is provided.
    pub fn resolve(handle: u64, host: &str, port: u16) -> io::Result<Vec<SocketAddr>> {
        if handle == 0 || host.is_empty() || host.len() > 253 || port == 0 {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let host = CString::new(host).map_err(|_| io::ErrorKind::InvalidInput)?;
        let service = CString::new(port.to_string()).map_err(|_| io::ErrorKind::InvalidInput)?;
        // SAFETY: addrinfo is a C POD; zero is valid for unspecified hints.
        let mut hints: libc::addrinfo = unsafe { std::mem::zeroed() };
        hints.ai_family = libc::AF_UNSPEC;
        hints.ai_socktype = libc::SOCK_STREAM;
        hints.ai_protocol = libc::IPPROTO_TCP;
        hints.ai_flags = libc::AI_NUMERICSERV;
        let mut result = ptr::null_mut();
        // SAFETY: C strings and hints remain live; result is writable.
        let status = unsafe { android_getaddrinfofornetwork(handle, host.as_ptr(),
            service.as_ptr(), &hints, &mut result) };
        if status != 0 {
            return Err(io::Error::new(io::ErrorKind::Other, format!("network DNS error {status}")));
        }
        let list = AddrList(result);
        let mut out = Vec::new();
        let mut current = list.0;
        // Bound accepted addresses and traversal; system owns the list.
        for _ in 0..64 {
            // SAFETY: nodes belong to the valid list until AddrList drops.
            let Some(ai) = (unsafe { current.as_ref() }) else { break };
            if !ai.ai_addr.is_null() {
                let addr = match ai.ai_family {
                    libc::AF_INET if ai.ai_addrlen as usize >= std::mem::size_of::<libc::sockaddr_in>() => {
                        // SAFETY: family and size checked; unaligned read is allowed.
                        let a = unsafe { ptr::read_unaligned(ai.ai_addr.cast::<libc::sockaddr_in>()) };
                        Some(SocketAddr::from((Ipv4Addr::from(a.sin_addr.s_addr.to_ne_bytes()), u16::from_be(a.sin_port))))
                    }
                    libc::AF_INET6 if ai.ai_addrlen as usize >= std::mem::size_of::<libc::sockaddr_in6>() => {
                        // SAFETY: family and size checked.
                        let a = unsafe { ptr::read_unaligned(ai.ai_addr.cast::<libc::sockaddr_in6>()) };
                        Some(SocketAddr::V6(SocketAddrV6::new(Ipv6Addr::from(a.sin6_addr.s6_addr),
                            u16::from_be(a.sin6_port), u32::from_be(a.sin6_flowinfo), a.sin6_scope_id)))
                    }
                    _ => None,
                };
                if let Some(a) = addr {
                    if !out.contains(&a) { out.push(a); }
                    if out.len() >= 16 { break; }
                }
            }
            current = ai.ai_next;
        }
        if out.is_empty() { return Err(io::ErrorKind::NotFound.into()); }
        Ok(out)
    }

    /// Route a newly created socket before connecting. A failed bind never
    /// falls back to the default network. Timeout covers TCP, not DNS.
    pub fn connect(handle: u64, addresses: &[SocketAddr], timeout: Duration) -> io::Result<TcpStream> {
        if handle == 0 || timeout.is_zero() || timeout > Duration::from_secs(30) || addresses.is_empty() {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let start = Instant::now();
        let mut last = io::Error::from(io::ErrorKind::TimedOut);
        for addr in addresses.iter().take(16) {
            let remaining = timeout.saturating_sub(start.elapsed());
            if remaining.is_zero() { break; }
            let socket = Socket::new(Domain::for_address(*addr), Type::STREAM, Some(Protocol::TCP))?;
            // SAFETY: socket fd remains valid and uniquely owned here.
            if unsafe { android_setsocknetwork(handle, socket.as_raw_fd()) } != 0 {
                return Err(io::Error::last_os_error());
            }
            match socket.connect_timeout(&(*addr).into(), remaining.min(Duration::from_secs(3))) {
                Ok(()) => {
                    socket.set_read_timeout(Some(Duration::from_secs(15)))?;
                    socket.set_write_timeout(Some(Duration::from_secs(15)))?;
                    return Ok(socket.into());
                }
                Err(e) => last = e,
            }
        }
        Err(last)
    }
}

#[cfg(target_os = "android")]
pub use android::{connect, resolve};
