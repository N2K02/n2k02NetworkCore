//! Experimental strict HTTP/1.1 range transport over rustls. The host must
//! provide trust roots matching its security policy. No default trust bypass,
//! redirects, authentication, proxy or chunked bodies. Session pooling is explicit.
use std::{io::{self,BufRead,BufReader,Read,Write},sync::Arc};
use n2k02_network_core::{Span,http,parallel::Cancel};
use rustls::{ClientConfig,ClientConnection,StreamOwned,pki_types::ServerName};

pub mod sockets;
#[cfg(target_os="android")]
pub mod pool;

fn invalid()->io::Error{io::ErrorKind::InvalidData.into()}
fn safe_host(s:&str)->bool{
    !s.is_empty()&&s.len()<=253&&s.bytes().all(|b|b.is_ascii_alphanumeric()||b==b'.'||b==b'-')
}
fn request(host:&str,path:&str,span:Span,tag:&str)->io::Result<String>{
    if !safe_host(host)||!path.starts_with('/')||path.len()>8192||
        !path.bytes().all(|b|(0x21..=0x7e).contains(&b))||span.start>=span.end||
        tag.len()>1024||!tag.is_ascii()||!http::strong_etag(tag){return Err(invalid())}
    request_with_connection(host,path,span,tag,false)
}
fn request_with_connection(host:&str,path:&str,span:Span,tag:&str,keep:bool)->io::Result<String>{
    if !safe_host(host)||!path.starts_with('/')||path.len()>8192||!path.bytes().all(|b|(0x21..=0x7e).contains(&b))||span.start>=span.end||tag.len()>1024||!tag.is_ascii()||!http::strong_etag(tag){return Err(invalid())}
    let connection=if keep {"keep-alive"}else{"close"};
    Ok(format!("GET {path} HTTP/1.1\r\nHost: {host}\r\nRange: bytes={}-{}\r\nIf-Range: {tag}\r\nAccept-Encoding: identity\r\nConnection: {connection}\r\n\r\n",span.start,span.end-1))
}
/// Read headers with an absolute memory ceiling, then stage exactly the
/// verified Content-Length. Caller owns staging and must discard on error.
fn response<R:Read,W:Write>(reader:R,out:W,span:Span,total:u64,tag:&str,cancel:&Cancel)->io::Result<u64>{
    response_buffered(&mut BufReader::with_capacity(16384,reader),out,span,total,tag,cancel).map(|x|x.0)
}
fn response_buffered<R:Read,W:Write>(reader:&mut BufReader<R>,mut out:W,span:Span,total:u64,tag:&str,cancel:&Cancel)->io::Result<(u64,bool)>{
    let mut head=Vec::new();
    loop{
        cancel.check()?;
        let buf=reader.fill_buf()?;
        if buf.is_empty(){return Err(io::ErrorKind::UnexpectedEof.into())}
        let mut consumed=0;
        for &b in buf{
            if head.len()>=32768{return Err(invalid())}
            head.push(b);consumed+=1;
            if head.ends_with(b"\r\n\r\n"){break}
        }
        reader.consume(consumed);
        if head.ends_with(b"\r\n\r\n"){break}
    }
    let mut headers=[httparse::EMPTY_HEADER;64];
    let mut parsed=httparse::Response::new(&mut headers);
    if !parsed.parse(&head).map_err(|_|invalid())?.is_complete(){return Err(invalid())}
    let header=|name:&str|->io::Result<Option<&str>>{
        let mut vals=parsed.headers.iter().filter(|h|h.name.eq_ignore_ascii_case(name));
        let value=vals.next().map(|h|std::str::from_utf8(h.value).map_err(|_|invalid())).transpose()?;
        if vals.next().is_some(){return Err(invalid())}Ok(value)
    };
    if header("Transfer-Encoding")?.is_some(){return Err(invalid())}
    let range=header("Content-Range")?.ok_or_else(invalid)?;
    let length=header("Content-Length")?.ok_or_else(invalid)?;
    if length.is_empty()||!length.bytes().all(|b|b.is_ascii_digit()){return Err(invalid())}
    let length=length.parse::<u64>().map_err(|_|invalid())?;
    if !http::valid_response(parsed.code.unwrap_or(0),range,Some(length),
        header("Content-Encoding")?,span,total,header("ETag")?.unwrap_or(""),tag){return Err(invalid())}
    let reusable=parsed.version==Some(1) && header("Connection")?.map_or(true,|h|!h.split(',').any(|t|t.trim().eq_ignore_ascii_case("close")));
    // The HTTP frame is exactly Content-Length; never read into another frame.
    let mut body=(&mut *reader).take(length);
    let mut buf=[0u8;16384];let mut count=0u64;
    while count<length{
        cancel.check()?;let n=body.read(&mut buf)?;
        if n==0{return Err(io::ErrorKind::UnexpectedEof.into())}
        cancel.check()?;out.write_all(&buf[..n])?;count+=n as u64;
    }
    cancel.check()?;out.flush()?;
    // Unexpected already-buffered bytes make reuse unsafe. Never pipeline.
    drop(body);
    Ok((count,reusable&&reader.buffer().is_empty()))
}
/// TLS verification is mandatory and performed by rustls against the caller's
/// configured trust policy. No Android trust parity is claimed by this API.
/// The caller must close sockets when policy is revoked; cooperative checks
/// alone do not interrupt a blocking DNS or socket read.
pub fn fetch_on_stream<S:Read+Write,W:Write>(stream:S,config:Arc<ClientConfig>,
    host:&str,path:&str,span:Span,total:u64,etag:&str,out:W,cancel:&Cancel)->io::Result<u64>{
    cancel.check()?;
    let req=request(host,path,span,etag)?;
    if config.alpn_protocols.iter().any(|p|p.as_slice()!=b"http/1.1"){return Err(invalid())}
    let name=ServerName::try_from(host.to_owned()).map_err(|_|invalid())?;
    let conn=ClientConnection::new(config,name).map_err(|_|invalid())?;
    let mut tls=StreamOwned::new(conn,stream);
    tls.write_all(req.as_bytes())?;tls.flush()?;
    response(tls,out,span,total,etag,cancel)
}
#[cfg(target_os="android")]
pub fn fetch_android<W:Write>(handle:u64,registry:&sockets::Registry,config:Arc<ClientConfig>,host:&str,path:&str,
    span:Span,total:u64,etag:&str,out:W,cancel:&Cancel)->io::Result<u64>{
    cancel.check()?;
    request(host,path,span,etag)?;
    registry.check()?;
    let addresses=n2k02_android_socket::resolve(handle,host,443)?;
    cancel.check()?;
    registry.check()?;
    let stream=n2k02_android_socket::connect_checked(handle,&addresses,std::time::Duration::from_secs(10),||{cancel.check()?;registry.check()})?;
    let _lease=registry.register(&stream)?;
    cancel.check()?;
    fetch_on_stream(stream,config,host,path,span,total,etag,out,cancel)
}
#[cfg(test)]
mod tests{
    use super::*;
    const S:Span=Span{start:0,end:3};
    #[test]fn response_valid(){
        let r=b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-2/3\r\nContent-Length: 3\r\nETag: \"a\"\r\n\r\nabc";
        let mut out=Vec::new();assert_eq!(response(&r[..],&mut out,S,3,"\"a\"",&Cancel::default()).unwrap(),3);assert_eq!(out,b"abc");
    }
    #[test]fn rejects_bad_metadata(){
        for extra in ["Content-Length: 3\r\n","Transfer-Encoding: chunked\r\n","Content-Encoding: gzip\r\n"]{
            let r=format!("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-2/3\r\nContent-Length: 3\r\nETag: \"a\"\r\n{extra}\r\nabc");
            assert!(response(r.as_bytes(),Vec::new(),S,3,"\"a\"",&Cancel::default()).is_err());
        }
    }
    #[test]fn truncated_and_header_limit(){
        let r=b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-2/3\r\nContent-Length: 3\r\nETag: \"a\"\r\n\r\nab";
        assert!(response(&r[..],Vec::new(),S,3,"\"a\"",&Cancel::default()).is_err());
        assert!(response(&vec![b'x';32769][..],Vec::new(),S,3,"\"a\"",&Cancel::default()).is_err());
    }
    #[test]fn reuse_requires_clean_http11_frame(){
        for (version,header,tail,want) in [("1.1","","",true),("1.1","Connection: close\r\n","",false),("1.0","","",false),("1.1","","unexpected",false)]{
            let text=format!("HTTP/{version} 206 Partial Content\r\nContent-Range: bytes 0-2/3\r\nContent-Length: 3\r\nETag: \"a\"\r\n{header}\r\nabc{tail}");
            let mut reader=BufReader::new(text.as_bytes());let mut out=Vec::new();
            assert_eq!(response_buffered(&mut reader,&mut out,S,3,"\"a\"",&Cancel::default()).unwrap(),(3,want));
            assert_eq!(out,b"abc");
        }
    }
    #[test]fn request_rejects_injection(){assert!(request("example.org","/a\r\nX: y",S,"\"a\"").is_err());assert!(request("example.org","/ok",S,"\"a\"").is_ok());}
}
