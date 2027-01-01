//! Private-directory storage, serialized by the host within one process.
use sha2::{Digest,Sha256};
use std::{fs::{self,File,OpenOptions},io::{self,Read,Write},path::{Path,PathBuf},sync::Mutex,time::SystemTime};
static LOCK:Mutex<()>=Mutex::new(());
fn invalid()->io::Error{io::ErrorKind::InvalidData.into()}
fn date_ok(s:&str)->bool{
    let b=s.as_bytes();
    if b.len()!=10 || b[4]!=b'-'||b[7]!=b'-'||!b.iter().enumerate().all(|(i,c)|i==4||i==7||c.is_ascii_digit()){return false}
    let y=s[..4].parse::<u32>().unwrap_or(0);
    let m=s[5..7].parse::<u32>().unwrap_or(0);
    let d=s[8..].parse::<u32>().unwrap_or(0);
    let max=match m{1|3|5|7|8|10|12=>31,4|6|9|11=>30,2 if y%4==0&&(y%100!=0||y%400==0)=>29,2=>28,_=>0};
    y>0&&d>0&&d<=max
}
#[derive(Debug,PartialEq,Eq)]
pub struct Budget{pub day:String,pub daily:u64,pub monthly:u64}
impl Budget{
    pub fn reserve(&self,date:&str,n:u64,dl:u64,ml:u64)->Option<Self>{
        if !date_ok(date)||!date_ok(&self.day)||n==0{return None}
        // A clock rollback must neither block unused quota nor manufacture a
        // fresh day/month on every oscillation. Preserve the high-water date
        // and both accumulated counters until the clock advances past it.
        let effective=core::cmp::max(date,self.day.as_str());
        let d=if effective==self.day{self.daily}else{0};
        let m=if effective[..7]==self.day[..7]{self.monthly}else{0};
        let daily=d.checked_add(n)?;let monthly=m.checked_add(n)?;
        if daily>dl||monthly>ml{return None}
        Some(Self{day:effective.to_owned(),daily,monthly})
    }
}
fn sync_dir(dir:&Path)->io::Result<()>{File::open(dir)?.sync_all()}
/// Commit before transfer. Fail closed on invalid existing state; no refund.
/// Caller owns directory, single-process use. Payload only, not wire traffic.
pub fn reserve_file(dir:&Path,date:&str,n:u64,dl:u64,ml:u64)->io::Result<bool>{
    let _guard=LOCK.lock().map_err(|_|invalid())?;
    if !date_ok(date){return Err(invalid())}
    fs::create_dir_all(dir)?;
    let path=dir.join("quota-v1");
    let state=match File::open(&path){
        Ok(f)=>{
            // Read one extra byte so an otherwise valid prefix cannot hide
            // trailing data outside the bounded state file.
            let mut s=String::new();f.take(129).read_to_string(&mut s)?;
            if s.len()>128{return Err(invalid())}
            let mut fields=s.split_ascii_whitespace();
            let day=fields.next().filter(|v|date_ok(v)).ok_or_else(invalid)?;
            let parse=|v:Option<&str>|->io::Result<u64>{
                let v=v.ok_or_else(invalid)?;
                if v.is_empty()||!v.bytes().all(|b|b.is_ascii_digit()){return Err(invalid())}
                v.parse().map_err(|_|invalid())
            };
            let daily=parse(fields.next())?;
            let monthly=parse(fields.next())?;
            if fields.next().is_some()||daily>monthly{return Err(invalid())}
            Budget{day:day.into(),daily,monthly}
        }
        Err(e) if e.kind()==io::ErrorKind::NotFound=>Budget{day:date.into(),daily:0,monthly:0},
        Err(e)=>return Err(e)
    };
    let Some(next)=state.reserve(date,n,dl,ml)else{return Ok(false)};
    let temp=dir.join("quota-v1.tmp");
    let mut f=OpenOptions::new().write(true).create(true).truncate(true).open(&temp)?;
    write!(f,"{} {} {}\n",next.day,next.daily,next.monthly)?;
    f.sync_all()?;drop(f);fs::rename(&temp,&path)?;sync_dir(dir)?;Ok(true)
}
pub fn valid_digest(s:&str)->bool{s.len()==64&&s.bytes().all(|b|b.is_ascii_digit()||(b'a'..=b'f').contains(&b))}
pub fn digest(path:&Path)->io::Result<String>{
    let mut f=File::open(path)?;let mut h=Sha256::new();let mut b=[0;32768];
    loop{let n=f.read(&mut b)?;if n==0{break}h.update(&b[..n]);}
    Ok(format!("{:x}",h.finalize()))
}
fn hit(dir:&Path,sha:&str,size:u64)->io::Result<Option<PathBuf>>{
    if !valid_digest(sha){return Err(invalid())}
    let p=dir.join(sha);
    let m=match fs::symlink_metadata(&p){Ok(m)=>m,Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(None),Err(e)=>return Err(e)};
    if !m.is_file()||m.len()!=size||digest(&p)?!=sha{fs::remove_file(&p)?;return Ok(None)}
    // Update access recency without rewriting payload.
    let _=OpenOptions::new().write(true).open(&p).and_then(|f|f.set_modified(SystemTime::now()));
    Ok(Some(p))
}
pub fn cache_hit(dir:&Path,sha:&str,size:u64)->io::Result<Option<PathBuf>>{
    let _guard=LOCK.lock().map_err(|_|invalid())?;hit(dir,sha,size)
}
/// Only complete digest-verified objects; bounded cache, oldest first.
pub fn cache_store(dir:&Path,limit:u64,sha:&str,size:u64,source:&Path)->io::Result<Option<PathBuf>>{
    let _guard=LOCK.lock().map_err(|_|invalid())?;
    if !valid_digest(sha)||size>limit||fs::metadata(source)?.len()!=size||digest(source)?!=sha{return Ok(None)}
    fs::create_dir_all(dir)?;
    if let Some(p)=hit(dir,sha,size)?{return Ok(Some(p))}
    let mut entries=Vec::new();let mut used=0u64;
    for item in fs::read_dir(dir)?{
        let item=item?;let m=item.metadata()?;
        if item.file_type()?.is_file()&&item.file_name().to_str().is_some_and(valid_digest){
            used=used.checked_add(m.len()).ok_or_else(invalid)?;
            entries.push((m.modified().unwrap_or(SystemTime::UNIX_EPOCH),item.path(),m.len()));
        }
    }
    entries.sort_by_key(|e|e.0);
    for (_,p,n) in entries{if used<=limit-size{break}fs::remove_file(p)?;used-=n;}
    if used>limit-size{return Ok(None)}
    let tmp=dir.join(".cache-part");let target=dir.join(sha);
    let result=(||->io::Result<Option<PathBuf>>{
        let mut input=File::open(source)?;
        let mut output=OpenOptions::new().create(true).truncate(true).write(true).open(&tmp)?;
        let n=io::copy(&mut input,&mut output)?;output.sync_all()?;drop(output);
        if n!=size||digest(&tmp)?!=sha{return Err(invalid())}
        fs::rename(&tmp,&target)?;sync_dir(dir)?;Ok(Some(target))
    })();
    let _=fs::remove_file(tmp);result
}
#[cfg(test)]
mod tests{
    use super::*;
    fn temp()->PathBuf{let p=std::env::temp_dir().join(format!("n2-storage-{}-{:?}",std::process::id(),std::thread::current().id()));let _=fs::remove_dir_all(&p);fs::create_dir_all(&p).unwrap();p}
    #[test]fn quota_persists_and_fails_closed(){
        let p=temp();
        assert!(reserve_file(&p,"2026-12-31",8,10,100).unwrap());
        assert!(!reserve_file(&p,"2026-12-31",3,10,100).unwrap());
        assert!(reserve_file(&p,"2026-12-30",1,10,100).unwrap());
        assert_eq!(fs::read_to_string(p.join("quota-v1")).unwrap(),"2026-12-31 9 9\n");
        assert!(!reserve_file(&p,"2026-12-31",2,10,100).unwrap());
        assert!(!reserve_file(&p,"2026-11-01",2,10,100).unwrap());
        assert!(reserve_file(&p,"2027-01-01",10,10,100).unwrap());
        fs::write(p.join("quota-v1"),"bad").unwrap();
        assert!(reserve_file(&p,"2027-01-01",1,10,100).is_err());
        fs::remove_dir_all(p).unwrap();
    }
    #[test]fn quota_rejects_malformed_or_oversized_state_without_rewriting(){
        let p=temp();let path=p.join("quota-v1");
        let oversized=format!("2027-01-01 1 1{}garbage"," ".repeat(128));
        for state in ["2027-01-01 5 4".to_owned(),"2027-01-01 +1 1".to_owned(),
            "2027-01-01 18446744073709551616 18446744073709551616".to_owned(),
            "2027-01-01 1 1 extra".to_owned(),oversized]{
            fs::write(&path,&state).unwrap();
            assert!(reserve_file(&p,"2027-01-01",1,10,100).is_err());
            assert_eq!(fs::read_to_string(&path).unwrap(),state);
        }
        fs::write(&path,"2027-01-01 1 1\n").unwrap();
        assert!(reserve_file(&p,"2027-01-01",1,10,100).unwrap());
        assert_eq!(fs::read_to_string(&path).unwrap(),"2027-01-01 2 2\n");
        fs::remove_dir_all(p).unwrap();
    }
    #[test]fn clock_rollback_preserves_daily_and_monthly_high_water(){
        let state=Budget{day:"2027-02-03".into(),daily:6,monthly:95};
        let next=state.reserve("2027-01-10",4,10,100).unwrap();
        assert_eq!(next,Budget{day:"2027-02-03".into(),daily:10,monthly:99});
        assert!(next.reserve("2027-02-03",1,10,100).is_none());
        assert!(next.reserve("2027-01-11",1,10,100).is_none());
        assert!(next.reserve("2027-02-04",2,10,100).is_none());
        assert_eq!(next.reserve("2027-02-04",1,10,100).unwrap(),
            Budget{day:"2027-02-04".into(),daily:1,monthly:100});
    }
    #[test]fn cache_integrity_and_eviction(){
        let p=temp();let a=p.join("a");let b=p.join("b");let c=p.join("cache");
        fs::write(&a,b"abc").unwrap();fs::write(&b,b"xyz").unwrap();
        let ha=digest(&a).unwrap();let hb=digest(&b).unwrap();
        assert_eq!(ha,"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assert!(cache_store(&c,3,&ha,3,&a).unwrap().is_some());
        assert!(cache_hit(&c,&ha,3).unwrap().is_some());
        assert!(cache_store(&c,3,&hb,3,&b).unwrap().is_some());
        assert!(cache_hit(&c,&ha,3).unwrap().is_none());
        fs::write(c.join(&hb),b"bad").unwrap();
        assert!(cache_hit(&c,&hb,3).unwrap().is_none());fs::remove_dir_all(p).unwrap();
    }
}
