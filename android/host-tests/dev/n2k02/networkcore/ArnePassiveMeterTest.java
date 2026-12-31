package dev.n2k02.networkcore;

public final class ArnePassiveMeterTest {
    static int count;
    static void check(boolean ok,String label){
        if(!ok)throw new AssertionError(label);
        count++; System.out.println("PASS "+label);
    }
    static boolean rate(ArnePassiveMeter.Reading r,double down,double up){
        return r!=null&&r.state==ArnePassiveMeter.State.RATE&&r.downBps==down&&r.upBps==up;
    }
    static boolean same(ArnePassiveMeter.Reading a,ArnePassiveMeter.Reading b){
        if(a==null||b==null)return a==b;
        return a.state==b.state && a.windowMs==b.windowMs &&
            Double.doubleToLongBits(a.downBps)==Double.doubleToLongBits(b.downBps) &&
            Double.doubleToLongBits(a.upBps)==Double.doubleToLongBits(b.upBps);
    }
    static void parity(){
        ArnePassiveMeter.Window nativePreferred=new ArnePassiveMeter.Window();
        ArnePassiveMeter.Window fallback=new ArnePassiveMeter.Window(false);
        java.util.Random rng=new java.util.Random(1931L);
        ArnePassiveMeter.Route[] routes={null,new ArnePassiveMeter.Route(null,false,false),
            new ArnePassiveMeter.Route(1L,true,false),new ArnePassiveMeter.Route(1L,true,true),
            new ArnePassiveMeter.Route(2L,true,false),new ArnePassiveMeter.Route(null,true,false)};
        long rx=0,tx=0,now=0; ArnePassiveMeter.Route route=routes[2];
        for(int i=0;i<100000;i++){
            if(i%23==0)route=routes[rng.nextInt(routes.length)];
            if(i%11==0)rx=0; else rx+=rng.nextInt(200000);
            if(i%17==0)tx=0; else tx+=rng.nextInt(200000);
            if(i%29==0)now=0; else now+=rng.nextInt(1500);
            long x=i%31==0?-1:rx,y=i%37==0?-1:tx,t=i%41==0?-1:now;
            if(i%43==0){nativePreferred.reset();fallback.reset();}
            if(!same(nativePreferred.sample(route,x,y,t),fallback.sample(route,x,y,t)))
                throw new AssertionError("parity fixture index "+i);
        }
        nativePreferred.reset();fallback.reset();
        ArnePassiveMeter.Route hi=routes[2];
        if(!same(nativePreferred.sample(hi,0,0,0),fallback.sample(hi,0,0,0))||
           !same(nativePreferred.sample(hi,Long.MAX_VALUE,Long.MAX_VALUE,Long.MAX_VALUE),
                 fallback.sample(hi,Long.MAX_VALUE,Long.MAX_VALUE,Long.MAX_VALUE)))
            throw new AssertionError("extreme parity");
        check(true,"100000 deterministic parity samples and extremes");
    }
    public static void main(String[] args){
        if(args.length>0 && "native".equals(args[0]))
            check(ArnePassiveMeter.Window.nativeAvailable(),"required native JNI symbol");
        parity();
        ArnePassiveMeter.Route wifi=new ArnePassiveMeter.Route(1L,true,false),
            vpn=new ArnePassiveMeter.Route(2L,true,true),offline=new ArnePassiveMeter.Route(null,false,false);
        ArnePassiveMeter.Window w=new ArnePassiveMeter.Window();
        check(w.sample(wifi,100,100,0)==null,"first reading establishes baseline");
        check(w.sample(wifi,250,500,200)==null,"short window ignored");
        check(rate(w.sample(wifi,1100,2100,1000),8000,16000),"elapsed window preserves deltas");
        check(rate(w.sample(wifi,2100,4100,3000),4000,8000),"subsequent rate exact");
        check(w.sample(vpn,3100,5100,4000)==null,"route change discards window");
        check(rate(w.sample(vpn,4100,7100,5000),4000,8000),"preserve VPN estimate");
        check(w.sample(new ArnePassiveMeter.Route(2L,true,false),5000,8000,6000)==null,"VPN mode change resets");
        check(w.sample(wifi,10,10,7000)==null,"new route baseline");
        check(w.sample(wifi,1,1,7100)==null,"counter rollback safe");
        check(w.sample(wifi,200,200,7000)==null,"clock rollback safe");
        ArnePassiveMeter.Reading unknown=w.sample(wifi,-1,100,8000);
        check(unknown.state==ArnePassiveMeter.State.UNSUPPORTED&&Double.isNaN(unknown.downBps),"unknown not zero");
        ArnePassiveMeter.Reading off=w.sample(offline,-1,-1,9000);
        check(off.state==ArnePassiveMeter.State.OFFLINE&&off.downBps==0&&off.upBps==0,"offline zero");
        check(w.sample(wifi,100,100,10000)==null,"reconnect requires baseline");
        w.reset();
        check(w.sample(wifi,200,200,11000)==null,"explicit reset safe");
        check(w.sample(wifi,200,200,-1)==null,"negative time rejected");
        check(!wifi.toString().contains("id="),"route ID absent from dump");
        System.out.println("All "+count+" passive meter checks passed.");
    }
}
