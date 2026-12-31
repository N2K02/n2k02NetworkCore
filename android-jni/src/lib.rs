use jni::{JNIEnv, objects::{JClass,JString}, sys::{jlong,jint,jlongArray,jboolean,JNI_FALSE,JNI_TRUE}};
use n2k02_network_core::{plan_ranges,Span,http::valid_response};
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
