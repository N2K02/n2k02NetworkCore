package dev.n2k02.networkcore.updatersmoke;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import dev.n2k02.networkcore.RustCore;
import dev.n2k02.networkcore.AdaptiveNetworkSelector;
import dev.n2k02.networkcore.AdaptivePolicy;
import dev.n2k02.networkcore.AdaptiveMode;
import dev.n2k02.networkcore.AdaptiveRoute;
import dev.n2k02.networkcore.AdaptiveOutcome;
import dev.n2k02.networkcore.AdaptiveBackend;

public final class SmokeActivity extends Activity {
    private static void check(boolean ok, String step) {
        if (!ok) throw new AssertionError(step);
    }
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        check(RustCore.INSTANCE.getAvailable(), "native load");
        check(RustCore.validate(206, "bytes 0-4/10", 5L, "", 0L, 5L, 10L, "\"tag\"", "\"tag\""), "range");
        check(!RustCore.validate(200, "bytes 0-4/10", 5L, "", 0L, 5L, 10L, "\"tag\"", "\"tag\""), "reject range");
        try {
            File payload = File.createTempFile("synthetic", ".bin", getCacheDir());
            try (FileOutputStream out = new FileOutputStream(payload)) { out.write(new byte[]{97,98,99}); }
            check("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad".equals(RustCore.hash(payload.getAbsolutePath())), "digest");
            check(payload.delete(), "cleanup");
            File quota = new File(getCacheDir(), "quota-" + java.util.UUID.randomUUID());
            check(RustCore.reserve(quota.getAbsolutePath(), "2027-01-01", 2L, 3L, 4L), "reserve");
            check(!RustCore.reserve(quota.getAbsolutePath(), "2027-01-01", 2L, 3L, 4L), "quota bound");
        } catch (java.io.IOException ex) { throw new AssertionError(ex); }
        AdaptiveNetworkSelector adaptive = new AdaptiveNetworkSelector();
        AdaptivePolicy policy = new AdaptivePolicy(AdaptiveMode.AUTO,
                true, false, true, false, true, false, true, true, true, true,
                true, true, false, false, false, false, false, false,
                10000000L, 2000000L, 20000L);
        check(adaptive.choose(policy,0).getBackend()==AdaptiveBackend.RUST, "adaptive select");
        check(adaptive.observe(AdaptiveRoute.WIFI,1500000L,1000L,100L,1000L,AdaptiveOutcome.COMPLETE), "adaptive observe");
        check(adaptive.choose(new AdaptivePolicy(),1001L).getRoute()==AdaptiveRoute.UNAVAILABLE, "policy no bypass");
        check(RustCore.updateShareNative(0L,0L,0L,2L,0L,500,true,false)==0, "share budget");
        TextView v = new TextView(this);
        v.setText("ARNE_UPDATER_NATIVE_SMOKE_OK");
        setContentView(v);
        Log.i("ArneUpdaterSmoke","ARNE_UPDATER_NATIVE_SMOKE_OK");
    }
}
