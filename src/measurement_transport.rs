//! Host-testable bounded payload adapter. Android implementation must
//! authenticate HTTPS and validate response status before handing a body
//! stream to this layer. No unvalidated URL is opened here.
use crate::measurement::{Direction, LeaseError, MeasurementSession, Ticket};
use std::io::{self,Read,Write};
fn lease_error(_:LeaseError)->io::Error{io::Error::new(io::ErrorKind::Interrupted,"route lease ended")}
#[derive(Debug,PartialEq,Eq)]
pub enum End { Eof, PayloadCap }
#[derive(Debug,PartialEq,Eq)]
pub struct DownloadReport { pub bytes:u64,pub end:End }
pub fn drain_download<R:Read,F:Fn()->u64>(session:&MeasurementSession,ticket:Ticket,input:&mut R,now:F)
 ->io::Result<DownloadReport>{
    if ticket.direction!=Direction::Download{return Err(io::ErrorKind::InvalidInput.into())}
    let mut buf=[0u8;16*1024];let mut count=0;
    loop{
        let allowed=session.allow(ticket,now()).map_err(lease_error)?;
        if allowed==0{return Ok(DownloadReport{bytes:count,end:End::PayloadCap})}
        let wanted=allowed.min(buf.len() as u64)as usize;
        let n=input.read(&mut buf[..wanted])?;
        if n==0{return Ok(DownloadReport{bytes:count,end:End::Eof})}
        session.record(ticket,n as u64,now()).map_err(lease_error)?;
        count+=n as u64;
    }
}
/// Caller supplies a bounded source payload buffer and obtains the real HTTP
/// response separately. Never acknowledges from bytes written to the socket.
pub fn send_upload<W:Write,F:Fn()->u64>(session:&MeasurementSession,ticket:Ticket,output:&mut W,payload:&[u8],now:F)->io::Result<u64>{
    if ticket.direction!=Direction::Upload||payload.is_empty(){return Err(io::ErrorKind::InvalidInput.into())}
    let mut count=0;
    loop{
        let allowed=session.allow(ticket,now()).map_err(lease_error)?;
        if allowed==0{break}
        let n=allowed.min(payload.len() as u64).min(16*1024)as usize;
        let written=output.write(&payload[..n])?;
        if written==0{return Err(io::ErrorKind::WriteZero.into())}
        session.record(ticket,written as u64,now()).map_err(lease_error)?;
        count+=written as u64;
    }
    output.flush()?;Ok(count)
}
#[cfg(test)]
mod tests{
    use super::*;
    use crate::measurement::{Link,Policy,RouteMode,StopReason};
    use std::{io::{BufRead,BufReader,Cursor},net::{TcpListener,TcpStream},thread,time::Duration};
    fn session(cap:u64)->MeasurementSession{
        MeasurementSession::start(RouteMode::Combined,Policy{foreground:true,user_started:true,mobile_opt_in:true,wifi_validated:true,cellular_validated:true,..Policy::default()},0,100_000_000_000,cap).unwrap()
    }
    fn read_headers<R:BufRead>(r:&mut R)->Vec<String>{
        let mut lines=Vec::new();for _ in 0..16{let mut s=String::new();r.read_line(&mut s).unwrap();if s=="\r\n"||s.is_empty(){return lines}lines.push(s)}panic!("headers too many")
    }
    fn connect(listener:&TcpListener)->TcpStream{
        let stream=TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();stream.set_write_timeout(Some(Duration::from_secs(2))).unwrap();stream
    }
    #[test]fn actual_loopback_get_bounded_and_post_acknowledged(){
        let listener=TcpListener::bind("127.0.0.1:0").unwrap();
        let mut get=connect(&listener);
        let server=thread::spawn(move||{
            let(mut stream,_)=listener.accept().unwrap();stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            let lines=read_headers(&mut BufReader::new(&mut stream));assert!(lines[0].starts_with("GET /nocache"));
            stream.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 32\r\nConnection: close\r\n\r\n").unwrap();
            stream.write_all(&[5u8;32]).unwrap();drop(stream);
        });
        get.write_all(b"GET /nocache HTTP/1.1\r\nHost: localhost\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n").unwrap();
        let mut input=BufReader::new(get);let headers=read_headers(&mut input);assert!(headers[0].contains("200 OK"));
        let s=session(100);let t=s.issue(Link::Wifi,Direction::Download,17,0,|_|true).unwrap();
        assert_eq!(drain_download(&s,t,&mut input,||1).unwrap(),DownloadReport{bytes:17,end:End::PayloadCap});
        s.complete(t,true,0,2).unwrap();server.join().unwrap();
        let listener=TcpListener::bind("127.0.0.1:0").unwrap();let mut post=connect(&listener);
        let server=thread::spawn(move||{
            let(mut stream,_)=listener.accept().unwrap();stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            let mut input=BufReader::new(&mut stream);let headers=read_headers(&mut input);assert!(headers[0].starts_with("POST /nocache"));
            assert!(headers.iter().any(|s|s=="Content-Length: 41\r\n"));let mut buf=[0u8;41];input.read_exact(&mut buf).unwrap();
            assert_eq!(buf,[9u8;41]);drop(input);stream.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").unwrap();
        });
        let t=s.issue(Link::Cellular,Direction::Upload,41,3,|n|n==41).unwrap();
        post.write_all(b"POST /nocache HTTP/1.1\r\nHost: localhost\r\nContent-Length: 41\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n").unwrap();
        assert_eq!(send_upload(&s,t,&mut post,&[9u8;13],||4).unwrap(),41);
        assert_eq!(s.sample(4).unwrap().cellular.acknowledged_upload,0);
        let headers=read_headers(&mut BufReader::new(post));assert!(headers[0].contains("200 OK"));
        s.complete(t,true,41,5).unwrap();server.join().unwrap();
        let x=s.seal(6).unwrap();assert_eq!(x.wifi.received_payload,17);
        assert_eq!(x.cellular.sent_payload,41);assert_eq!(x.cellular.acknowledged_upload,41);
        assert_eq!(x.mobile_reserved_payload,41);
    }
    #[test]fn rejected_upload_actual_loopback_never_acked(){
        let listener=TcpListener::bind("127.0.0.1:0").unwrap();let mut post=connect(&listener);
        let server=thread::spawn(move||{
            let(mut stream,_)=listener.accept().unwrap();stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            let mut input=BufReader::new(&mut stream);let _=read_headers(&mut input);let mut body=[0;8];input.read_exact(&mut body).unwrap();
            drop(input);stream.write_all(b"HTTP/1.1 413 Payload Too Large\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").unwrap();
        });
        let s=session(8);let t=s.issue(Link::Cellular,Direction::Upload,8,0,|_|true).unwrap();
        post.write_all(b"POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 8\r\n\r\n").unwrap();
        send_upload(&s,t,&mut post,&[2u8;3],||1).unwrap();let r=read_headers(&mut BufReader::new(post));
        assert!(r[0].contains("413"));s.complete(t,false,0,2).unwrap();server.join().unwrap();
        let x=s.sample(2).unwrap();assert_eq!((x.cellular.sent_payload,x.cellular.acknowledged_upload,x.mobile_reserved_payload),(8,0,8));
    }
    #[test]fn cancellation_before_next_chunk_no_payload_false_claim(){
        let s=session(100);let t=s.issue(Link::Cellular,Direction::Download,40,0,|_|true).unwrap();
        s.revoke(StopReason::UserCancelled);
        let mut source=Cursor::new([1u8;60]);
        assert!(drain_download(&s,t,&mut source,||1).is_err());assert_eq!(source.position(),0);
        assert_eq!(s.sample(9).unwrap().cellular.received_payload,0);
    }
}
