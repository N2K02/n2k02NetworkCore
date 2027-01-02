# JNI export name must not be renamed by R8. No broad keep rule.
-keep class dev.n2k02.networkcore.lan.ServerRange {
    private static native int parseNative(java.lang.String, long, int, long[]);
}
