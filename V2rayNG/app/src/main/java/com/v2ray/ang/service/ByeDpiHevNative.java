package com.v2ray.ang.service;

/** Single-use HEV controller; this library is confined to the ByeDPI process. */
public final class ByeDpiHevNative {
    static { System.loadLibrary("byedpi-hev"); }
    private ByeDpiHevNative() {}
    public static final int IDLE = 0, STARTING = 1, RUNNING = 2, STOPPING = 3,
            STOPPED = 4, FAILED = 5;
    public static native int start(String configPath, int fd);
    public static native int state();
    public static native long[] diagnosticCounters();
    public static native void stop();
}
