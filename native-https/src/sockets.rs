//! Session-scoped connected socket revocation. DNS and TCP connect are not
//! interrupted by this registry; registration fails closed after revocation.
use std::{collections::HashMap,io,net::{Shutdown,TcpStream},sync::{Arc,Mutex}};
#[derive(Default)]
struct State{closed:bool,next:u64,sockets:HashMap<u64,TcpStream>}
#[derive(Default)]
pub struct Registry{state:Mutex<State>}
pub struct Lease<'a>{registry:&'a Registry,id:u64}
pub struct OwnedLease{registry:Arc<Registry>,id:u64}
fn stopped()->io::Error{io::ErrorKind::Interrupted.into()}
impl Registry{
    /// Current registered connected socket leases (not OS-wide traffic).
    pub fn connected_count(&self)->usize{self.state.lock().map(|s|s.sockets.len()).unwrap_or(0)}
    pub fn check(&self)->io::Result<()>{
        let s=self.state.lock().map_err(|_|stopped())?;
        if s.closed{Err(stopped())}else{Ok(())}
    }
    fn insert(&self,stream:&TcpStream)->io::Result<u64>{
        let mut s=self.state.lock().map_err(|_|stopped())?;
        if s.closed{let _=stream.shutdown(Shutdown::Both);return Err(stopped())}
        if s.sockets.len()>=32{return Err(io::ErrorKind::WouldBlock.into())}
        let id=s.next.checked_add(1).ok_or_else(stopped)?;
        s.next=id;s.sockets.insert(id,stream.try_clone()?);
        Ok(id)
    }
    pub fn register(&self,stream:&TcpStream)->io::Result<Lease<'_>>{Ok(Lease{registry:self,id:self.insert(stream)?})}
    pub fn register_owned(self:&Arc<Self>,stream:&TcpStream)->io::Result<OwnedLease>{Ok(OwnedLease{registry:self.clone(),id:self.insert(stream)?})}
    pub fn revoke(&self){
        let mut s=self.state.lock().unwrap_or_else(|e|e.into_inner());
        s.closed=true;
        for (_,socket) in s.sockets.drain(){let _=socket.shutdown(Shutdown::Both);}
    }
}
impl Drop for Lease<'_>{
    fn drop(&mut self){self.registry.state.lock().unwrap_or_else(|e|e.into_inner()).sockets.remove(&self.id);}
}
impl Drop for OwnedLease{
    fn drop(&mut self){self.registry.state.lock().unwrap_or_else(|e|e.into_inner()).sockets.remove(&self.id);}
}
impl Drop for Registry{fn drop(&mut self){self.revoke()}}
#[cfg(test)]
mod tests{
    use super::*;
    use std::{net::TcpListener,io::{Read,Write},time::Duration};
    fn pair()->(TcpStream,TcpStream){
        let listener=TcpListener::bind("127.0.0.1:0").unwrap();
        let client=TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (server,_)=listener.accept().unwrap();(client,server)
    }
    #[test]fn revoke_closes_and_rejects(){
        let r=Registry::default();let (mut a,mut b)=pair();
        assert_eq!(r.connected_count(),0);
        let _lease=r.register(&a).unwrap();
        assert_eq!(r.connected_count(),1);
        b.write_all(b"x").unwrap();let mut buf=[0];a.read_exact(&mut buf).unwrap();
        r.revoke();assert!(r.check().is_err());assert_eq!(r.connected_count(),0);
        b.set_read_timeout(Some(Duration::from_secs(1))).unwrap();
        assert_eq!(b.read(&mut buf).unwrap(),0);
        let (c,_)=pair();assert!(r.register(&c).is_err());
    }
    #[test]fn released_socket_not_revoked(){
        let r=Registry::default();let (mut a,mut b)=pair();
        drop(r.register(&a).unwrap());assert_eq!(r.connected_count(),0);r.revoke();
        b.write_all(b"x").unwrap();let mut buf=[0];a.read_exact(&mut buf).unwrap();assert_eq!(buf,[b'x']);
    }
}
