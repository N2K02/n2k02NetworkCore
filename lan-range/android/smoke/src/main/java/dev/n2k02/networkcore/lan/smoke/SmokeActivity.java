package dev.n2k02.networkcore.lan.smoke;
import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;
import dev.n2k02.networkcore.lan.ServerRange;
import dev.n2k02.networkcore.lan.ServerRange.Policy;

/** R8 release smoke of the exact built AAR; no access to the network or real media. */
public final class SmokeActivity extends Activity {
    private static void check(boolean pass, String step) {
        if (!pass) throw new AssertionError(step);
    }
    private static void result(String header, long size, Policy p, int status, long start, long end) {
        ServerRange.Result r = ServerRange.parse(header, size, p);
        check(r != null && r.status == status, "status " + header + " " + p);
        if (status == ServerRange.PART) check(r.start == start && r.endInclusive == end, "bounds");
    }
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        check(ServerRange.isAvailable(), "native load");
        result("bytes=1-3", 100, Policy.STRICT_MOVIE, 1, 1, 3);
        result("bytes=1-3,4-5", 100, Policy.STRICT_MOVIE, -1, 0, 0);
        result("bytes=1-3,4-5", 100, Policy.DLNA_COMPAT, 0, 0, 0);
        result(" BYTES = 9 - 12 ", 100, Policy.DLNA_COMPAT, 1, 9, 12);
        result("bytes=-9223372036854775808", 100, Policy.DLNA_COMPAT, 1, 0, 99);
        result("bytes=9223372036854775806-", Long.MAX_VALUE, Policy.STRICT_MOVIE, 1, Long.MAX_VALUE-1, Long.MAX_VALUE-1);
        check(ServerRange.parse("bytes=é-1", 100, Policy.STRICT_MOVIE) == null, "MUTF8 fallback");
        check(ServerRange.parse("0".repeat(4097), 100, Policy.DLNA_COMPAT) == null, "oversized fallback");
        check(ServerRange.parse(null, 100, Policy.STRICT_MOVIE) == null, "absent fallback");
        check(ServerRange.parse("bytes=1"+(char)0+"-2", 100, Policy.DLNA_COMPAT) == null, "MUTF8 embedded NUL fallback");
        TextView v = new TextView(this);
        v.setText("ARNE_LAN_NATIVE_SMOKE_OK");
        setContentView(v);
        Log.i("ArneLanSmoke", "ARNE_LAN_NATIVE_SMOKE_OK");
    }
}
