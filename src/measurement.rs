//! Session-scoped application payload metrics and strict network policy.
//! Android host owns Network handles, consent, socket cancellation and monotonic clock.
use std::sync::{Mutex, atomic::{AtomicU64, Ordering}};
static NEXT_SESSION: AtomicU64 = AtomicU64::new(1);
const MAX_REQUESTS: u64 = 4096;
const MAX_ACTIVE: usize = 32;
const MAX_REQUEST: u64 = 512 * 1024 * 1024;
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Link { Default, Wifi, Cellular }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RouteMode { Default, WifiOnly, CellularOnly, Combined }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Direction { Download, Upload, TcpProbe }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StopReason { Background, RouteChanged, VpnOrProxy, Roaming, DataSaver, BatterySaver, ThermalLimited, BudgetDenied, UserCancelled, TimeExpired }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LeaseError { Policy(StopReason), Closed, Invalid, Limit, Stale, WrongDirection, Clock, Overflow }
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub struct Policy {
    pub foreground: bool, pub user_started: bool, pub mobile_opt_in: bool,
    pub wifi_validated: bool, pub cellular_validated: bool,
    pub vpn_or_proxy: bool, pub roaming: bool, pub data_saver: bool,
    pub battery_saver: bool, pub thermal_limited: bool,
}
impl RouteMode {
    pub fn includes(self, link: Link) -> bool {
        matches!((self, link), (Self::Default, Link::Default) |
            (Self::WifiOnly, Link::Wifi) | (Self::CellularOnly, Link::Cellular) |
            (Self::Combined, Link::Wifi | Link::Cellular))
    }
    fn uses_cell(self)->bool{self.includes(Link::Cellular)}
    fn gate(self,p:Policy)->Result<(),StopReason>{
        if !p.foreground || !p.user_started{return Err(StopReason::Background)}
        // Ordinary platform-selected path, including VPN, is not replaced.
        if self==Self::Default{return Ok(())}
        if p.vpn_or_proxy{return Err(StopReason::VpnOrProxy)}
        if self.includes(Link::Wifi)&&!p.wifi_validated{return Err(StopReason::RouteChanged)}
        if self.uses_cell(){
            if !p.mobile_opt_in{return Err(StopReason::BudgetDenied)}
            if !p.cellular_validated{return Err(StopReason::RouteChanged)}
            if p.roaming{return Err(StopReason::Roaming)}
            if p.data_saver{return Err(StopReason::DataSaver)}
            if p.battery_saver{return Err(StopReason::BatterySaver)}
            if p.thermal_limited{return Err(StopReason::ThermalLimited)}
        }
        Ok(())
    }
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Ticket { owner:u64,id:u64,generation:u64,pub link:Link,pub direction:Direction,pub max_payload:u64 }
impl Ticket{pub fn id(self)->u64{self.id}}
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct LinkCounters {
    pub received_payload:u64,pub sent_payload:u64,pub acknowledged_upload:u64,pub reserved_mobile_payload:u64,
    pub active_requests:u32,pub completed_requests:u64,pub failed_requests:u64,
    pub latency_probes:u64,pub successful_latency_probes:u64,pub sum_tcp_latency_ns:u128,
}
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Snapshot {
    pub started_ns:u64,pub sampled_ns:u64,pub mode:RouteMode,
    pub wifi:LinkCounters,pub cellular:LinkCounters,pub default:LinkCounters,
    pub mobile_cap_payload:u64,pub mobile_reserved_payload:u64,pub stopped:Option<StopReason>,pub sealed:bool,
}
#[derive(Clone,Copy,Debug)]
struct Pending {ticket:Ticket,moved:u64}

// IDs never repeat within a session, but active IDs can be far apart.
// A byte per possible ID maps to one of 32 reusable slots (zero = absent).
// The free mask finds an unused slot without a tree traversal or allocation.
// Storage is reserved once with State, rather than allocating on each issue.
struct PendingLedger {
    slots:[Option<Pending>;MAX_ACTIVE],
    by_id:[u8;MAX_REQUESTS as usize],
    free:u32,
}
impl PendingLedger {
    fn new()->Self{
        Self{slots:[None;MAX_ACTIVE],by_id:[0;MAX_REQUESTS as usize],free:u32::MAX}
    }
    fn index(id:u64)->Option<usize>{
        usize::try_from(id.checked_sub(1)?).ok().filter(|&i|i<MAX_REQUESTS as usize)
    }
    fn slot(&self,id:u64)->Option<usize>{
        let slot=usize::from(self.by_id[Self::index(id)?]).checked_sub(1)?;
        // Check the actual ticket as well as the index before accessing it.
        self.slots.get(slot)?.as_ref().filter(|p|p.ticket.id==id)?;
        Some(slot)
    }
    fn get(&self,id:u64)->Option<&Pending>{self.slots[self.slot(id)?].as_ref()}
    fn get_mut(&mut self,id:u64)->Option<&mut Pending>{
        let slot=self.slot(id)?;
        self.slots[slot].as_mut()
    }
    // Check availability before a durable quota reservation. Only the
    // session mutex owner can change the ledger between prepare and insert.
    fn prepare(&self,id:u64)->Option<(usize,usize)>{
        let index=Self::index(id)?;
        if self.free==0||self.by_id[index]!=0{return None}
        Some((index,self.free.trailing_zeros() as usize))
    }
    fn insert(&mut self,index:usize,slot:usize,pending:Pending){
        self.slots[slot]=Some(pending);
        self.by_id[index]=(slot+1) as u8;
        self.free&=!(1u32<<slot);
    }
    fn remove(&mut self,id:u64){
        if let Some(slot)=self.slot(id){
            self.slots[slot]=None;
            // slot() already validated that this ID is in the bounded index.
            self.by_id[(id-1) as usize]=0;
            self.free|=1u32<<slot;
        }
    }
    fn clear(&mut self){
        self.slots.fill(None);
        self.by_id.fill(0);
        self.free=u32::MAX;
    }
}
struct State {
    owner:u64,generation:u64,next_id:u64,started_ns:u64,sampled_ns:u64,deadline_ns:u64,
    mode:RouteMode,policy:Policy,mobile_cap:u64,mobile_reserved:u64,counters:[LinkCounters;3],
    pending:PendingLedger,stopped:Option<StopReason>,sealed:bool,
}
fn idx(link:Link)->usize{match link{Link::Default=>0,Link::Wifi=>1,Link::Cellular=>2}}
fn add(field:&mut u64,n:u64)->Result<(),LeaseError>{
    *field=field.checked_add(n).ok_or(LeaseError::Overflow)?;Ok(())
}
impl State{
    fn finish(&mut self,reason:Option<StopReason>){
        self.sealed=true;self.stopped=reason;self.generation=self.generation.saturating_add(1);
        self.pending.clear();for c in &mut self.counters{c.active_requests=0}
    }
    fn check(&mut self,now_ns:u64)->Result<(),LeaseError>{
        if self.sealed{return Err(LeaseError::Closed)}
        // Concurrent workers may enter the mutex out of timestamp order. Clamp
        // observations to the latest session clock, not backwards; sampled
        // intervals must be based on a host-monotonic clock.
        let now=now_ns.max(self.sampled_ns);
        if now>=self.deadline_ns{
            self.sampled_ns=self.deadline_ns;self.finish(Some(StopReason::TimeExpired));
            return Err(LeaseError::Policy(StopReason::TimeExpired))
        }
        self.sampled_ns=now;self.mode.gate(self.policy).map_err(|reason|{
            self.finish(Some(reason));LeaseError::Policy(reason)
        })
    }
    fn pending(&self,ticket:Ticket)->Result<&Pending,LeaseError>{
        let p=self.pending.get(ticket.id).ok_or(LeaseError::Stale)?;
        if p.ticket!=ticket||ticket.generation!=self.generation{return Err(LeaseError::Stale)}Ok(p)
    }
    fn snap(&self)->Snapshot{Snapshot{
        started_ns:self.started_ns,sampled_ns:self.sampled_ns,mode:self.mode,default:self.counters[0],
        wifi:self.counters[1],cellular:self.counters[2],mobile_cap_payload:self.mobile_cap,
        mobile_reserved_payload:self.mobile_reserved,stopped:self.stopped,sealed:self.sealed,
    }}
}
/// Host must close actual transports on revocation. Reservations are
/// conservative application payload caps, NOT network-layer/wire quotas.
/// The reservation callback must commit its persistent quota before returning.
pub struct MeasurementSession { inner:Mutex<State> }
impl MeasurementSession {
    pub fn start(mode:RouteMode,policy:Policy,start_ns:u64,duration_ns:u64,mobile_cap:u64)->Result<Self,LeaseError>{
        if duration_ns==0||duration_ns>120_000_000_000{return Err(LeaseError::Invalid)}
        mode.gate(policy).map_err(LeaseError::Policy)?;
        if mode.uses_cell()&&mobile_cap==0{return Err(LeaseError::Policy(StopReason::BudgetDenied))}
        let deadline_ns=start_ns.checked_add(duration_ns).ok_or(LeaseError::Overflow)?;
        let owner=NEXT_SESSION.fetch_update(Ordering::Relaxed,Ordering::Relaxed,|n|n.checked_add(1)).map_err(|_|LeaseError::Overflow)?;
        Ok(Self{inner:Mutex::new(State{owner,generation:1,next_id:1,started_ns:start_ns,sampled_ns:start_ns,
            deadline_ns,mode,policy,mobile_cap,mobile_reserved:0,counters:[LinkCounters::default();3],
            pending:PendingLedger::new(),stopped:None,sealed:false})})
    }
    pub fn update_policy(&self,policy:Policy,now_ns:u64)->Result<(),LeaseError>{
        let mut s=self.inner.lock().map_err(|_|LeaseError::Closed)?;s.policy=policy;s.check(now_ns)
    }
    pub fn issue<F:FnOnce(u64)->bool>(&self,link:Link,direction:Direction,max_payload:u64,now_ns:u64,reserve_mobile:F)->Result<Ticket,LeaseError>{
        let mut s=self.inner.lock().map_err(|_|LeaseError::Closed)?;s.check(now_ns)?;
        if !s.mode.includes(link){return Err(LeaseError::Invalid)}
        if direction==Direction::TcpProbe{
            if max_payload!=0{return Err(LeaseError::Invalid)}
        }else if max_payload==0||max_payload>MAX_REQUEST{return Err(LeaseError::Invalid)}
        let id=s.next_id;
        let (index,slot)=s.pending.prepare(id).ok_or(LeaseError::Limit)?;
        let next_id=id.checked_add(1).ok_or(LeaseError::Overflow)?;
        if link==Link::Cellular{
            if s.mobile_reserved>=s.mobile_cap{return Err(LeaseError::Policy(StopReason::BudgetDenied))}
            if max_payload>0{
                let next=s.mobile_reserved.checked_add(max_payload).ok_or(LeaseError::Overflow)?;
                if next>s.mobile_cap||!reserve_mobile(max_payload){return Err(LeaseError::Policy(StopReason::BudgetDenied))}
                s.mobile_reserved=next;add(&mut s.counters[idx(link)].reserved_mobile_payload,max_payload)?;
            }
        }
        s.next_id=next_id;let ticket=Ticket{owner:s.owner,id,generation:s.generation,link,direction,max_payload};
        s.pending.insert(index,slot,Pending{ticket,moved:0});s.counters[idx(link)].active_requests+=1;Ok(ticket)
    }
    // One worker owns a ticket. Bound every application read/write to the
    // result; TCP buffering and TLS overhead are not application payload.
    pub fn ticket(&self,id:u64)->Result<Ticket,LeaseError>{
        let s=self.inner.lock().map_err(|_|LeaseError::Closed)?;
        s.pending.get(id).map(|p|p.ticket).ok_or(LeaseError::Stale)
    }
    pub fn allow(&self,ticket:Ticket,now_ns:u64)->Result<u64,LeaseError>{
        let mut s=self.inner.lock().map_err(|_|LeaseError::Closed)?;s.check(now_ns)?;
        let p=s.pending(ticket)?;
        if ticket.direction==Direction::TcpProbe{return Err(LeaseError::WrongDirection)}
        Ok(ticket.max_payload-p.moved)
    }
    pub fn record(&self,ticket:Ticket,bytes:u64,now_ns:u64)->Result<(),LeaseError>{
        let mut s=self.inner.lock().map_err(|_|LeaseError::Closed)?;s.check(now_ns)?;
        if ticket.direction==Direction::TcpProbe{return Err(LeaseError::WrongDirection)}
        if bytes==0{return Err(LeaseError::Invalid)}
        let p=s.pending(ticket)?;
        let next=p.moved.checked_add(bytes).ok_or(LeaseError::Overflow)?;
        if next>ticket.max_payload{ s.finish(Some(StopReason::BudgetDenied));return Err(LeaseError::Limit) }
        let c=&mut s.counters[idx(ticket.link)];
        if ticket.direction==Direction::Download{add(&mut c.received_payload,bytes)?}else{add(&mut c.sent_payload,bytes)?}
        s.pending.get_mut(ticket.id).ok_or(LeaseError::Stale)?.moved=next;Ok(())
    }
    // Upload bytes are acknowledged only once, after a successful server response.
    pub fn complete(&self,ticket:Ticket,success:bool,acknowledged_upload:u64,now_ns:u64)->Result<(),LeaseError>{
        let mut s=self.inner.lock().map_err(|_|LeaseError::Closed)?;s.check(now_ns)?;
        if ticket.direction==Direction::TcpProbe{return Err(LeaseError::WrongDirection)}
        let p=*s.pending(ticket)?;
        if acknowledged_upload>p.moved||(!success&&acknowledged_upload!=0)||
            (ticket.direction!=Direction::Upload&&acknowledged_upload!=0){return Err(LeaseError::Invalid)}
        let c=&mut s.counters[idx(ticket.link)];add(&mut c.acknowledged_upload,acknowledged_upload)?;
        if success{add(&mut c.completed_requests,1)?}else{add(&mut c.failed_requests,1)?}
        c.active_requests-=1;s.pending.remove(ticket.id);Ok(())
    }
    pub fn complete_probe(&self,ticket:Ticket,latency_ns:Option<u64>,now_ns:u64)->Result<(),LeaseError>{
        let mut s=self.inner.lock().map_err(|_|LeaseError::Closed)?;s.check(now_ns)?;
        if ticket.direction!=Direction::TcpProbe{return Err(LeaseError::WrongDirection)}
        s.pending(ticket)?;
        if latency_ns.is_some_and(|ns|ns>120_000_000_000){return Err(LeaseError::Invalid)}
        let c=&mut s.counters[idx(ticket.link)];add(&mut c.latency_probes,1)?;
        if let Some(ns)=latency_ns{
            add(&mut c.successful_latency_probes,1)?;
            c.sum_tcp_latency_ns=c.sum_tcp_latency_ns.checked_add(u128::from(ns)).ok_or(LeaseError::Overflow)?;
        }
        c.active_requests-=1;s.pending.remove(ticket.id);Ok(())
    }
    // All route rates must use the same sampled monotonic window.
    pub fn sample(&self,now_ns:u64)->Result<Snapshot,LeaseError>{
        let mut s=self.inner.lock().map_err(|_|LeaseError::Closed)?;
        if !s.sealed{s.check(now_ns)?}Ok(s.snap())
    }
    pub fn seal(&self,now_ns:u64)->Result<Snapshot,LeaseError>{
        let mut s=self.inner.lock().map_err(|_|LeaseError::Closed)?;s.check(now_ns)?;
        s.finish(None);Ok(s.snap())
    }
    pub fn revoke(&self,reason:StopReason){
        if let Ok(mut s)=self.inner.lock(){if !s.sealed{s.finish(Some(reason));}}
    }
}
#[cfg(test)]
mod tests{
    use super::*;
    use std::{sync::{Arc,atomic::{AtomicU64,Ordering}},thread};
    fn policy()->Policy{Policy{foreground:true,user_started:true,mobile_opt_in:true,wifi_validated:true,cellular_validated:true,..Policy::default()}}
    fn session(cap:u64)->MeasurementSession{MeasurementSession::start(RouteMode::Combined,policy(),0,100_000_000_000,cap).unwrap()}
    #[test] fn modes_are_strict(){
        for (mode,expected) in [(RouteMode::Default,[true,false,false]),(RouteMode::WifiOnly,[false,true,false]),
            (RouteMode::CellularOnly,[false,false,true]),(RouteMode::Combined,[false,true,true])]{
            for(link,yes)in[Link::Default,Link::Wifi,Link::Cellular].into_iter().zip(expected){assert_eq!(mode.includes(link),yes)}
        }
    }
    #[test] fn every_policy_blocker_denies_mobile(){
        let p=policy();
        for blocked in [Policy{foreground:false,..p},Policy{user_started:false,..p},
            Policy{mobile_opt_in:false,..p},Policy{wifi_validated:false,..p},Policy{cellular_validated:false,..p},
            Policy{vpn_or_proxy:true,..p},Policy{roaming:true,..p},Policy{data_saver:true,..p},Policy{battery_saver:true,..p},Policy{thermal_limited:true,..p}]{
            assert!(MeasurementSession::start(RouteMode::Combined,blocked,0,10,1).is_err())
        }
        assert!(MeasurementSession::start(RouteMode::Combined,p,0,10,0).is_err());
        assert!(MeasurementSession::start(RouteMode::Default,Policy{vpn_or_proxy:true,..p},0,10,0).is_ok());
    }
    #[test] fn reservations_before_socket_and_concurrent_budget(){
        let s=Arc::new(session(100));let reserved=Arc::new(AtomicU64::new(0));
        let threads:Vec<_>=(0..20).map(|_|{let s=s.clone();let r=reserved.clone();thread::spawn(move||
            s.issue(Link::Cellular,Direction::Download,10,0,|n|{r.fetch_add(n,Ordering::Relaxed);true}).is_ok())}).collect();
        assert_eq!(threads.into_iter().map(|t|t.join().unwrap()).filter(|x|*x).count(),10);
        assert_eq!(reserved.load(Ordering::Relaxed),100);assert_eq!(s.sample(1).unwrap().mobile_reserved_payload,100);
    }
    #[test]fn durable_budget_denial_no_ticket(){
        let s=session(100);assert!(s.issue(Link::Cellular,Direction::Upload,20,1,|_|false).is_err());
        let x=s.sample(1).unwrap();assert_eq!(x.cellular.active_requests,0);assert_eq!(x.mobile_reserved_payload,0);
    }
    #[test]fn received_and_ack_are_distinct(){
        let s=session(100);let w=s.issue(Link::Wifi,Direction::Download,20,1,|_|panic!()).unwrap();
        let c=s.issue(Link::Cellular,Direction::Upload,30,1,|_|true).unwrap();
        assert_eq!(s.allow(w,1),Ok(20));s.record(w,7,2).unwrap();assert_eq!(s.allow(w,2),Ok(13));
        s.record(c,20,2).unwrap();assert_eq!(s.sample(2).unwrap().cellular.acknowledged_upload,0);
        s.complete(c,true,15,3).unwrap();s.complete(w,true,0,3).unwrap();
        assert_eq!(s.complete(c,true,15,3),Err(LeaseError::Stale));
        let x=s.sample(4).unwrap();assert_eq!((x.wifi.received_payload,x.cellular.sent_payload,x.cellular.acknowledged_upload),(7,20,15));
        assert_eq!(x.mobile_reserved_payload,30);
    }
    #[test]fn failed_upload_zero_ack_and_retains_reservation(){
        let s=session(30);let t=s.issue(Link::Cellular,Direction::Upload,30,0,|_|true).unwrap();
        s.record(t,20,1).unwrap();assert!(s.complete(t,false,1,1).is_err());s.complete(t,false,0,1).unwrap();
        let x=s.sample(1).unwrap();assert_eq!(x.cellular.sent_payload,20);assert_eq!(x.cellular.acknowledged_upload,0);
        assert_eq!(x.cellular.failed_requests,1);assert_eq!(x.mobile_reserved_payload,30);
    }
    #[test]fn over_budget_revokes_without_counting_invalid_chunk(){
        let s=session(30);let t=s.issue(Link::Cellular,Direction::Download,30,0,|_|true).unwrap();
        assert_eq!(s.record(t,31,1),Err(LeaseError::Limit));let x=s.sample(2).unwrap();
        assert_eq!(x.cellular.received_payload,0);assert_eq!(x.cellular.active_requests,0);assert_eq!(x.stopped,Some(StopReason::BudgetDenied));
        assert_eq!(s.record(t,1,2),Err(LeaseError::Closed));
    }
    #[test]fn no_fallback_or_ack_after_revocation(){
        let s=session(100);let c=s.issue(Link::Cellular,Direction::Upload,20,1,|_|true).unwrap();s.record(c,5,2).unwrap();
        assert_eq!(s.update_policy(Policy{cellular_validated:false,..policy()},3),Err(LeaseError::Policy(StopReason::RouteChanged)));
        assert_eq!(s.complete(c,true,5,3),Err(LeaseError::Closed));assert!(s.issue(Link::Wifi,Direction::Download,1,4,|_|true).is_err());
        let x=s.sample(10).unwrap();assert_eq!(x.sampled_ns,3);assert_eq!(x.cellular.active_requests,0);
        assert_eq!(x.cellular.acknowledged_upload,0);assert_eq!(x.stopped,Some(StopReason::RouteChanged));
    }
    #[test]fn latency_separate_per_link(){
        let s=session(100);let a=s.issue(Link::Wifi,Direction::TcpProbe,0,0,|_|true).unwrap();
        let b=s.issue(Link::Cellular,Direction::TcpProbe,0,0,|_|panic!()).unwrap();
        s.complete_probe(a,Some(20_000_000),2).unwrap();s.complete_probe(b,None,2).unwrap();
        let x=s.sample(2).unwrap();assert_eq!(x.wifi.successful_latency_probes,1);assert_eq!(x.wifi.sum_tcp_latency_ns,20_000_000);
        assert_eq!(x.cellular.latency_probes,1);assert_eq!(x.cellular.successful_latency_probes,0);assert_eq!(x.mobile_reserved_payload,0);
    }
    #[test]fn active_requests_bounded_and_sealed(){
        let s=session(100);for _ in 0..MAX_ACTIVE{s.issue(Link::Wifi,Direction::Download,1,1,|_|true).unwrap();}
        assert_eq!(s.issue(Link::Cellular,Direction::Download,1,1,|_|true),Err(LeaseError::Limit));
        let x=s.seal(2).unwrap();assert_eq!(x.wifi.active_requests,0);assert_eq!(x.stopped,None);
        assert_eq!(s.sample(5).unwrap().sampled_ns,2);
    }
    #[test]fn cross_session_tickets_not_accepted(){
        let a=session(30);let b=session(30);let ta=a.issue(Link::Wifi,Direction::Download,10,0,|_|true).unwrap();
        b.issue(Link::Wifi,Direction::Download,10,0,|_|true).unwrap();
        assert_eq!(b.record(ta,1,1),Err(LeaseError::Stale));
    }
    #[test]fn request_count_bounded_even_after_completion(){
        let s=session(30);for _ in 0..MAX_REQUESTS {let t=s.issue(Link::Wifi,Direction::TcpProbe,0,0,|_|true).unwrap();s.complete_probe(t,None,0).unwrap();}
        assert_eq!(s.issue(Link::Wifi,Direction::TcpProbe,0,0,|_|true),Err(LeaseError::Limit));
    }
    #[test]fn sparse_ids_survive_slot_reuse_and_request_limit(){
        let s=session(100);
        let held=s.issue(Link::Wifi,Direction::Download,10,0,|_|panic!()).unwrap();
        // Keep the first request active across the entire ID space. A
        // modulo-only ring would collide even though capacity is available.
        for id in 2..=MAX_REQUESTS {
            let t=s.issue(Link::Wifi,Direction::TcpProbe,0,0,|_|panic!()).unwrap();
            assert_eq!(t.id(),id);
            assert_eq!(s.ticket(held.id()),Ok(held));
            assert_eq!(s.ticket(id),Ok(t));
            s.complete_probe(t,Some(5),0).unwrap();
            assert_eq!(s.ticket(id),Err(LeaseError::Stale));
            assert_eq!(s.complete_probe(t,None,0),Err(LeaseError::Stale));
        }
        assert_eq!(s.issue(Link::Wifi,Direction::Download,1,0,|_|panic!()),Err(LeaseError::Limit));
        assert_eq!(s.ticket(0),Err(LeaseError::Stale));
        assert_eq!(s.ticket(u64::MAX),Err(LeaseError::Stale));
        s.record(held,10,1).unwrap();
        s.complete(held,true,0,1).unwrap();
        let x=s.sample(1).unwrap();
        assert_eq!(x.wifi.active_requests,0);
        assert_eq!(x.wifi.received_payload,10);
        assert_eq!(x.wifi.latency_probes,MAX_REQUESTS-1);
    }
    #[test]fn capacity_and_reused_slots_do_not_repeat_reservations(){
        let s=session(100);
        let mut tickets=Vec::new();
        for _ in 0..MAX_ACTIVE {
            tickets.push(s.issue(Link::Wifi,Direction::Download,1,0,|_|panic!()).unwrap());
        }
        assert_eq!(s.issue(Link::Cellular,Direction::Upload,10,0,|_|panic!("capacity before quota")),Err(LeaseError::Limit));
        let old=tickets[7];
        s.complete(old,false,0,0).unwrap();
        assert_eq!(s.issue(Link::Cellular,Direction::Upload,10,0,|_|false),Err(LeaseError::Policy(StopReason::BudgetDenied)));
        let new=s.issue(Link::Cellular,Direction::Upload,10,0,|n|n==10).unwrap();
        assert_eq!(new.id(),MAX_ACTIVE as u64+1);
        assert_eq!(s.ticket(old.id()),Err(LeaseError::Stale));
        assert_eq!(s.record(old,1,0),Err(LeaseError::Stale));
        s.record(new,10,1).unwrap();
        s.complete(new,true,10,1).unwrap();
        let x=s.sample(1).unwrap();
        assert_eq!(x.wifi.active_requests,MAX_ACTIVE as u32-1);
        assert_eq!(x.cellular.active_requests,0);
        assert_eq!(x.mobile_reserved_payload,10);
        assert_eq!(x.cellular.acknowledged_upload,10);
        s.revoke(StopReason::UserCancelled);
        for t in tickets{assert_eq!(s.ticket(t.id()),Err(LeaseError::Stale));}
        let x=s.sample(2).unwrap();
        assert_eq!(x.wifi.active_requests,0);
        assert_eq!(x.stopped,Some(StopReason::UserCancelled));
    }
    #[test]fn deadline_and_direction_fail_closed(){
        let s=MeasurementSession::start(RouteMode::Combined,policy(),10,100,30).unwrap();
        let a=s.issue(Link::Wifi,Direction::TcpProbe,0,10,|_|true).unwrap();assert_eq!(s.record(a,1,11),Err(LeaseError::WrongDirection));
        assert_eq!(s.sample(110),Err(LeaseError::Policy(StopReason::TimeExpired)));assert_eq!(s.sample(200).unwrap().sampled_ns,110);
    }
}

