//! Bounded work leasing. A lease is not a socket or a durable download journal.
use crate::{BoostPolicy, Span, plan_ranges};
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Path { Wifi, Cellular }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Lease { pub id: u64, pub span: Span, pub path: Path }
pub struct Scheduler {
    pending: Vec<Span>, active: Vec<Lease>, next: u64,
    completed: u64, cellular_remaining: u64, max_active: usize,
}
impl Scheduler {
    pub fn new(size: u64, parts: usize, min_chunk: u64, max_active: usize, budget: u64) -> Self {
        Self {pending: plan_ranges(size,parts,min_chunk), active:Vec::new(),
            next:1, completed:0, cellular_remaining:budget, max_active:max_active.clamp(1,32)}
    }
    /// Reserve a full span's payload budget before issuing cellular work.
    /// Budget is deliberately not refunded on failure: actual wire usage can
    /// exceed payload due to protocol overhead. Host must meter separately.
    pub fn lease(&mut self, path: Path, policy: BoostPolicy, near: u64) -> Option<Lease> {
        if self.active.len() >= self.max_active { return None; }
        if path == Path::Wifi && !policy.wifi_validated { return None; }
        if path == Path::Cellular && !policy.allowed() { return None; }
        let limit=self.cellular_remaining.min(policy.remaining_cellular_bytes);
        let index=self.pending.iter().enumerate().filter(|(_,s)|
            path==Path::Wifi || s.end-s.start<=limit)
            .min_by_key(|(_,s)| if near>=s.start && near<s.end {0} else {near.abs_diff(s.start)})
            .map(|(i,_)|i)?;
        let next=self.next.checked_add(1)?;
        let span=self.pending.swap_remove(index);
        if path==Path::Cellular {self.cellular_remaining-=span.end-span.start;}
        let lease=Lease{id:self.next,span,path}; self.next=next; self.active.push(lease);
        Some(lease)
    }
    /// Call only after validating response identity, body length and durable writes.
    /// Short or oversized bodies requeue the whole span; no partial commit.
    pub fn finish(&mut self, id:u64, verified_bytes:u64) -> bool {
        let Some(i)=self.active.iter().position(|l|l.id==id) else{return false};
        let l=self.active.swap_remove(i);
        if verified_bytes!=l.span.end-l.span.start {self.pending.push(l.span);return false;}
        self.completed+=verified_bytes; true
    }
    /// Invalidate cellular leases on a policy change. Caller MUST cancel sockets
    /// and discard stale writes before allowing the requeued span to be written.
    pub fn revoke_cellular(&mut self)->Vec<Lease>{
        let mut revoked=Vec::new();
        let mut i=0;
        while i<self.active.len(){
            if self.active[i].path==Path::Cellular {
                let l=self.active.swap_remove(i);self.pending.push(l.span);revoked.push(l);
            } else {i+=1;}
        }
        revoked
    }
    pub fn completed(&self)->u64{self.completed}
    pub fn remaining_cellular(&self)->u64{self.cellular_remaining}
}
#[cfg(test)]
mod tests {
    use super::*;
    fn allowed()->BoostPolicy{BoostPolicy{opted_in:true,wifi_validated:true,cellular_validated:true,remaining_cellular_bytes:100,..Default::default()}}
    #[test] fn reserve_and_revoke(){
        let mut s=Scheduler::new(100,4,1,2,25);
        let c=s.lease(Path::Cellular,allowed(),0).unwrap();
        assert_eq!(s.remaining_cellular(),0);
        assert!(s.lease(Path::Cellular,allowed(),25).is_none());
        assert_eq!(s.revoke_cellular(),vec![c]);
        assert!(!s.finish(c.id,25));
        let w=s.lease(Path::Wifi,allowed(),0).unwrap();
        assert_eq!(w.span,c.span);
        assert!(s.finish(w.id,25));assert_eq!(s.completed(),25);
        assert!(!s.finish(w.id,25));
    }
    #[test] fn bounded_and_retry(){
        let mut s=Scheduler::new(20,2,1,1,100);
        assert!(s.lease(Path::Cellular,BoostPolicy::default(),0).is_none());
        let a=s.lease(Path::Wifi,allowed(),0).unwrap();
        assert!(s.lease(Path::Wifi,allowed(),10).is_none());
        assert!(!s.finish(a.id,9));assert_eq!(s.completed(),0);
        let b=s.lease(Path::Wifi,allowed(),0).unwrap();
        assert_eq!(a.span,b.span);assert_ne!(a.id,b.id);
        assert!(s.finish(b.id,10));
        let c=s.lease(Path::Wifi,allowed(),10).unwrap();
        assert!(s.finish(c.id,10));assert_eq!(s.completed(),20);
        assert!(s.lease(Path::Wifi,allowed(),0).is_none());
    }
}
