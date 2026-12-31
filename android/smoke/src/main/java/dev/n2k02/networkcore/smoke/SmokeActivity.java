package dev.n2k02.networkcore.smoke;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;
import java.util.List;
import dev.n2k02.networkcore.ByteSpan;
import dev.n2k02.networkcore.RangePlanner;
import dev.n2k02.networkcore.StreamingPlanner;
import dev.n2k02.networkcore.LiveRecoveryPolicy;
import dev.n2k02.networkcore.LivePolicyBackend;
import dev.n2k02.networkcore.ArnePassiveMeter;
import dev.n2k02.networkcore.MeasurementLease;

/** Exercises native calls via the actual minified consumer of the published AAR. */
public final class SmokeActivity extends Activity {
    private static void check(boolean ok, String step) {
        if (!ok) throw new AssertionError(step);
    }
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        check(StreamingPlanner.INSTANCE.getNativeAvailable(), "native load");
        List<ByteSpan> spans = RangePlanner.INSTANCE.plan(10L, 2, 1L);
        check(spans.size() == 2 && spans.get(0).getStart()==0 && spans.get(0).getEnd()==5 && spans.get(1).getEnd()==10, "range planner");
        check(StreamingPlanner.INSTANCE.validRange(206, "bytes 0-4/10", 5L, "", 0L, 5L, 10L, "\"tag\"", "\"tag\""), "native validator");
        check(!StreamingPlanner.INSTANCE.validRange(200, "bytes 0-4/10", 5L, "", 0L, 5L, 10L, "\"tag\"", "\"tag\""), "invalid response");
        check(StreamingPlanner.INSTANCE.workers(4, 8, 5L, 10L, false)==5, "worker policy");
        check(LiveRecoveryPolicy.INSTANCE.recovery(0, false).getBackend()==LivePolicyBackend.RUST, "live native policy");
        check(LiveRecoveryPolicy.INSTANCE.recovery(0,true).getRetryMs()==10000L, "thermal recovery");
        check(MeasurementLease.Companion.getAvailable(), "measurement JNI ABI");
        check(ArnePassiveMeter.counted(100L,200L) && !ArnePassiveMeter.counted(-1L,200L), "passive counters");
        check(ArnePassiveMeter.Window.nativeAvailable(), "passive native JNI");
        ArnePassiveMeter.Window window = new ArnePassiveMeter.Window();
        ArnePassiveMeter.Route route = new ArnePassiveMeter.Route(1L,true,true);
        check(window.sample(route,100L,100L,0L)==null,"passive native baseline");
        ArnePassiveMeter.Reading rate=window.sample(route,1100L,2100L,1000L);
        check(rate!=null&&rate.downBps==4000.0&&rate.upBps==8000.0,"passive native VPN compatibility");
        TextView v = new TextView(this);
        v.setText("ARNE_CORE_NATIVE_SMOKE_OK");
        setContentView(v);
        Log.i("ArneCoreSmoke","ARNE_CORE_NATIVE_SMOKE_OK");
    }
}
