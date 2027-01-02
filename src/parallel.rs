//! Bounded native worker execution with cooperative cancellation.
use std::{io,sync::{atomic::{AtomicBool,AtomicUsize,Ordering},Mutex}};
#[derive(Default)]
pub struct Cancel(AtomicBool);
impl Cancel{
    pub fn stop(&self){self.0.store(true,Ordering::Release)}
    pub fn check(&self)->io::Result<()>{if self.0.load(Ordering::Acquire){Err(io::ErrorKind::Interrupted.into())}else{Ok(())}}
}
/// Runs at most eight scoped workers, preserves input order and stops issuing
/// work after failure. The operation must cooperate with cancellation.
pub fn execute<T:Sync,R:Send,F:Fn(&T,&Cancel)->io::Result<R>+Sync>(
    jobs:&[T],workers:usize,cancel:&Cancel,operation:F
)->io::Result<Vec<R>>{
    if jobs.len()>32||!(1..=8).contains(&workers){return Err(io::ErrorKind::InvalidInput.into())}
    cancel.check()?;
    let next=AtomicUsize::new(0);
    let results=Mutex::new((0..jobs.len()).map(|_|None).collect::<Vec<Option<R>>>());
    let failure=Mutex::new(None::<io::Error>);
    std::thread::scope(|scope|{
        for _ in 0..workers.min(jobs.len()){
            scope.spawn(||loop{
                if cancel.check().is_err(){break}
                let i=next.fetch_add(1,Ordering::Relaxed);
                let Some(job)=jobs.get(i)else{break};
                if cancel.check().is_err(){break}
                match operation(job,cancel){
                    Ok(value)=>results.lock().unwrap()[i]=Some(value),
                    Err(e)=>{let mut f=failure.lock().unwrap();if f.is_none(){*f=Some(e)}cancel.stop();break}
                }
            });
        }
    });
    if let Some(e)=failure.into_inner().unwrap(){return Err(e)}
    cancel.check()?;
    results.into_inner().unwrap().into_iter().map(|x|x.ok_or_else(||io::ErrorKind::Interrupted.into())).collect()
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn ordered(){let c=Cancel::default();assert_eq!(execute(&[3,2,1],2,&c,|n,_|Ok(n*2)).unwrap(),vec![6,4,2]);}
    #[test]fn stops_after_error(){let c=Cancel::default();let calls=AtomicUsize::new(0);let r=execute(&[1,2,3],1,&c,|_,_|{calls.fetch_add(1,Ordering::Relaxed);Err::<(),_>(io::ErrorKind::InvalidData.into())});assert!(r.is_err());assert_eq!(calls.load(Ordering::Relaxed),1);assert!(c.check().is_err());}
    #[test]fn pre_cancelled(){let c=Cancel::default();c.stop();assert!(execute(&[1],1,&c,|_,_|Ok(())).is_err());}
}
