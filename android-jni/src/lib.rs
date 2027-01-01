use jni::{JNIEnv, objects::{JClass,JString}, sys::{jlong,jint,jboolean,JNI_FALSE,JNI_TRUE}};
use n2k02_network_core::{Span,http::valid_response};
#[cfg(feature = "extended")]
use n2k02_network_core::plan_ranges;
#[cfg(feature = "extended")]
use jni::sys::jlongArray;
#[cfg(feature = "extended")]
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_RustCore_plan(
    env: JNIEnv, _: JClass, size:jlong, parts:jint, min:jlong
)->jlongArray {
    if size<0 || min<1 || parts<1 { return std::ptr::null_mut(); }
    let data: Vec<jlong> = plan_ranges(size as u64,parts as usize,min as u64)
        .into_iter().flat_map(|s| [s.start as jlong,s.end as jlong]).collect();
    let Ok(array)=env.new_long_array(data.len() as i32) else{return std::ptr::null_mut()};
    if env.set_long_array_region(&array,0,&data).is_err(){return std::ptr::null_mut();}
    array.into_raw()
}
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_RustCore_validate(
    mut env: JNIEnv, _: JClass, status:jint, range:JString, length:jlong,
    encoding:JString,start:jlong,end:jlong,total:jlong,etag:JString,expected:JString
)->jboolean {
    if !(100..=599).contains(&status) || start<0 || end<=start || total<end || length<0{return JNI_FALSE;}
    let Ok(range)=env.get_string(&range).map(String::from) else{return JNI_FALSE};
    let Ok(encoding)=env.get_string(&encoding).map(String::from) else{return JNI_FALSE};
    let Ok(etag)=env.get_string(&etag).map(String::from) else{return JNI_FALSE};
    let Ok(expected)=env.get_string(&expected).map(String::from) else{return JNI_FALSE};
    if valid_response(status as u16,&range,Some(length as u64),if encoding.is_empty(){None}else{Some(&encoding)},
        Span{start:start as u64,end:end as u64},total as u64,&etag,&expected){JNI_TRUE}else{JNI_FALSE}
}

