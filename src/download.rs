//! Integrated resumable download engine. The transport supplies validated,
//! staged range bodies; the engine owns worker scheduling and durable writes.
use crate::{durable::Partial,parallel::{self,Cancel},plan_ranges,Span};
use std::{fs::{self,File},io,path::{Path,PathBuf},sync::Mutex};
fn bad()->io::Error{io::ErrorKind::InvalidData.into()}
struct Stage(PathBuf);
impl Drop for Stage{fn drop(&mut self){let _=fs::remove_file(&self.0);}}
/// Private directories, one active call per resource. Transport must validate
/// range response and close sockets on abort. Preserve completed segments.
pub fn download<F,A>(root:&Path,stage_dir:&Path,total:u64,tag:&str,sha:&str,
    workers:usize,fetch:F,abort:A)->io::Result<PathBuf>
where F:Fn(usize,Span)->io::Result<PathBuf>+Sync,A:Fn()+Sync{
    if !(1..=8).contains(&workers){return Err(bad())}
    let stage_dir=stage_dir.canonicalize()?;
    let partial=Mutex::new(Partial::open(root,total,tag,sha)?);
    let mut jobs=Vec::new();
    for s in partial.lock().map_err(|_|bad())?.missing(){
        for part in plan_ranges(s.end-s.start,workers,1024*1024){
            jobs.push(Span{start:s.start+part.start,end:s.start+part.end});
        }
    }
    let indexed:Vec<_>=jobs.into_iter().enumerate().collect();
    let cancel=Cancel::default();
    for batch in indexed.chunks(32){
        parallel::execute(batch,workers,&cancel,|(i,span),token|{
            let result=(||{
                token.check()?;
                let file=fetch(*i,*span)?;
                let canonical=file.canonicalize()?;
                if canonical.parent()!=Some(stage_dir.as_path())||!fs::symlink_metadata(&file)?.is_file(){return Err(bad())}
                let staged=Stage(canonical);
                token.check()?;
                let mut p=partial.lock().map_err(|_|bad())?;
                token.check()?;
                p.record(*span,File::open(&staged.0)?)?;
                Ok(())
            })();
            if result.is_err(){token.stop();abort();}
            result
        })?;
    }
    partial.into_inner().map_err(|_|bad())?.verified()
}
#[cfg(test)]
mod tests{
    use super::*;
    use std::sync::atomic::{AtomicUsize,Ordering};
    #[test]fn interrupted_then_resumed(){
        let root=std::env::temp_dir().join(format!("n2-engine-{}",std::process::id()));
        let _=fs::remove_dir_all(&root);let stage=root.join("stage");fs::create_dir_all(&stage).unwrap();
        let payload=root.join("source");let data=vec![7u8;2*1024*1024];fs::write(&payload,&data).unwrap();
        let sha=crate::storage::digest(&payload).unwrap();let partial=root.join("partial");
        let mut p=Partial::open(&partial,data.len() as u64,"\"v\"",&sha).unwrap();
        p.record(Span{start:0,end:1024*1024},&data[..1024*1024]).unwrap();drop(p);
        let calls=AtomicUsize::new(0);
        let output=download(&partial,&stage,data.len() as u64,"\"v\"",&sha,2,|i,s|{
            calls.fetch_add(1,Ordering::Relaxed);assert_eq!(s.start,1024*1024);
            let f=stage.join(i.to_string());fs::write(&f,&data[s.start as usize..s.end as usize])?;Ok(f)
        },||{}).unwrap();
        assert_eq!(calls.load(Ordering::Relaxed),1);assert_eq!(fs::read(output).unwrap(),data);
        fs::remove_dir_all(root).unwrap();
    }
}
