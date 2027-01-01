//! Durable partial file recovery. Exclusive private directory ownership required.
use crate::{resume::Journal,storage::{digest,valid_digest},Span};
use std::{fs::{self,File,OpenOptions},io::{self,Read,Seek,SeekFrom,Write},path::{Path,PathBuf}};
fn bad()->io::Error{io::ErrorKind::InvalidData.into()}
pub struct Partial{dir:PathBuf,total:u64,sha:String,journal:Journal}
impl Partial{
    pub fn open(root:&Path,total:u64,etag:&str,sha:&str)->io::Result<Self>{
        if !valid_digest(sha)||total==0{return Err(bad())}
        let dir=root.join(sha);fs::create_dir_all(&dir)?;
        let fresh=Journal::new(total,etag).ok_or_else(bad)?;
        let journal=match File::open(dir.join("journal")){
            Ok(f)=>{let mut bytes=Vec::new();f.take(2049).read_to_end(&mut bytes)?;
                let j=Journal::decode(&bytes).ok_or_else(bad)?;
                if !j.matches(total,etag)||fs::metadata(dir.join("payload"))?.len()!=total{return Err(bad())}j}
            Err(e) if e.kind()==io::ErrorKind::NotFound=>{
                let f=OpenOptions::new().create(true).truncate(true).write(true).open(dir.join("payload"))?;
                f.set_len(total)?;f.sync_all()?;fresh
            }
            Err(e)=>return Err(e)
        };
        Ok(Self{dir,total,sha:sha.into(),journal})
    }
    pub fn missing(&self)->Vec<Span>{self.journal.missing()}
    /// Source must be a validated response for exactly this span.
    pub fn record(&mut self,span:Span,mut source:impl Read)->io::Result<()>{
        let mut next=self.journal.clone();
        if !next.record(span){return Err(bad())}
        let mut f=OpenOptions::new().write(true).open(self.dir.join("payload"))?;
        f.seek(SeekFrom::Start(span.start))?;
        let n=io::copy(&mut source.by_ref().take(span.end-span.start),&mut f)?;
        let mut extra=[0];if n!=span.end-span.start||source.read(&mut extra)?!=0{return Err(bad())}
        f.sync_all()?;
        let tmp=self.dir.join("journal.tmp");
        let mut j=File::create(&tmp)?;j.write_all(&next.encode())?;j.sync_all()?;drop(j);
        fs::rename(tmp,self.dir.join("journal"))?;File::open(&self.dir)?.sync_all()?;
        self.journal=next;Ok(())
    }
    /// Never expose an incomplete or digest-mismatched payload as verified.
    pub fn verified(&self)->io::Result<PathBuf>{
        let p=self.dir.join("payload");
        if !self.missing().is_empty(){return Err(bad())}
        if fs::metadata(&p)?.len()!=self.total||digest(&p)?!=self.sha{
            // Invalidate the completion journal first. A crash during cleanup
            // must never leave a completed marker for the corrupt payload.
            fs::remove_file(self.dir.join("journal"))?;
            File::open(&self.dir)?.sync_all()?;
            fs::remove_file(&p)?;
            File::open(&self.dir)?.sync_all()?;
            return Err(bad())
        }
        Ok(p)
    }
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn restart_and_verify(){
        let root=std::env::temp_dir().join(format!("n2-partial-{}",std::process::id()));
        let _=fs::remove_dir_all(&root);
        let sha="ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        let mut p=Partial::open(&root,3,"\"v\"",sha).unwrap();
        assert!(p.record(Span{start:0,end:2},&b"a"[..]).is_err());
        p.record(Span{start:0,end:2},&b"ab"[..]).unwrap();drop(p);
        let mut p=Partial::open(&root,3,"\"v\"",sha).unwrap();
        assert_eq!(p.missing(),vec![Span{start:2,end:3}]);assert!(p.verified().is_err());
        assert!(Partial::open(&root,3,"\"changed\"",sha).is_err());
        p.record(Span{start:2,end:3},&b"c"[..]).unwrap();
        assert_eq!(fs::read(p.verified().unwrap()).unwrap(),b"abc");
        fs::write(p.dir.join("payload"),b"bad").unwrap();assert!(p.verified().is_err());
        drop(p);
        let mut fresh=Partial::open(&root,3,"\"v\"",sha).unwrap();
        assert_eq!(fresh.missing(),vec![Span{start:0,end:3}]);
        fresh.record(Span{start:0,end:3},&b"abc"[..]).unwrap();
        assert_eq!(fs::read(fresh.verified().unwrap()).unwrap(),b"abc");
        fs::remove_dir_all(root).unwrap();
    }
}
