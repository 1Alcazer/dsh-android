package dev.dsh.android;

/**
 * JNI bridge to {@code libdsh_android_host.so} compiled for ARMv8.1-A Bionic.
 *
 * <p>Provides native hardware introspection, fast PEM CA bundle synthesis from
 * Android's Conscrypt/system trust stores, W^X-compliant nativeLibraryDir tool
 * symlinks, and process-group teardown.</p>
 */
public final class NativeBridge {
    static {
        System.loadLibrary("dsh_android_host");
    }

    private NativeBridge() {
    }

    public static native String nativeHardwareSummary();

    public static native int nativeRecommendedHeapMb();

    public static native int nativeRecommendedThreadPoolSize();

    public static native String nativeBuildCaBundle(String outPemPath);

    public static native int nativeEnsureSymlinks(String nativeLibDir, String binDir);

    public static native int nativeKillProcessGroup(int pid, int sig);
}
