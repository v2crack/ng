package com.v2ray.ang.service;

/** Optional JNI declarations; include in the app only when packaging libbyedpi-hev.so. */
public final class ByeDpiHevNative {
    static { System.loadLibrary("byedpi-hev"); }
    private ByeDpiHevNative() {}
    public static final int IDLE = 0, STARTING = 1, RUNNING = 2, STOPPING = 3,
            STOPPED = 4, FAILED = 5;
    public static native int start(String configPath, int fd);
    public static native int state();
    /** Aggregate counters: tun reads, IPv4 TCP SYN, accepts, UDS success,
     * UDS failure, tun write success, tun write failure. Snapshot is approximate. */
    public static native long[] diagnosticCounters();
    public static native void stop();
}