use n2k02_network_core::storage;
use jni::sys::jstring;
use std::path::Path;
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_RustCore_reserve(
    mut env:JNIEnv,_:JClass,dir:JString,date:JString,n:jlong,dl:jlong,ml:jlong
)->jboolean{
    if n<=0||dl<0||ml<0{return JNI_FALSE}
    let Ok(d)=env.get_string(&dir).map(String::from)else{return JNI_FALSE};
    let Ok(day)=env.get_string(&date).map(String::from)else{return JNI_FALSE};
    if storage::reserve_file(Path::new(&d),&day,n as u64,dl as u64,ml as u64).unwrap_or(false){JNI_TRUE}else{JNI_FALSE}
}
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_RustCore_hash(
    mut env:JNIEnv,_:JClass,path:JString
)->jstring{
    let Ok(p)=env.get_string(&path).map(String::from)else{return std::ptr::null_mut()};
    let Ok(h)=storage::digest(Path::new(&p))else{return std::ptr::null_mut()};
    env.new_string(h).map(|s|s.into_raw()).unwrap_or(std::ptr::null_mut())
}
#[cfg(feature = "extended")]
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_RustCore_cache(
    mut env:JNIEnv,_:JClass,dir:JString,sha:JString,size:jlong,limit:jlong,source:JString
)->jstring{
    if size<0||limit<0{return std::ptr::null_mut()}
    let Ok(d)=env.get_string(&dir).map(String::from)else{return std::ptr::null_mut()};
    let Ok(h)=env.get_string(&sha).map(String::from)else{return std::ptr::null_mut()};
    let Ok(s)=env.get_string(&source).map(String::from)else{return std::ptr::null_mut()};
    let result=if s.is_empty(){storage::cache_hit(Path::new(&d),&h,size as u64)}else{storage::cache_store(Path::new(&d),limit as u64,&h,size as u64,Path::new(&s))};
    let Ok(Some(p))=result else{return std::ptr::null_mut()};
    env.new_string(p.to_string_lossy()).map(|s|s.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[cfg(feature = "extended")]
use jni::objects::{JObject,JValue};
#[cfg(feature = "extended")]
use std::io;
#[cfg(feature = "extended")]
fn io_bad()->io::Error{io::ErrorKind::Other.into()}
#[cfg(feature = "extended")]
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_RustCore_download(
    mut env:JNIEnv,_:JClass,root:JString,stage:JString,total:jlong,etag:JString,sha:JString,
    workers:jint,bridge:JObject
)->jstring{
    if total<=0||!(1..=8).contains(&workers){return std::ptr::null_mut()}
    let Ok(root)=env.get_string(&root).map(String::from)else{return std::ptr::null_mut()};
    let Ok(stage)=env.get_string(&stage).map(String::from)else{return std::ptr::null_mut()};
    let Ok(tag)=env.get_string(&etag).map(String::from)else{return std::ptr::null_mut()};
    let Ok(sha)=env.get_string(&sha).map(String::from)else{return std::ptr::null_mut()};
    let Ok(vm)=env.get_java_vm()else{return std::ptr::null_mut()};
    let Ok(bridge)=env.new_global_ref(bridge)else{return std::ptr::null_mut()};
    let result=n2k02_network_core::download::download(Path::new(&root),Path::new(&stage),total as u64,&tag,&sha,workers as usize,
        |i,s|{
            let mut e=vm.attach_current_thread().map_err(|_|io_bad())?;
            let value=e.call_method(bridge.as_obj(),"fetch","(IJJ)Ljava/lang/String;",
                &[JValue::Int(i as jint),JValue::Long(s.start as jlong),JValue::Long(s.end as jlong)]);
            let value=match value{Ok(v)=>v,Err(_)=>{let _=e.exception_clear();return Err(io_bad())}};
            let obj=value.l().map_err(|_|io_bad())?;
            if obj.is_null(){return Err(io_bad())}
            let str=JString::from(obj);
            let path=e.get_string(&str).map(String::from).map_err(|_|io_bad())?;
            Ok(std::path::PathBuf::from(path))
        },||{
            if let Ok(mut e)=vm.attach_current_thread(){
                if e.call_method(bridge.as_obj(),"abort","()V",&[]).is_err(){let _=e.exception_clear();}
            }
        });
    let Ok(path)=result else{return std::ptr::null_mut()};
    env.new_string(path.to_string_lossy()).map(|s|s.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[cfg(feature = "extended")]
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_RustCore_workers(
    _:JNIEnv,_:JClass,current:jint,max:jint,throughput:jlong,target:jlong,constrained:jboolean
)->jint{
    if !(1..=32).contains(&max)||!(1..=32).contains(&current)||throughput<0||target<0{return 1}
    n2k02_network_core::workers(current as u8,max as u8,throughput as u64,target as u64,constrained!=JNI_FALSE) as jint
}

// Stateless bounded live policy. No network, persistent handles or callbacks in this FFI.
#[cfg(feature = "extended")]
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_RustCore_liveBufferNative(
    env: JNIEnv, _: JClass, score: jni::sys::jdouble, elapsed_ms: jlong, interrupted: jboolean,
) -> jni::sys::jdoubleArray {
    let d = n2k02_network_core::live::buffer(score, elapsed_ms.max(0) as u64, interrupted != JNI_FALSE);
    let data = [d.score, d.buffer_ms as f64, d.next_check_ms.map_or(-1.0, |x| x as f64)];
    let Ok(array) = env.new_double_array(3) else { return std::ptr::null_mut() };
    if env.set_double_array_region(&array, 0, &data).is_err() { return std::ptr::null_mut() }
    array.into_raw()
}

#[cfg(feature = "extended")]
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_RustCore_liveRecoveryNative(
    env: JNIEnv, _: JClass, round: jint, constrained: jboolean,
) -> jlongArray {
    let d = n2k02_network_core::live::recovery(round.max(0) as u32, constrained != JNI_FALSE);
    let data = [d.retry_ms as jlong, d.watchdog_ms as jlong, d.settle_ms as jlong];
    let Ok(array) = env.new_long_array(3) else { return std::ptr::null_mut() };
    if env.set_long_array_region(&array, 0, &data).is_err() { return std::ptr::null_mut() }
    array.into_raw()
}

#[cfg(feature = "extended")]
mod measurement_jni;

// Stateless passive accounting. The Java owner retains baselines and one output array.
#[cfg(feature = "extended")]
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_ArnePassiveNative_sampleNative(
    env: JNIEnv, _: JClass, valid: jboolean, online: jboolean, vpn: jboolean, same: jboolean,
    rx: jlong, tx: jlong, now: jlong, last_rx: jlong, last_tx: jlong, last_ms: jlong,
    out: jni::objects::JDoubleArray,
) -> jint {
    use n2k02_network_core::passive::{sample,Reading};
    match sample(valid!=JNI_FALSE,online!=JNI_FALSE,vpn!=JNI_FALSE,same!=JNI_FALSE,
                 rx,tx,now,last_rx,last_tx,last_ms) {
        Reading::Reset => 0,
        Reading::Baseline => 1,
        Reading::Hold => 2,
        Reading::Rate{down_bps,up_bps} => {
            if out.is_null() || env.get_array_length(&out).ok()!=Some(2) { return -1; }
            if env.set_double_array_region(&out,0,&[down_bps,up_bps]).is_err() { return -1; }
            3
        },
        Reading::Offline => 4,
        Reading::Unsupported => 5,
    }
}

// Adaptive selector: fixed checked array owned by the Android session, no native pointer,
// allocations proportional to network traffic, process binding or network I/O.
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_RustCore_adaptiveObserveNative(
    env: JNIEnv, _: JClass, state: jni::objects::JLongArray, route: jint, bytes: jlong,
    elapsed: jlong, header: jlong, now: jlong, outcome: jint,
) -> jboolean {
    use n2k02_network_core::adaptive::{Selector,Route,Observation,Outcome,STATE_LEN};
    if bytes<0||elapsed<0||header<0||now<0||state.is_null()||env.get_array_length(&state).ok()!=Some(STATE_LEN as i32){return JNI_FALSE}
    let Some(route)=Route::from(route as i64)else{return JNI_FALSE};
    let outcome=match outcome{0=>Outcome::Complete,1=>Outcome::TransportFailure,2=>Outcome::Ignored,_=>return JNI_FALSE};
    let mut raw=[0i64;STATE_LEN];
    if env.get_long_array_region(&state,0,&mut raw).is_err(){return JNI_FALSE}
    let Some(mut selector)=Selector::decode(raw)else{return JNI_FALSE};
    if !selector.observe(Observation{route,bytes:bytes as u64,elapsed_ms:elapsed as u64,header_ms:header as u64,now_ms:now as u64,outcome}){return JNI_FALSE}
    if env.set_long_array_region(&state,0,&selector.encode()).is_err(){return JNI_FALSE}
    JNI_TRUE
}
#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_RustCore_adaptiveSelectNative(
    env: JNIEnv, _: JClass, state: jni::objects::JLongArray, mode:jint, flags:jlong,
    remaining:jlong, requested:jlong, target:jlong, now:jlong,
) -> jlong {
    use n2k02_network_core::adaptive::{Selector,Policy,STATE_LEN};
    if now<0||state.is_null()||env.get_array_length(&state).ok()!=Some(STATE_LEN as i32){return -1}
    let Some(policy)=Policy::decode(mode as i64,flags,remaining,requested,target)else{return -1};
    let mut raw=[0i64;STATE_LEN];
    if env.get_long_array_region(&state,0,&mut raw).is_err(){return -1}
    let Some(mut selector)=Selector::decode(raw)else{return -1};
    let d=selector.select(policy,now as u64);
    if env.set_long_array_region(&state,0,&selector.encode()).is_err(){return -1}
    (d.route as i64)|((d.reason as i64)<<4)|((d.mobile_share_permille as i64)<<8)|((d.warm_secondary as i64)<<18)
}


#[no_mangle]
pub extern "system" fn Java_dev_n2k02_networkcore_RustCore_updateShareNative(
    _: JNIEnv, _: JClass, scheduled:jlong, reserved:jlong, pending:jlong, bytes:jlong,
    remaining:jlong, share:jint, warm:jboolean, in_flight:jboolean
) -> jint {
    if [scheduled,reserved,pending,bytes,remaining].iter().any(|&v|v<0) || !(0..=500).contains(&share) {
        return 0;
    }
    n2k02_network_core::adaptive::update_share(scheduled as u64,reserved as u64,pending as u64,
        bytes as u64,remaining as u64,share as u32,warm!=JNI_FALSE,in_flight!=JNI_FALSE) as jint
}
