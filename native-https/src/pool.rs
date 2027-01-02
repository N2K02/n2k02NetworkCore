//! One origin, one explicit Android Network, one immutable TLS trust config.
//! A pool never shares sockets across trust contexts, network handles or sessions.
use super::{invalid,request_with_connection,response_buffered,sockets};
use n2k02_network_core::{Span,parallel::Cancel};
use rustls::{ClientConfig,ClientConnection,StreamOwned,pki_types::ServerName};
use std::{io::{self,BufReader,Write},net::{TcpStream,SocketAddr},sync::{Arc,Mutex,atomic::{AtomicUsize,Ordering}},time::{Duration,Instant}};
const MAX_ACTIVE:usize=4;
struct Active<'a>(&'a AtomicUsize);
impl Drop for Active<'_>{fn drop(&mut self){self.0.fetch_sub(1,Ordering::AcqRel);}}
fn admit(active:&AtomicUsize)->io::Result<Active<'_>>{
    active.fetch_update(Ordering::AcqRel,Ordering::Acquire,|n|if n<MAX_ACTIVE{Some(n+1)}else{None})
        .map(|_|Active(active)).map_err(|_|io::Error::new(io::ErrorKind::WouldBlock,"pool concurrency limit"))
}
struct Connection{
    reader:BufReader<StreamOwned<ClientConnection,TcpStream>>,
    _lease:sockets::OwnedLease,
    used:Instant,
    requests:u8,
}
pub struct SessionPool{
    handle:u64,host:String,config:Arc<ClientConfig>,
    registry:Arc<sockets::Registry>,idle:Mutex<Vec<Connection>>,active:AtomicUsize,
}
impl SessionPool{
    pub fn new(handle:u64,host:&str,config:Arc<ClientConfig>)->io::Result<Self>{
        if handle==0||!super::safe_host(host)||config.alpn_protocols.iter().any(|p|p.as_slice()!=b"http/1.1"){return Err(invalid())}
        ServerName::try_from(host.to_owned()).map_err(|_|invalid())?;
        Ok(Self{handle,host:host.into(),config,registry:Arc::new(sockets::Registry::default()),idle:Mutex::new(Vec::new()),active:AtomicUsize::new(0)})
    }
    fn check(&self,cancel:&Cancel)->io::Result<()>{cancel.check()?;self.registry.check()}
    fn connect(&self,cancel:&Cancel,addresses:&[SocketAddr])->io::Result<Connection>{
        self.check(cancel)?;
        if addresses.is_empty()||addresses.len()>16||addresses.iter().any(|a|a.port()!=443){return Err(invalid())}
        self.check(cancel)?;
        let stream=n2k02_android_socket::connect_checked(self.handle,addresses,Duration::from_secs(10),||self.check(cancel))?;
        let lease=self.registry.register_owned(&stream)?;
        let name=ServerName::try_from(self.host.clone()).map_err(|_|invalid())?;
        let tls=ClientConnection::new(self.config.clone(),name).map_err(|_|invalid())?;
        Ok(Connection{reader:BufReader::with_capacity(16384,StreamOwned::new(tls,stream)),_lease:lease,used:Instant::now(),requests:0})
    }
    /// Caller owns unpublished output and must discard it on any error. A
    /// failed/stale pooled connection is never retried into the same writer.
    pub fn fetch<W:Write>(&self,path:&str,span:Span,total:u64,etag:&str,out:W,cancel:&Cancel)->io::Result<u64>{
        self.fetch_with(path,span,total,etag,out,cancel,||n2k02_android_socket::resolve(self.handle,&self.host,443))
    }
    /// DNS results must come from this exact Network and origin. Android's cancellable
    /// DnsResolver bridge supplies them; no implicit/default-network DNS fallback.
    pub fn fetch_resolved<W:Write>(&self,path:&str,span:Span,total:u64,etag:&str,out:W,cancel:&Cancel,addresses:&[SocketAddr])->io::Result<u64>{
        self.fetch_with(path,span,total,etag,out,cancel,||Ok(addresses.to_vec()))
    }
    fn fetch_with<W:Write,F:FnOnce()->io::Result<Vec<SocketAddr>>>(&self,path:&str,span:Span,total:u64,etag:&str,out:W,cancel:&Cancel,resolve:F)->io::Result<u64>{
        self.check(cancel)?;
        let _active=admit(&self.active)?;
        let request=request_with_connection(&self.host,path,span,etag,true)?;
        let previous={
            let mut idle=self.idle.lock().map_err(|_|invalid())?;
            idle.retain(|c|c.used.elapsed()<Duration::from_secs(20)&&c.requests<32);
            idle.pop()
        };
        let mut conn=match previous{Some(c)=>c,None=>self.connect(cancel,&resolve()?)?};
        self.check(cancel)?;
        conn.reader.get_mut().write_all(request.as_bytes())?;
        conn.reader.get_mut().flush()?;
        let (n,reuse)=response_buffered(&mut conn.reader,out,span,total,etag,cancel)?;
        self.check(cancel)?;
        conn.requests+=1;conn.used=Instant::now();
        if reuse&&conn.requests<32{
            let mut idle=self.idle.lock().map_err(|_|invalid())?;
            self.check(cancel)?;
            if idle.len()<4{idle.push(conn);}
        }
        Ok(n)
    }
    /// Snapshot of actual connected socket leases managed by this pool.
    /// Includes active exchanges (including handshake) and reusable idle sockets.
    pub fn connection_counts(&self)->(usize,usize){
        let Ok(idle)=self.idle.lock()else{return (0,0)};
        let total=self.registry.connected_count();
        let idle=idle.len().min(total);
        (total-idle,idle)
    }
    /// Interrupt all connected reads and prevent new leases, including idle.
    /// Android synchronous DNS is still not interruptible.
    pub fn revoke(&self){
        self.registry.revoke();
        self.idle.lock().unwrap_or_else(|e|e.into_inner()).clear();
    }
}
impl Drop for SessionPool{fn drop(&mut self){self.revoke();}}

#[cfg(test)]
mod admission_tests{
    use super::*;
    #[test] fn bounded_and_released(){
        let active=AtomicUsize::new(0);
        let mut leases:Vec<_>=(0..MAX_ACTIVE).map(|_|admit(&active).unwrap()).collect();
        assert!(admit(&active).is_err());
        leases.pop();
        assert!(admit(&active).is_ok());
        drop(leases);
        assert_eq!(active.load(Ordering::Acquire),0);
    }
}
