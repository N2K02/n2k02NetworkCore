//! Optional JNI transport. The normal AAR remains free of the TLS payload until
//! the isolated lab build passes device trust, footprint and cancellation gates.
fn public_ip(ip:std::net::IpAddr)->bool{
    match ip{
        std::net::IpAddr::V4(a)=>{
            let [x,y,z,_]=a.octets();
            !a.is_private()&&!a.is_loopback()&&!a.is_link_local()&&!a.is_multicast()&&
                x!=0&&x<224&&!(x==100&&(64..=127).contains(&y))&&
                !(x==192&&y==0&&(z==0||z==2))&&!(x==198&&(y==18||y==19||y==51&&z==100))&&
                !(x==203&&y==0&&z==113)
        }
        std::net::IpAddr::V6(a)=>{
            let s=a.segments();
            (s[0]&0xe000)==0x2000 && s[0]!=0x2002 && !(s[0]==0x2001&&(s[1]==0||s[1]==0xdb8))
        }
    }
}
#[cfg(target_os="android")]
mod android{
    use super::public_ip;
    use jni::{JNIEnv,objects::{JClass,JObject,JObjectArray,JString},sys::{jboolean,jlong,jbyteArray,JNI_TRUE,JNI_FALSE}};
    use n2k02_native_https::pool::SessionPool;
    use n2k02_network_core::{Span,parallel::Cancel};
    use rustls_platform_verifier::BuilderVerifierExt;
    use std::{collections::HashMap,io::{self,Write},net::{IpAddr,SocketAddr},sync::{Arc,Mutex,OnceLock,atomic::{AtomicI64,Ordering}}};
    struct Session{pool:SessionPool,cancel:Cancel}
    static INIT:Mutex<bool>=Mutex::new(false);
    static SESSIONS:OnceLock<Mutex<HashMap<i64,Arc<Session>>>>=OnceLock::new();
    static NEXT:AtomicI64=AtomicI64::new(1);
    fn sessions()->&'static Mutex<HashMap<i64,Arc<Session>>>{SESSIONS.get_or_init(||Mutex::new(HashMap::new()))}
    fn denied()->io::Error{io::ErrorKind::PermissionDenied.into()}
    #[no_mangle]
    pub extern "system" fn Java_dev_n2k02_networkcore_NativeTlsBridge_initialize(
        mut env:JNIEnv,_:JClass,context:JObject
    )->jboolean{
        let Ok(mut initialized)=INIT.lock()else{return JNI_FALSE};
        if *initialized{return JNI_TRUE}
        if rustls_platform_verifier::android::init_hosted(&mut env,context).is_err(){
            let _=env.exception_clear();return JNI_FALSE
        }
        *initialized=true;JNI_TRUE
    }
    #[no_mangle]
    pub extern "system" fn Java_dev_n2k02_networkcore_NativeTlsBridge_open(
        mut env:JNIEnv,_:JClass,handle:jlong,host:JString
    )->jlong{
        if handle==0||!INIT.lock().map(|x|*x).unwrap_or(false){return 0}
        let Ok(host)=env.get_string(&host).map(String::from)else{return 0};
        let provider=Arc::new(rustls::crypto::ring::default_provider());
        let Ok(builder)=rustls::ClientConfig::builder_with_provider(provider).with_safe_default_protocol_versions()else{return 0};
        let Ok(builder)=builder.with_platform_verifier()else{return 0};
        let mut config=builder.with_no_client_auth();
        config.alpn_protocols=vec![b"http/1.1".to_vec()];
        let Ok(pool)=SessionPool::new(handle as u64,&host,Arc::new(config))else{return 0};
        let Ok(mut map)=sessions().lock()else{return 0};
        if map.len()>=16{return 0}
        let id=NEXT.fetch_add(1,Ordering::Relaxed);
        if id<=0||map.contains_key(&id){return 0}
        map.insert(id,Arc::new(Session{pool,cancel:Cancel::default()}));id
    }
    fn allowed(env:&mut JNIEnv,bridge:&JObject)->io::Result<()>{
        // Consume the JNI result outside a match guard: JValueOwned::z(self)
        // takes ownership, which cannot be moved out of a pattern guard.
        let permitted = env.call_method(bridge, "permitted", "()Z", &[])
            .and_then(|value| value.z()).unwrap_or(false);
        if permitted { Ok(()) }
        else { let _ = env.exception_clear(); Err(denied()) }
    }
    struct GuardedOutput<'a,'local,'obj>{
        env:&'a mut JNIEnv<'local>,bridge:&'a JObject<'obj>,bytes:Vec<u8>,max:usize,
    }
    impl Write for GuardedOutput<'_,'_,'_>{
        fn write(&mut self,b:&[u8])->io::Result<usize>{
            allowed(self.env,self.bridge)?;
            if b.len()>self.max.saturating_sub(self.bytes.len()){return Err(denied())}
            self.bytes.extend_from_slice(b);Ok(b.len())
        }
        fn flush(&mut self)->io::Result<()>{allowed(self.env,self.bridge)}
    }
    #[no_mangle]
    pub extern "system" fn Java_dev_n2k02_networkcore_NativeTlsBridge_fetch(
        mut env:JNIEnv,_:JClass,id:jlong,path:JString,start:jlong,end:jlong,total:jlong,etag:JString,
        addresses:JObjectArray,bridge:JObject
    )->jbyteArray{
        let none=std::ptr::null_mut();
        if start<0||end<=start||total<end||end-start>2*1024*1024{return none}
        let session=match sessions().lock(){Ok(m)=>m.get(&id).cloned(),Err(_)=>None};
        let Some(session)=session else{return none};
        let Ok(path)=env.get_string(&path).map(String::from)else{return none};
        let Ok(etag)=env.get_string(&etag).map(String::from)else{return none};
        let Ok(count)=env.get_array_length(&addresses)else{return none};
        if !(1..=16).contains(&count){return none}
        let mut resolved=Vec::with_capacity(count as usize);
        for i in 0..count{
            let Ok(obj)=env.get_object_array_element(&addresses,i)else{return none};
            let string=JString::from(obj);
            let Ok(raw)=env.get_string(&string).map(String::from)else{return none};
            let Ok(ip)=raw.parse::<IpAddr>()else{return none};
            if !public_ip(ip){return none}
            resolved.push(SocketAddr::new(ip,443));
        }
        if allowed(&mut env,&bridge).is_err(){return none}
        let mut out=GuardedOutput{env:&mut env,bridge:&bridge,bytes:Vec::with_capacity((end-start) as usize),max:(end-start) as usize};
        let span=Span{start:start as u64,end:end as u64};
        if session.pool.fetch_resolved(&path,span,total as u64,&etag,&mut out,&session.cancel,&resolved).is_err(){
            return none // no fallback after trust rejection or partial transfer
        }
        if out.bytes.len()!=out.max{return none}
        let bytes=std::mem::take(&mut out.bytes);drop(out);
        if allowed(&mut env,&bridge).is_err(){return none}
        env.byte_array_from_slice(&bytes).map(|x|x.into_raw()).unwrap_or(none)
    }
    // Aggregate managed native TLS pool gauges; no host, address, ID or raw handles leave JNI.
    #[no_mangle]
    pub extern "system" fn Java_dev_n2k02_networkcore_NativeTlsBridge_poolCounts(
        env:JNIEnv,_:JClass
    )->jni::sys::jlongArray{
        let Ok(map)=sessions().lock()else{return std::ptr::null_mut()};
        let mut active=0usize;let mut idle=0usize;
        for session in map.values(){
            let (a,i)=session.pool.connection_counts();active+=a;idle+=i;
        }
        let Ok(array)=env.new_long_array(2)else{return std::ptr::null_mut()};
        if env.set_long_array_region(&array,0,&[active as jlong,idle as jlong]).is_err(){return std::ptr::null_mut()}
        array.into_raw()
    }
    #[no_mangle]
    pub extern "system" fn Java_dev_n2k02_networkcore_NativeTlsBridge_close(
        _:JNIEnv,_:JClass,id:jlong
    ){
        let session=match sessions().lock(){Ok(mut m)=>m.remove(&id),Err(_)=>None};
        if let Some(s)=session{s.cancel.stop();s.pool.revoke()}
    }
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn rejects_nonpublic_endpoints(){
        for ip in ["127.0.0.1","10.0.0.1","100.64.1.1","169.254.2.3","192.0.2.1","203.0.113.1","::1","fc00::1","fe80::1","::ffff:8.8.8.8","2001:db8::1"]{
            assert!(!public_ip(ip.parse().unwrap()),"{ip}");
        }
        assert!(public_ip("8.8.8.8".parse().unwrap()));
        assert!(public_ip("2606:4700::1111".parse().unwrap()));
    }
}
