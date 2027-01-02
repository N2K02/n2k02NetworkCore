package dev.n2k02.networkcore;

import com.sun.net.httpserver.*;
import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** No external requests. Uses only a throwaway test certificate and loopback HTTPS. */
public final class ArneHttpLoopbackTest {
    static int passed;
    static void check(boolean ok,String label) {
        if(!ok)throw new AssertionError(label);
        System.out.println("PASS "+label); passed++;
    }
    static byte[] bytes(String s){return s.getBytes(StandardCharsets.UTF_8);}
    static void reply(HttpExchange x,int code,byte[] body)throws IOException {
        x.sendResponseHeaders(code,body.length);
        try(OutputStream out=x.getResponseBody()){out.write(body);}
        finally{x.close();}
    }
    static void redirect(HttpExchange x,String location)throws IOException {
        x.getResponseHeaders().set("Location",location);
        x.sendResponseHeaders(302,-1);x.close();
    }
    static ArneHttp.Limits limits(int response,int error,int redirects) {
        return new ArneHttp.Limits(2048,response,error,1500,1500,3000,redirects);
    }
    static ArneHttp.Request get(String url,ArneHttp.Limits l) {
        return ArneHttp.Request.get(url,ArneHttp.Hosts.exact("localhost"),ArneHttp.Operation.METADATA,
            Collections.emptyMap(),l);
    }
    static ArneHttp.Result run(ArneHttp client,ArneHttp.Request r,List<ArneHttp.Event> log) {
        return client.execute(r,new ArneHttp.Cancellation(),()->true,log::add);
    }
    public static void main(String[] args)throws Exception {
        char[] pass="test-only-password".toCharArray();
        KeyStore ks=KeyStore.getInstance("PKCS12");
        try(InputStream in=new FileInputStream(args[0])){ks.load(in,pass);}
        KeyManagerFactory km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(ks,pass);
        SSLContext serverCtx=SSLContext.getInstance("TLS");
        serverCtx.init(km.getKeyManagers(),null,null);
        KeyStore trusted=KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null,null);
        trusted.setCertificateEntry("loopback",ks.getCertificate("fixture"));
        TrustManagerFactory tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(trusted);
        SSLContext clientCtx=SSLContext.getInstance("TLS");
        clientCtx.init(null,tm.getTrustManagers(),null);

