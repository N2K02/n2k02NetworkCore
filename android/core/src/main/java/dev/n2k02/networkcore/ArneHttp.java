package dev.n2k02.networkcore;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import javax.net.ssl.*;

/**
 * Small controlled default-network HTTPS requests. No network acquisition, native
 * TLS overrides, implicit redirect, application-level retry or background work.
 * Caller owns lifecycle and policy; execute off the UI thread.
 */
public final class ArneHttp {
    public enum Operation { ARTWORK, METADATA, RELAY_HEALTH, RELAY_REGISTER, LOG_UPLOAD, OTHER }
    public enum Stage { START, REDIRECT, FINISH }
    public enum Failure { NONE, INVALID_REQUEST, POLICY, CANCELLED, DEADLINE,
        TLS, TIMEOUT, TRANSPORT, INVALID_RESPONSE, TOO_LARGE, REDIRECT_REJECTED, HTTP_STATUS }
    public interface Diagnostics { void event(Event event); }
    /** No URLs, headers, exceptions, payloads or identifiers can enter diagnostics. */
    public static final class Event {
        public final Operation operation;
        public final Stage stage;
        public final Failure outcome;
        public final int status, redirects, receivedBytes;
        public final long elapsedMs;
        private Event(Operation operation, Stage stage, Failure outcome, int status,
                      int redirects, int receivedBytes, long elapsedMs) {
            this.operation = operation; this.stage = stage; this.outcome = outcome;
            this.status = status; this.redirects = redirects;
            this.receivedBytes = receivedBytes; this.elapsedMs = elapsedMs;
        }
        @Override public String toString() {
            return "op=" + operation + " stage=" + stage + " outcome=" + outcome +
                " status=" + status + " redirects=" + redirects +
                " received=" + receivedBytes + " elapsedMs=" + elapsedMs;
        }
    }

    public static final class Limits {
        final int request, response, error, connectMs, readMs, totalMs, redirects;
        public Limits(int request, int response, int error, int connectMs, int readMs,
                      int totalMs, int redirects) {
            if (request < 0 || request > 2 * 1024 * 1024 || response < 0 ||
                response > 2 * 1024 * 1024 || error < 0 || error > 65536 ||
                connectMs < 1 || connectMs > 30000 || readMs < 1 || readMs > 30000 ||
                totalMs < 1 || totalMs > 120000 || redirects < 0 || redirects > 5)
                throw new IllegalArgumentException("Invalid HTTP limits");
            this.request=request; this.response=response; this.error=error;
            this.connectMs=connectMs; this.readMs=readMs; this.totalMs=totalMs;
            this.redirects=redirects;
        }
    }

    /** Exact host or DNS suffix allowlist. Suffix matches dot-delimited subdomains only. */
    public static final class Hosts {
        private final Set<String> exact, suffix;
        public Hosts(Collection<String> exact, Collection<String> suffix) {
            this.exact = normalize(exact); this.suffix = normalize(suffix);
            if (this.exact.isEmpty() && this.suffix.isEmpty())
                throw new IllegalArgumentException("No allowed hosts");
        }
        public static Hosts exact(String host) {
            return new Hosts(Collections.singleton(host), Collections.emptySet());
        }
        private static Set<String> normalize(Collection<String> source) {
            if (source == null || source.size() > 16)
                throw new IllegalArgumentException("Invalid hosts");
            Set<String> result = new HashSet<>();
            for (String raw : source) {
                if (raw == null || raw.length() > 253 ||
                    !raw.matches("[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?") ||
                    raw.contains(".."))
                    throw new IllegalArgumentException("Invalid host");
                result.add(raw.toLowerCase(Locale.ROOT));
            }
            return Collections.unmodifiableSet(result);
        }
        private boolean contains(String host) {
            String h = host.toLowerCase(Locale.ROOT);
            if (exact.contains(h)) return true;
            for (String s : suffix)
                if (h.equals(s) || h.endsWith("." + s)) return true;
            return false;
        }
    }

