import dev.n2k02.networkcore.lan.ServerRange;
import dev.n2k02.networkcore.lan.ServerRange.Policy;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Runs the actual packaged Java JNI API on a host JVM under -Xcheck:jni.
 * Independent original app-managed regular expressions are the oracle. */
public final class ServerRangeParity {
    private static final Pattern MOVIE = Pattern.compile("^bytes=(\\d*)-(\\d*)$");
    private static final Pattern CAST = Pattern.compile("^\\s*bytes\\s*=\\s*(\\d*)\\s*-\\s*(\\d*)\\s*$", Pattern.CASE_INSENSITIVE);
    private static long[] range(int status, long a, long b) { return new long[] {status,a,b}; }
    private static void require(boolean pass, String detail) {
        if (!pass) throw new AssertionError(detail);
    }
    private static Long number(String text) { try { return Long.valueOf(text); } catch (NumberFormatException e) { return null; } }
    private static boolean kotlinSpace(char c) { return Character.isWhitespace(c) || Character.isSpaceChar(c); }
    private static String trim(String s) {
        int first=0,last=s.length();
        while (first<last && kotlinSpace(s.charAt(first))) first++;
        while (last>first && kotlinSpace(s.charAt(last-1))) last--;
        return s.substring(first,last);
    }
    private static long[] managed(String header, long total, Policy p) {
        if (total<=0) return range(-1,0,0);
        if (header==null) return range(0,0,0);
        boolean movie=p==Policy.STRICT_MOVIE;
        if (movie && trim(header).isEmpty()) return range(0,0,0);
        Matcher m=(movie?MOVIE:CAST).matcher(movie?trim(header):header);
        if (!m.matches() || (m.group(1).isEmpty() && m.group(2).isEmpty())) return range(movie?-1:0,0,0);
        String a=m.group(1), b=m.group(2);
        if (a.isEmpty()) {
            Long n=number(b);
            if (n==null) { if (movie) return range(-1,0,0); n=Long.MAX_VALUE; }
            if (n<=0) return range(-1,0,0);
            return range(1,Math.max(0,total-n),total-1);
        }
        Long start=number(a);
        if (start==null || start>=total || start<0) return range(-1,0,0);
        Long end=b.isEmpty()?Long.valueOf(total-1):number(b);
        if (end==null) { if (movie) return range(-1,0,0); end=Long.MAX_VALUE; }
        end=Math.min(end,total-1);
        return end<start?range(-1,0,0):range(1,start,end);
    }
    private static long[] active(String header, long total, Policy p) {
        // These are app-local fast paths and exact fallback semantics.
        if (total<=0 || header==null || (p==Policy.STRICT_MOVIE && trim(header).isEmpty()))
            return managed(header,total,p);
        ServerRange.Result r=ServerRange.parse(header,total,p);
        return r==null?managed(header,total,p):range(r.status,r.start,r.endInclusive);
    }
    private static void assertParity(String header, long total, Policy p) {
        long[] expected=managed(header,total,p), actual=active(header,total,p);
        require(expected[0]==actual[0] && (expected[0]!=1 || (expected[1]==actual[1] && expected[2]==actual[2])),
            "parity " + p + " " + total + " " + header);
    }
    public static void main(String[] args) throws Exception {
        // With library absent, load once gracefully and never broaden parser policy.
        if (args.length==1 && args[0].equals("missing")) {
            require(!ServerRange.isAvailable(),"expected unavailable");
            require(ServerRange.parse("bytes=1-2",100,Policy.STRICT_MOVIE)==null,"expected fallback");
            assertParity("bytes=1-2",100,Policy.STRICT_MOVIE);
            assertParity("bytes=1-2,3-4",100,Policy.DLNA_COMPAT);
            System.out.println("JNI missing-library fallback PASS");
            return;
        }
        require(ServerRange.isAvailable(),"actual native required");
        ServerRange.Result valid=ServerRange.parse("bytes=3-8",20,Policy.STRICT_MOVIE);
        require(valid!=null && valid.status==1 && valid.start==3 && valid.endInclusive==8,"valid native range");
        require(ServerRange.parse("bytes=20-",20,Policy.STRICT_MOVIE).status==-1,"native unsat");
        require(ServerRange.parse("invalid",20,Policy.DLNA_COMPAT).status==0,"native Full");
        require(ServerRange.parse("bytes=é-3",20,Policy.STRICT_MOVIE)==null,"non-ASCII fallback");
        require(ServerRange.parse("0".repeat(4097),20,Policy.STRICT_MOVIE)==null,"oversize fallback");
        require(ServerRange.parse("bytes=1"+(char)0+"-2",20,Policy.DLNA_COMPAT)==null,"embedded MUTF8 fallback");
        Method m=ServerRange.class.getDeclaredMethod("parseNative",String.class,long.class,int.class,long[].class);
        m.setAccessible(true);
        require((Integer)m.invoke(null,null,10L,0,new long[2])==-2,"null header");
        require((Integer)m.invoke(null,"bytes=1-2",10L,0,null)==-2,"null output");
        require((Integer)m.invoke(null,"bytes=1-2",10L,0,new long[1])==-2,"short output");
        require((Integer)m.invoke(null,"bytes=1-2",10L,99,new long[2])==-2,"invalid policy");
        require((Integer)m.invoke(null,"0".repeat(4097),10L,1,new long[2])==-2,"oversize JNI");
        require((Integer)m.invoke(null,"bytes=😃-2",10L,0,new long[2])==-2,"surrogates");
        long[] bounds=new long[2];
        require((Integer)m.invoke(null,"bytes=1-2",10L,1,bounds)==1 && bounds[0]==1 && bounds[1]==2,"JNI result");

        List<String> headers=new ArrayList<>();
        java.util.Collections.addAll(headers,null,""," ", "bytes=0-9","bytes=10-","bytes=-5","bytes=4-4",
            "bytes=0-9223372036854775807","bytes=0-9223372036854775808","bytes=-9223372036854775808",
            "bytes=9223372036854775808-","bytes=000000000000000000001-3","bytes=30-20","bytes=-0",
            "bytes=0-1,3-4","BYTES = 0 - 9"," bytes=3-5 ","bytes=1 - 5","bytes=-","bytes=1-2"+(char)0,
            "bytes=１-２","\u00a0bytes=0-5\u00a0","bytes="+"0".repeat(4096)+"1-2");
        Random rng=new Random(844);
        String chars="bytesBYTES=,-+0 123456789\t\r\n"+(char)11+(char)12+(char)28+"xy";
        for(int i=0;i<6000;i++) {
            StringBuilder h=new StringBuilder(rng.nextBoolean()?"bytes=":"");
            for(int n=rng.nextInt(49)+1;n>0;n--) h.append(chars.charAt(rng.nextInt(chars.length())));
            headers.add(h.toString());
            long start=rng.nextLong() & Long.MAX_VALUE, end=rng.nextLong() & Long.MAX_VALUE;
            headers.add("bytes="+start+"-"+end);headers.add("bytes=-"+end);
        }
        long cases=0;
        for(Policy p:Policy.values()) for(long total:new long[]{-1,0,1,100,Long.MAX_VALUE}) for(String h:headers) {
            assertParity(h,total,p);cases++;
        }
        System.out.println("JNI actual native + independent managed parity PASS: "+cases+" cases");
    }
}
