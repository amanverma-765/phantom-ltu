package org.lsposed.lspd.nativebridge;

/**
 * JNI bridge for Dart-side integrity SSL_write/SSL_read body rewriting on libflutter.so.
 */
public class IntegrityBridge {

    public static native void setMode(int mode);

    public static native void setToken(String nonce, String token);

    public static native void clearTokens();
}