        HttpsServer server=HttpsServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),0),0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverCtx));
        ExecutorService pool=Executors.newCachedThreadPool();
        server.setExecutor(pool);
        AtomicInteger calls=new AtomicInteger(), posts=new AtomicInteger(), trap=new AtomicInteger();
        AtomicReference<String> auth=new AtomicReference<>();
        AtomicReference<byte[]> posted=new AtomicReference<>();
        AtomicReference<String> len=new AtomicReference<>();
        CountDownLatch slowStarted=new CountDownLatch(1);
        server.createContext("/ok",x->{calls.incrementAndGet();reply(x,200,bytes("sample"));});
        server.createContext("/status",x->reply(x,401,bytes("secret-error-payload")));
        server.createContext("/chunk",x->{
            x.sendResponseHeaders(200,0);
            try(OutputStream o=x.getResponseBody()){o.write(new byte[65]);}
            finally{x.close();}
        });
        server.createContext("/huge",x->reply(x,200,new byte[100]));
        server.createContext("/empty",x->{x.sendResponseHeaders(204,-1);x.close();});
        server.createContext("/same",x->redirect(x,"/ok"));
        server.createContext("/loop",x->redirect(x,"/loop"));
        server.createContext("/offsite",x->redirect(x,"https://not-local.invalid/secret?fixture"));
        server.createContext("/downgrade",x->redirect(x,"http://localhost/trap"));
        server.createContext("/trap",x->{trap.incrementAndGet();reply(x,200,bytes("bad"));});
        server.createContext("/post",x->{
            posts.incrementAndGet();auth.set(x.getRequestHeaders().getFirst("Authorization"));
            len.set(x.getRequestHeaders().getFirst("Content-Length"));
            posted.set(x.getRequestBody().readAllBytes());
            reply(x,200,bytes("{\"ok\":true}"));
        });
        server.createContext("/post-redirect",x->{posts.incrementAndGet();redirect(x,"/trap");});
        server.createContext("/slow",x->{
            slowStarted.countDown();
            try { Thread.sleep(2200);reply(x,200,bytes("late")); }
            catch(Exception ignored){x.close();}
        });
        server.createContext("/policy",x->reply(x,200,bytes("policy")));
        server.start();
        int port=server.getAddress().getPort();
        String base="https://localhost:"+port;
        ArneHttp client=new ArneHttp(url->{
            HttpsURLConnection c=(HttpsURLConnection)url.openConnection();
            c.setSSLSocketFactory(clientCtx.getSocketFactory());
            return c; // test-only trust for loopback, default hostname validation intact
        },port);
        List<ArneHttp.Event> events=new ArrayList<>();
        try {
            ArneHttp.Result r=run(client,get(base+"/ok?private-fixture=query",limits(16,16,0)),events);
            check(r.successful()&&Arrays.equals(r.body(),bytes("sample"))&&r.status==200,"HTTPS GET exact response");
            check(events.size()==2&&events.get(0).stage==ArneHttp.Stage.START&&
                  events.get(1).stage==ArneHttp.Stage.FINISH&&events.get(1).receivedBytes==6,
                  "redacted operation trace starts and completes");
            check(!events.toString().contains("private-fixture")&&!events.toString().contains("sample"),
                  "diagnostic excludes request and payload");
            r=run(client,get(base+"/huge",limits(64,16,0)),events);
            check(r.failure==ArneHttp.Failure.TOO_LARGE&&r.body().length==0,"declared length over cap rejected");
            r=run(client,get(base+"/chunk",limits(64,16,0)),events);
            check(r.failure==ArneHttp.Failure.TOO_LARGE&&r.body().length==0,"unknown chunked size over cap rejected");
            r=run(client,get(base+"/empty",limits(0,0,0)),events);
            check(r.successful()&&r.status==204&&r.body().length==0,"204 empty response");
            r=run(client,get(base+"/status",limits(64,64,0)),events);
            check(r.failure==ArneHttp.Failure.HTTP_STATUS&&r.status==401&&r.body().length>0,"typed bounded auth failure");
            r=run(client,get(base+"/status",limits(64,5,0)),events);
            check(r.failure==ArneHttp.Failure.TOO_LARGE&&r.status==401&&r.body().length==0,"oversize auth body fails closed preserving status");
            int before=calls.get();
            r=run(client,get(base+"/same",limits(64,16,2)),events);
            check(r.successful()&&r.redirects==1&&calls.get()==before+1,"allowlisted GET redirect");
            r=run(client,get(base+"/same",limits(64,16,0)),events);
            check(r.failure==ArneHttp.Failure.REDIRECT_REJECTED,"default deny redirects");
            r=run(client,get(base+"/loop",limits(64,16,5)),events);
            check(r.failure==ArneHttp.Failure.REDIRECT_REJECTED,"redirect loop stops");
            r=run(client,get(base+"/offsite",limits(64,16,5)),events);
            check(r.failure==ArneHttp.Failure.REDIRECT_REJECTED,"offsite redirect rejected before DNS");
            r=run(client,get(base+"/downgrade",limits(64,16,5)),events);
            check(r.failure==ArneHttp.Failure.REDIRECT_REJECTED&&trap.get()==0,"HTTP downgrade rejected");
            r=run(client,get("https://localhost.invalid:"+port+"/ok",limits(64,16,0)),events);
            check(r.failure==ArneHttp.Failure.INVALID_REQUEST,"host allowlist boundary");
            Map<String,String> headers=new LinkedHashMap<>();
            headers.put("Authorization","Bearer fixture-secret");
            headers.put("Content-Type","application/json; charset=utf-8");
            byte[] body=bytes("{\"fixture\":\"é\"}");
            ArneHttp.Request post=ArneHttp.Request.post(base+"/post",ArneHttp.Hosts.exact("localhost"),
                ArneHttp.Operation.RELAY_REGISTER,headers,body,limits(64,16,0));
            r=run(client,post,events);
            check(r.successful()&&posts.get()==1&&"Bearer fixture-secret".equals(auth.get())&&
                Arrays.equals(body,posted.get())&&Integer.toString(body.length).equals(len.get()),
                "authenticated POST exact UTF8 content length");
            check(!events.toString().contains("fixture-secret")&&!post.toString().contains("fixture-secret"),
                "diagnostics and request string hide auth");
            post=ArneHttp.Request.post(base+"/post-redirect",ArneHttp.Hosts.exact("localhost"),
                ArneHttp.Operation.RELAY_REGISTER,headers,body,limits(64,16,5));
            r=run(client,post,events);
            check(r.failure==ArneHttp.Failure.REDIRECT_REJECTED&&posts.get()==2&&trap.get()==0,
                "POST never redirected or replayed by adapter");
            try {
                ArneHttp.Request.get(base+"/ok",ArneHttp.Hosts.exact("localhost"),ArneHttp.Operation.OTHER,
                    Collections.singletonMap("Authorization","fixture\r\nHost: unsafe"),limits(16,16,0));
                throw new AssertionError("header injection accepted");
            }catch(IllegalArgumentException expected){check(true,"header injection rejected");}
            ArneHttp.Cancellation cancelled=new ArneHttp.Cancellation();cancelled.close();
            before=calls.get();
            r=client.execute(get(base+"/ok",limits(16,16,0)),cancelled,()->true,events::add);
            check(r.failure==ArneHttp.Failure.CANCELLED&&calls.get()==before,"pre-cancel prevents request");
            r=client.execute(get(base+"/ok",limits(16,16,0)),new ArneHttp.Cancellation(),()->false,events::add);
            check(r.failure==ArneHttp.Failure.POLICY&&calls.get()==before,"policy rejection before request");
            AtomicInteger checks=new AtomicInteger();
            r=client.execute(get(base+"/policy",limits(16,16,0)),new ArneHttp.Cancellation(),
                ()->checks.incrementAndGet()<5,events::add);
            check(r.failure==ArneHttp.Failure.POLICY&&r.body().length==0,"policy revocation prevents response publication");
            ArneHttp.Cancellation pending=new ArneHttp.Cancellation();
            Future<ArneHttp.Result> future=pool.submit(()->client.execute(get(base+"/slow",limits(16,16,0)),
                pending,()->true,null));
            check(slowStarted.await(2,TimeUnit.SECONDS),"loopback blocking request entered");
            pending.cancelAsync();
            r=future.get(4,TimeUnit.SECONDS);
            check(r.failure==ArneHttp.Failure.CANCELLED,"asynchronously cancel outstanding platform request");
            ArneHttp.Limits shortDeadline=new ArneHttp.Limits(0,16,16,1500,1500,300,0);
            r=run(client,get(base+"/slow",shortDeadline),events);
            check(r.failure==ArneHttp.Failure.DEADLINE,"total deadline classified");
            ArneHttp untrusted=new ArneHttp(url->(HttpsURLConnection)url.openConnection(),port);
            r=run(untrusted,get(base+"/ok",limits(16,16,0)),events);
            check(r.failure==ArneHttp.Failure.TLS,"untrusted loopback cert rejected, no fallback");
            ArneHttp.Request wrong=ArneHttp.Request.get("https://127.0.0.1:"+port+"/ok",
                ArneHttp.Hosts.exact("127.0.0.1"),ArneHttp.Operation.OTHER,Collections.emptyMap(),limits(16,16,0));
            r=run(client,wrong,events);
            check(r.failure==ArneHttp.Failure.TLS,"hostname mismatch rejected on trusted cert");
            r=client.execute(get(base+"/ok",limits(16,16,0)),new ArneHttp.Cancellation(),()->true,
                event->{throw new RuntimeException("bad sink");});
            check(r.successful(),"diagnostic callback failure does not affect transfer");
            System.out.println("All "+passed+" synthetic HTTPS checks passed.");
        } finally {server.stop(0);pool.shutdownNow();}
    }
}
