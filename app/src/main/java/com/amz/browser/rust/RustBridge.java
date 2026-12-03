package com.amz.browser.rust;

/**
 * The single JNI entry point. One JSON string in, one JSON string out keeps the
 * ABI stable while the Rust core evolves.
 *
 * Kept as Java instead of Kotlin so the JVM emits a real {@code static native}
 * method named exactly {@code Java_com_amz_browser_rust_RustBridge_dispatch}.
 */
public final class RustBridge {

    static {
        System.loadLibrary("amz_core");
    }

    private RustBridge() {
    }

    public static native String dispatch(String request);
}