    private static final Set<String> HEADER_NAMES = Collections.unmodifiableSet(
        new HashSet<>(Arrays.asList("accept", "content-type", "user-agent", "authorization",
                                    "x-device-key", "if-none-match")));
    public static final class Request {
        final URI uri;
        final Hosts hosts;
        final Operation op;
        final boolean post, credentials;
        final Map<String,String> headers;
        final byte[] data;
        final Limits limits;
        private Request(String url, Hosts hosts, Operation op, Map<String,String> headers,
                        byte[] body, boolean post, Limits limits) {
            if (url == null || url.length() > 8192 || hosts == null || op == null ||
                headers == null || headers.size() > 16 || limits == null)
                throw new IllegalArgumentException("Invalid request");
            try { this.uri = new URI(url); }
            catch (URISyntaxException e) { throw new IllegalArgumentException("Invalid URL"); }
            this.hosts=hosts; this.op=op; this.post=post; this.limits=limits;
            if ((post && (body == null || body.length > limits.request)) ||
                (!post && body != null))
                throw new IllegalArgumentException("Invalid request body");
            data=body == null ? null : body.clone();
            Map<String,String> safe = new LinkedHashMap<>();
            Set<String> seen = new HashSet<>();
            boolean auth = false;
            int total = 0;
            for (Map.Entry<String,String> h : headers.entrySet()) {
                String name = h.getKey(), value = h.getValue();
                if (name == null || value == null)
                    throw new IllegalArgumentException("Invalid header");
                String lower = name.toLowerCase(Locale.ROOT);
                if (!HEADER_NAMES.contains(lower) || !seen.add(lower) || value.length() > 4096 ||
                    value.chars().anyMatch(ch -> ch < 32 || ch > 126))
                    throw new IllegalArgumentException("Invalid header");
                total += name.length() + value.length();
                if (total > 8192) throw new IllegalArgumentException("Invalid headers");
                auth |= lower.equals("authorization") || lower.equals("x-device-key");
                safe.put(name, value);
            }
            this.credentials=auth;
            this.headers=Collections.unmodifiableMap(safe);
        }
        public static Request get(String url, Hosts hosts, Operation op,
                                  Map<String,String> headers, Limits limits) {
            return new Request(url, hosts, op, headers, null, false, limits);
        }
        public static Request post(String url, Hosts hosts, Operation op,
                                   Map<String,String> headers, byte[] body, Limits limits) {
            return new Request(url, hosts, op, headers, body, true, limits);
        }
        @Override public String toString() { return "ArneHttp.Request(" + op + ")"; }
    }

    public static final class Result {
        public final int status, redirects;
        public final Failure failure;
        private final byte[] bytes;
        private Result(int status, int redirects, Failure failure, byte[] bytes) {
            this.status=status; this.redirects=redirects; this.failure=failure; this.bytes=bytes;
        }
        public boolean successful() { return failure == Failure.NONE; }
        /** Only complete, size-checked response bodies are returned. */
        public byte[] body() { return bytes.clone(); }
        @Override public String toString() {
            return "ArneHttp.Result(status=" + status + ",failure=" + failure + ",bytes=" + bytes.length + ")";
        }
    }

    /** One token per call. Closing it aborts attached platform connections. */
    public static final class Cancellation implements Closeable {
        private boolean closed, claimed;
        private HttpsURLConnection active;
        private synchronized boolean claim() {
            if (closed || claimed) return false;
            claimed=true; return true;
        }
        private synchronized boolean attach(HttpsURLConnection c) {
            if (closed) return false;
            active=c; return true;
        }
        private synchronized void detach(HttpsURLConnection c) {
            if (active == c) active=null;
        }
        private synchronized boolean closed() { return closed; }
        private synchronized HttpsURLConnection markClosed() {
            closed=true;
            HttpsURLConnection c=active;
            active=null;
            return c;
        }
        /** For callers already on a worker thread. Platform disconnect is best-effort. */
        @Override public void close() { disconnect(markClosed()); }
        /** Invalidate synchronously without performing platform I/O on a UI thread. */
        public void cancelAsync() {
            HttpsURLConnection c=markClosed();
            if(c==null)return;
            try { DISCONNECTS.execute(() -> disconnect(c)); }
            catch(RejectedExecutionException ignored) {
                // The worker still sees revoked state and closes on read timeout.
            }
        }
    }

