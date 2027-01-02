//! Safe handle-based JNI adapter for the measurement module. No raw Rust
//! pointers, arbitrary URLs, socket acquisition or platform trust decisions.
use jni::{JNIEnv,objects::{JClass,JString},sys::{jint,jlong,jlongArray}};
use n2k02_network_core::{measurement::{Direction,LeaseError,Link,LinkCounters,MeasurementSession,Policy,RouteMode,Snapshot,StopReason},storage};
use std::{collections::BTreeMap,path::Path,sync::{Arc,Mutex,OnceLock,atomic::{AtomicI64,Ordering}}};
static REGISTRY:OnceLock<Mutex<BTreeMap<i64,Arc<MeasurementSession>>>>=OnceLock::new();
static NEXT:AtomicI64=AtomicI64::new(1);
const MAX_SESSIONS:usize=8;
fn registry()->&'static Mutex<BTreeMap<i64,Arc<MeasurementSession>>>{REGISTRY.get_or_init(||Mutex::new(BTreeMap::new()))}
fn session(handle:jlong)->Result<Arc<MeasurementSession>,LeaseError>{
    registry().lock().map_err(|_|LeaseError::Closed)?.get(&handle).cloned().ok_or(LeaseError::Stale)
}
fn reason(r:StopReason)->i64{match r{
    StopReason::Background=>1,StopReason::RouteChanged=>2,StopReason::VpnOrProxy=>3,
    StopReason::Roaming=>4,StopReason::DataSaver=>5,StopReason::BatterySaver=>6,
    StopReason::ThermalLimited=>7,StopReason::BudgetDenied=>8,StopReason::UserCancelled=>9,StopReason::TimeExpired=>10
}}
fn error(e:LeaseError)->i64{match e{LeaseError::Policy(r)=>-100-reason(r),LeaseError::Closed=>-1,
    LeaseError::Invalid=>-2,LeaseError::Limit=>-3,LeaseError::Stale=>-4,LeaseError::WrongDirection=>-5,
    LeaseError::Clock=>-6,LeaseError::Overflow=>-7}}
