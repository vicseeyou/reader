package com.vicsee.fanqiereader;

/** 手机本地签名：直接在 arm64 上调用 libmetasec_ml.so，无需电脑。 */
public final class NativeSigner {

    private static final Object LOCK = new Object();
    private static final boolean LOADED;

    static {
        boolean ok = false;
        try {
            System.loadLibrary("metasec_ml");
            System.loadLibrary("signbridge");
            ok = true;
        } catch (Throwable ignored) {
        }
        LOADED = ok;
    }

    private NativeSigner() {}

    public static boolean isLoaded() {
        return LOADED;
    }

    /** 返回形如 "X-Argus\r\n...\r\nX-Gorgon\r\n..." 的签名块。 */
    public static String sign(String url, String header) {
        if (!LOADED) throw new IllegalStateException("本地签名库不可用（需要 arm64 设备）");
        synchronized (LOCK) {
            return nativeSign(url, header);
        }
    }

    private static native String nativeSign(String url, String header);
}