    // Tests may configure a separately trusted localhost HTTPS server. This is
    // package-private; production accepts port 443 and the platform default trust.
    interface Opener { HttpsURLConnection open(URL url) throws IOException; }
    private final Opener opener;
    private final int port;
    public ArneHttp() {
        this(url -> {
            URLConnection c = url.openConnection();
            if (!(c instanceof HttpsURLConnection)) throw new IOException("HTTPS required");
            return (HttpsURLConnection)c;
        }, 443);
    }
    ArneHttp(Opener opener, int port) { this.opener=opener; this.port=port; }

    private static final ThreadPoolExecutor DISCONNECTS = new ThreadPoolExecutor(2,2,5,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(16), r -> { Thread t=new Thread(r,"arne-http-cancel");t.setDaemon(true);return t; },
        new ThreadPoolExecutor.AbortPolicy());
    private static void disconnect(HttpsURLConnection c) {
        if(c!=null)try{c.disconnect();}catch(RuntimeException ignored){}
    }
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "arne-http-deadline");
        t.setDaemon(true);
        return t;
    });
    static { DISCONNECTS.allowCoreThreadTimeOut(true); DEADLINES.setRemoveOnCancelPolicy(true); DEADLINES.setKeepAliveTime(5,TimeUnit.SECONDS);
        DEADLINES.allowCoreThreadTimeOut(true); }

    /** Calls are synchronous; use a host-owned I/O worker. No retries or radio changes. */
    public Result execute(Request request, Cancellation cancel, BooleanSupplier policy, Diagnostics diagnostics) {
        if (request == null || cancel == null || policy == null)
            return new Result(0,0,Failure.INVALID_REQUEST,new byte[0]);
        final long start = System.nanoTime(), deadline = start + TimeUnit.MILLISECONDS.toNanos(request.limits.totalMs);
        AtomicBoolean timed = new AtomicBoolean(false);
        int status=0, redirects=0;
        ScheduledFuture<?> timeout = null;
        boolean claimed=cancel.claim();
        emit(diagnostics,request.op,Stage.START,Failure.NONE,0,0,0,start);
        Result result;
        try {
            if (!claimed) throw new Reject(Failure.CANCELLED);
            timeout=DEADLINES.schedule(() -> { timed.set(true); cancel.cancelAsync(); },
                request.limits.totalMs,TimeUnit.MILLISECONDS);
            URI uri=request.uri;
            Set<String> visited = new HashSet<>();
            while (true) {
                check(cancel, policy, timed, deadline);
                validate(uri, request.hosts);
                if (!visited.add(uri.toASCIIString())) throw new Reject(Failure.REDIRECT_REJECTED);
                HttpsURLConnection c=null;
                status=0;
                try {
                    c=opener.open(uri.toURL());
                    if (!cancel.attach(c)) throw new Reject(Failure.CANCELLED);
                    check(cancel,policy,timed,deadline);
                    c.setInstanceFollowRedirects(false);
                    c.setUseCaches(false);
                    c.setConnectTimeout(remaining(request.limits.connectMs,deadline));
                    c.setReadTimeout(remaining(request.limits.readMs,deadline));
                    c.setRequestMethod(request.post ? "POST" : "GET");
                    c.setRequestProperty("Accept-Encoding","identity");
                    for (Map.Entry<String,String> h:request.headers.entrySet())
                        c.setRequestProperty(h.getKey(),h.getValue());
                    if (request.post) {
                        c.setDoOutput(true);
                        c.setFixedLengthStreamingMode(request.data.length);
                        try(OutputStream out=c.getOutputStream()) {
                            for(int p=0;p<request.data.length;) {
                                check(cancel,policy,timed,deadline);
                                int n=Math.min(8192,request.data.length-p);
                                out.write(request.data,p,n); p+=n;
                            }
                        }
                    }
                    check(cancel,policy,timed,deadline);
                    status=c.getResponseCode();
                    check(cancel,policy,timed,deadline);
                    if(status<100||status>599)throw new Reject(Failure.INVALID_RESPONSE);
                    if (status>=300 && status<400 && status!=304) {
                        // No credentialed requests or POST replay. Public GET may
                        // follow vetted redirects only, bounded and loop-checked.
                        if (request.post || request.credentials || redirects>=request.limits.redirects ||
                            !(status==301||status==302||status==303||status==307||status==308))
                            throw new Reject(Failure.REDIRECT_REJECTED);
                        String location=singleHeader(c,"Location");
                        if(location==null || location.length()>8192) throw new Reject(Failure.REDIRECT_REJECTED);
                        URI next;
                        try { next=uri.resolve(new URI(location)); validate(next,request.hosts); }
                        catch(URISyntaxException|IllegalArgumentException|Reject e) {
                            throw new Reject(Failure.REDIRECT_REJECTED);
                        }
                        redirects++;
                        emit(diagnostics,request.op,Stage.REDIRECT,Failure.NONE,status,redirects,0,start);
                        uri=next;
                        continue;
                    }
                    boolean success=status>=200 && status<300;
                    // A 304 has no body. Return its status without attempting input.
                    byte[] body;
                    if(status==204 || status==205 || status==304) body=new byte[0];
                    else {
                        int max=success?request.limits.response:request.limits.error;
                        String encoding=singleHeader(c,"Content-Encoding");
                        if(encoding!=null && !encoding.equalsIgnoreCase("identity"))
                            throw new Reject(Failure.INVALID_RESPONSE);
                        String length=singleHeader(c,"Content-Length");
                        long expected=-1;
                        if(length!=null) {
                            if(!length.matches("[0-9]{1,19}"))throw new Reject(Failure.INVALID_RESPONSE);
                            try{expected=Long.parseLong(length);}
                            catch(NumberFormatException e){throw new Reject(Failure.INVALID_RESPONSE);}
                            if(expected>max)throw new Reject(Failure.TOO_LARGE);
                        }
                        String transfer=singleHeader(c,"Transfer-Encoding");
                        if(transfer!=null && (!transfer.equalsIgnoreCase("chunked")||length!=null))
                            throw new Reject(Failure.INVALID_RESPONSE);
                        InputStream stream=success?c.getInputStream():c.getErrorStream();
                        if(stream==null) {
                            if(expected>0)throw new Reject(Failure.INVALID_RESPONSE);
                            body=new byte[0];
                        } else try(InputStream in=stream) {
                            body=readBounded(in,max,cancel,policy,timed,deadline);
                        }
                        if(expected>=0 && body.length!=expected) throw new Reject(Failure.INVALID_RESPONSE);
                    }
                    check(cancel,policy,timed,deadline);
                    result=new Result(status,redirects,success?Failure.NONE:Failure.HTTP_STATUS,body);
                    break;
                } finally {
                    if(c!=null) {
                        cancel.detach(c);
                        try { c.disconnect(); } catch (RuntimeException ignored) { }
                    }
                }
            }
        } catch(Reject e) {
            result=new Result(status,redirects,classify(e.failure,cancel,timed,deadline),new byte[0]);
        } catch(SSLException e) {
            result=new Result(status,redirects,classify(Failure.TLS,cancel,timed,deadline),new byte[0]);
        } catch(SocketTimeoutException e) {
            result=new Result(status,redirects,classify(Failure.TIMEOUT,cancel,timed,deadline),new byte[0]);
        } catch(IOException|RuntimeException e) {
            result=new Result(status,redirects,classify(Failure.TRANSPORT,cancel,timed,deadline),new byte[0]);
        } finally {
            if(timeout!=null)timeout.cancel(false);
            if(claimed)cancel.close();
        }
        emit(diagnostics,request.op,Stage.FINISH,result.failure,result.status,
            result.redirects,result.bytes.length,start);
        return result;
    }

    private void validate(URI uri,Hosts hosts)throws Reject {
        if(!"https".equalsIgnoreCase(uri.getScheme())||uri.isOpaque()||uri.getHost()==null||
            uri.getRawUserInfo()!=null||uri.getRawFragment()!=null||
            (uri.getPort()!=-1&&uri.getPort()!=port)||
            (port!=443&&uri.getPort()!=port)||
            uri.toASCIIString().length()>8192||!hosts.contains(uri.getHost()))
            throw new Reject(Failure.INVALID_REQUEST);
    }

    private static String singleHeader(HttpsURLConnection c,String key)throws Reject {
        String result=null; int count=0;
        for(Map.Entry<String,List<String>> e : c.getHeaderFields().entrySet()) {
            if(e.getKey()!=null && e.getKey().equalsIgnoreCase(key)) {
                if(e.getValue()==null)throw new Reject(Failure.INVALID_RESPONSE);
                for(String value:e.getValue()) {
                    if(++count>1||value==null||value.length()>8192)
                        throw new Reject(Failure.INVALID_RESPONSE);
                    result=value.trim();
                }
            }
        }
        return result;
    }

    private static byte[] readBounded(InputStream in,int max,Cancellation cancel,
                                      BooleanSupplier policy,AtomicBoolean timed,long deadline)throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream(Math.min(max,8192));
        byte[] buf=new byte[8192];
        while(true) {
            check(cancel,policy,timed,deadline);
            int n=in.read(buf,0,Math.min(buf.length,max-out.size()+1));
            if(n<0) return out.toByteArray();
            if(n==0) throw new Reject(Failure.INVALID_RESPONSE);
            if(n>max-out.size())throw new Reject(Failure.TOO_LARGE);
            out.write(buf,0,n);
        }
    }

    private static int remaining(int cap,long deadline)throws Reject {
        long ns=deadline-System.nanoTime();
        if(ns<=0)throw new Reject(Failure.DEADLINE);
        return (int)Math.max(1L,Math.min(cap,TimeUnit.NANOSECONDS.toMillis(ns)));
    }
    private static void check(Cancellation cancel,BooleanSupplier policy,AtomicBoolean timed,long deadline)throws Reject {
        if(timed.get()||deadline-System.nanoTime()<=0)throw new Reject(Failure.DEADLINE);
        if(cancel.closed())throw new Reject(Failure.CANCELLED);
        boolean allowed;
        try { allowed=policy.getAsBoolean(); } catch(RuntimeException e){allowed=false;}
        if(!allowed)throw new Reject(Failure.POLICY);
    }
    private static Failure classify(Failure f,Cancellation cancel,AtomicBoolean timed,long deadline) {
        if(timed.get()||deadline-System.nanoTime()<=0)return Failure.DEADLINE;
        if(cancel.closed())return Failure.CANCELLED;
        return f;
    }
    private static void emit(Diagnostics diagnostics,Operation op,Stage s,Failure f,int status,int redirects,int bytes,long start) {
        if(diagnostics!=null)try{diagnostics.event(new Event(op,s,f,status,redirects,bytes,
            Math.max(0L,TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start))));}
        catch(RuntimeException ignored){ }
    }
    private static final class Reject extends IOException {
        private static final long serialVersionUID=1L;
        final Failure failure;
        Reject(Failure failure){super(failure.name());this.failure=failure;}
    }
}
