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
    public static void main(String[] args){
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