fn number(v:jlong)->Result<u64,LeaseError>{u64::try_from(v).map_err(|_|LeaseError::Invalid)}
fn mode(v:jint)->Result<RouteMode,LeaseError>{Ok(match v{0=>RouteMode::Default,1=>RouteMode::WifiOnly,2=>RouteMode::CellularOnly,3=>RouteMode::Combined,_=>return Err(LeaseError::Invalid)})}
fn link(v:jint)->Result<Link,LeaseError>{Ok(match v{0=>Link::Default,1=>Link::Wifi,2=>Link::Cellular,_=>return Err(LeaseError::Invalid)})}
fn direction(v:jint)->Result<Direction,LeaseError>{Ok(match v{0=>Direction::Download,1=>Direction::Upload,2=>Direction::TcpProbe,_=>return Err(LeaseError::Invalid)})}
fn flags(v:jint)->Result<Policy,LeaseError>{
    if v<0||v&!1023!=0{return Err(LeaseError::Invalid)}
    let bit=|n| v&(1<<n)!=0;
    Ok(Policy{foreground:bit(0),user_started:bit(1),mobile_opt_in:bit(2),wifi_validated:bit(3),
        cellular_validated:bit(4),vpn_or_proxy:bit(5),roaming:bit(6),data_saver:bit(7),
        battery_saver:bit(8),thermal_limited:bit(9)})
}
fn code(r:Result<(),LeaseError>)->jlong{r.map(|_|0).unwrap_or_else(error)}
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_MeasurementNative_version(_:JNIEnv,_:JClass)->jint{1}
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_MeasurementNative_start(_:JNIEnv,_:JClass,route:jint,policy:jint,now:jlong,duration:jlong,cap:jlong)->jlong{
    (||{
        let s=MeasurementSession::start(mode(route)?,flags(policy)?,number(now)?,number(duration)?,number(cap)?)?;
        let mut reg=registry().lock().map_err(|_|LeaseError::Closed)?;
        if reg.len()>=MAX_SESSIONS{return Err(LeaseError::Limit)}
        let id=NEXT.fetch_update(Ordering::Relaxed,Ordering::Relaxed,|n|n.checked_add(1)).map_err(|_|LeaseError::Overflow)?;
        reg.insert(id,Arc::new(s));Ok(id)
    })().unwrap_or_else(error)
}
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_MeasurementNative_policy(_:JNIEnv,_:JClass,handle:jlong,p:jint,now:jlong)->jlong{
    code((||session(handle)?.update_policy(flags(p)?,number(now)?))())
}
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_MeasurementNative_issue(mut env:JNIEnv,_:JClass,handle:jlong,l:jint,d:jint,max:jlong,now:jlong,
    dir:JString,date:JString,dl:jlong,ml:jlong)->jlong{
    (||{
        let l=link(l)?;let d=direction(d)?;let max=number(max)?;
        let host_budget=if l==Link::Cellular&&max>0{
            let dir=String::from(env.get_string(&dir).map_err(|_|LeaseError::Invalid)?);
            let day=String::from(env.get_string(&date).map_err(|_|LeaseError::Invalid)?);
            if dir.is_empty()||dir.len()>4096||day.len()!=10||dl<=0||ml<=0{return Err(LeaseError::Invalid)}
            Some((dir,day,dl as u64,ml as u64))
        }else{None};
        let ticket=session(handle)?.issue(l,d,max,number(now)?,|n|host_budget.as_ref().is_some_and(|(dir,day,dl,ml)|
            storage::reserve_file(Path::new(dir),day,n,*dl,*ml).unwrap_or(false)))?;
        i64::try_from(ticket.id()).map_err(|_|LeaseError::Overflow)
    })().unwrap_or_else(error)
}
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_MeasurementNative_allow(_:JNIEnv,_:JClass,handle:jlong,id:jlong,now:jlong)->jlong{
    (||{let s=session(handle)?;let t=s.ticket(number(id)?)?;i64::try_from(s.allow(t,number(now)?)?).map_err(|_|LeaseError::Overflow)})().unwrap_or_else(error)
}
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_MeasurementNative_record(_:JNIEnv,_:JClass,handle:jlong,id:jlong,n:jlong,now:jlong)->jlong{
    code((||{let s=session(handle)?;s.record(s.ticket(number(id)?)?,number(n)?,number(now)?)})())
}
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_MeasurementNative_complete(_:JNIEnv,_:JClass,handle:jlong,id:jlong,ok:jint,acked:jlong,now:jlong)->jlong{
    code((||{if !(0..=1).contains(&ok){return Err(LeaseError::Invalid)}let s=session(handle)?;s.complete(s.ticket(number(id)?)?,ok==1,number(acked)?,number(now)?)})())
}
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_MeasurementNative_probe(_:JNIEnv,_:JClass,handle:jlong,id:jlong,latency:jlong,now:jlong)->jlong{
    code((||{let s=session(handle)?;let latency=if latency==-1{None}else{Some(number(latency)?)};
        s.complete_probe(s.ticket(number(id)?)?,latency,number(now)?)})())
}
fn pack(s:Snapshot)->Option<Vec<jlong>>{
    let mut out=Vec::with_capacity(38);
    let mode=match s.mode{RouteMode::Default=>0,RouteMode::WifiOnly=>1,RouteMode::CellularOnly=>2,RouteMode::Combined=>3};
    out.extend([1,mode,i64::try_from(s.started_ns).ok()?,i64::try_from(s.sampled_ns).ok()?,
        i64::from(s.sealed),s.stopped.map(reason).unwrap_or(0),i64::try_from(s.mobile_cap_payload).ok()?,i64::try_from(s.mobile_reserved_payload).ok()?]);
    let append=|v:&mut Vec<jlong>,x:LinkCounters|->Option<()>{
        for n in [x.received_payload,x.sent_payload,x.acknowledged_upload,x.reserved_mobile_payload,u64::from(x.active_requests),
            x.completed_requests,x.failed_requests,x.latency_probes,x.successful_latency_probes]{
            v.push(i64::try_from(n).ok()?);
        }
        v.push(i64::try_from(x.sum_tcp_latency_ns).ok()?);Some(())
    };
    append(&mut out,s.default)?;append(&mut out,s.wifi)?;append(&mut out,s.cellular)?;Some(out)
}
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_MeasurementNative_sample(env:JNIEnv,_:JClass,handle:jlong,now:jlong,seal:jint)->jlongArray{
    let result=(||{
        if !(0..=1).contains(&seal){return None}
        let s=session(handle).ok()?;let now=number(now).ok()?;
        let snap=if seal==1{s.seal(now)}else{s.sample(now)}.ok()?;
        pack(snap)
    })();
    let Some(data)=result else{return std::ptr::null_mut()};
    let Ok(array)=env.new_long_array(data.len() as i32)else{return std::ptr::null_mut()};
    if env.set_long_array_region(&array,0,&data).is_err(){return std::ptr::null_mut()}array.into_raw()
}
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_MeasurementNative_revoke(_:JNIEnv,_:JClass,handle:jlong,why:jint)->jlong{
    code((||{let why=match why{1=>StopReason::Background,2=>StopReason::RouteChanged,3=>StopReason::VpnOrProxy,
        4=>StopReason::Roaming,5=>StopReason::DataSaver,6=>StopReason::BatterySaver,7=>StopReason::ThermalLimited,
        8=>StopReason::BudgetDenied,9=>StopReason::UserCancelled,10=>StopReason::TimeExpired,_=>return Err(LeaseError::Invalid)};
        session(handle)?.revoke(why);Ok(())
    })())
}
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_MeasurementNative_close(_:JNIEnv,_:JClass,handle:jlong){
    if let Ok(mut reg)=registry().lock(){if let Some(s)=reg.remove(&handle){s.revoke(StopReason::UserCancelled)}}
}

