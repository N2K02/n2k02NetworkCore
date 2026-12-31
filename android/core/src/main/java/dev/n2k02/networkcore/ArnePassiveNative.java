package dev.n2k02.networkcore;

/** Narrow JNI implementation sharing the core's already packaged four-ABI library. */
final class ArnePassiveNative {
    private ArnePassiveNative(){}
    private static volatile boolean available = load();
    private static boolean load() {
        try { System.loadLibrary("n2k02_network_jni"); return sampleNative(false,false,false,false,0,0,0,0,0,0,null)==0; }
        catch (LinkageError | SecurityException e) { return false; }
    }
    static boolean available(){return available;}
    static int sample(boolean valid,boolean online,boolean vpn,boolean same,
                      long rx,long tx,long now,long lastRx,long lastTx,long lastMs,double[] out) {
        if(!available)return -1;
        try {return sampleNative(valid,online,vpn,same,rx,tx,now,lastRx,lastTx,lastMs,out);}
        catch(LinkageError | SecurityException e){available=false; return -1;}
    }
    private static native int sampleNative(boolean valid, boolean online, boolean vpn, boolean same,
        long rx,long tx,long now,long lastRx,long lastTx,long lastMs,double[] out);
}
