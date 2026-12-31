package dev.n2k02.networkcore;

import java.util.Objects;

/** Pure accounting of Android-supplied device counters. No sockets, polling or permissions. */
public final class ArnePassiveMeter {
    public static final long MIN_WINDOW_MS=500L;
    private ArnePassiveMeter(){}
    public enum State { RATE, OFFLINE, UNSUPPORTED }
    public static final class Route {
        // Route handles are used only for baseline equality, never exposed by diagnostics.
        final Long id;
        final boolean online,vpn;
        public Route(Long id,boolean online,boolean vpn){this.id=id;this.online=online;this.vpn=vpn;}
        @Override public boolean equals(Object o) {
            if(!(o instanceof Route))return false;
            Route r=(Route)o;
            return Objects.equals(id,r.id)&&online==r.online&&vpn==r.vpn;
        }
        @Override public int hashCode(){return Objects.hash(id,online,vpn);}
        @Override public String toString(){return "Route(online="+online+",vpn="+vpn+")";}
    }
    public static final class Reading {
        public final double downBps,upBps;
        public final State state;
        public final long windowMs;
        private Reading(double down,double up,State state,long windowMs) {
            this.downBps=down; this.upBps=up; this.state=state; this.windowMs=windowMs;
        }
    }

    public static boolean counted(long rx,long tx){return rx>=0&&tx>=0;}
    public static Reading withoutMeasuring(boolean online,long rx,long tx) {
        if(!online)return new Reading(0.0,0.0,State.OFFLINE,0);
        if(!counted(rx,tx))return new Reading(Double.NaN,Double.NaN,State.UNSUPPORTED,0);
        return null;
    }

    /** Same-owner-thread window over cumulative counters, not an active speed test. */
    public static final class Window {
        private final boolean preferNative;
        private final double[] nativeOutput;
        private Route lastRoute;
        public Window(){this(true);}
        Window(boolean preferNative){this.preferNative=preferNative; nativeOutput=preferNative?new double[2]:null;}
        public static boolean nativeAvailable(){return ArnePassiveNative.available();}
        private long lastRx=-1,lastTx=-1,lastMs;
        public void reset(){lastRoute=null;lastRx=-1;lastTx=-1;lastMs=0;}
        private void baseline(Route route,long rx,long tx,long now){
            lastRoute=route;lastRx=rx;lastTx=tx;lastMs=now;
        }
        public Reading sample(Route route,long rx,long tx,long now) {
            if(preferNative) {
                int action=ArnePassiveNative.sample(route!=null,route!=null&&route.online,route!=null&&route.vpn,
                    route!=null&&route.equals(lastRoute),rx,tx,now,lastRx,lastTx,lastMs,nativeOutput);
                switch(action) {
                    case 0: reset(); return null;
                    case 1: baseline(route,rx,tx,now); return null;
                    case 2: return null;
                    case 3:
                        long elapsed=now-lastMs;
                        baseline(route,rx,tx,now);
                        return new Reading(nativeOutput[0],nativeOutput[1],State.RATE,elapsed);
                    case 4: reset(); return new Reading(0.0,0.0,State.OFFLINE,0);
                    case 5: reset(); return new Reading(Double.NaN,Double.NaN,State.UNSUPPORTED,0);
                    // Incompatible/missing JNI symbol falls back before baseline changes.
                    default: break;
                }
            }
            if(route==null||now<0){reset();return null;}
            Reading unavailable=withoutMeasuring(route.online,rx,tx);
            if(unavailable!=null){reset();return unavailable;}
            if(!route.equals(lastRoute)||now<lastMs||rx<lastRx||tx<lastTx){
                baseline(route,rx,tx,now);return null;
            }
            long elapsed=now-lastMs;
            if(elapsed<MIN_WINDOW_MS)return null;
            double seconds=elapsed/1000.0;
            long dRx=rx-lastRx,dTx=tx-lastTx;
            baseline(route,rx,tx,now);
            // Compatibility with existing NetSpeed VPN accounting estimate.
            // This does not classify per-transport traffic or split-routing.
            double share=route.vpn?0.5:1.0;
            return new Reading(dRx*8.0/seconds*share,dTx*8.0/seconds*share,State.RATE,elapsed);
        }
    }
}
