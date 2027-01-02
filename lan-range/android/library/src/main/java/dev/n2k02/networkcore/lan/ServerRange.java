package dev.n2k02.networkcore.lan;

/**
 * Optional pure inbound HTTP Range parser. Null result means caller's original
 * managed parser must be used. No networking, permissions, files or native
 * initialization until first native use. Result bounds are inclusive.
 */
public final class ServerRange {
    private ServerRange() {}
    public static final int UNSATISFIABLE = -1;
    public static final int FULL = 0;
    public static final int PART = 1;

    public enum Policy {
        STRICT_MOVIE(0), DLNA_COMPAT(1);
        final int id;
        Policy(int id) { this.id = id; }
    }
    public static final class Result {
        public final int status;
        public final long start;
        public final long endInclusive;
        private Result(int status, long start, long endInclusive) {
            this.status = status;
            this.start = start;
            this.endInclusive = endInclusive;
        }
    }

    // 0=not yet tried, 1=loaded, 2=unavailable. Independent callers may share
    // one process without repeatedly trying a missing/unsupported ABI library.
    private static volatile int state = 0;
    public static boolean isAvailable() {
        if (state == 0) {
            synchronized (ServerRange.class) {
                if (state == 0) {
                    try {
                        System.loadLibrary("n2k02_networkcore_lan");
                        state = 1;
                    } catch (LinkageError | SecurityException error) {
                        state = 2;
                    }
                }
            }
        }
        return state == 1;
    }

    /** A null/oversized/non-ASCII header or unavailable JNI returns null for fallback. */
    public static Result parse(String header, long total, Policy policy) {
        if (header == null || header.length() > 4096 || policy == null || !isAvailable()) {
            return null;
        }
        final long[] bounds = new long[2];
        final int status;
        try {
            status = parseNative(header, total, policy.id, bounds);
        } catch (LinkageError | SecurityException error) {
            state = 2;
            return null;
        }
        // Recheck untrusted JNI output before callers use it for file I/O.
        if (status < UNSATISFIABLE || status > PART) return null;
        if (status == PART && (bounds[0] < 0 || bounds[1] < bounds[0] || bounds[1] >= total)) return null;
        return new Result(status, bounds[0], bounds[1]);
    }

    private static native int parseNative(String header, long total, int policy, long[] bounds);
}
