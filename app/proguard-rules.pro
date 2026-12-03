# Native Rust core is reached through one static native method.
-keep class com.amz.browser.rust.RustBridge { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep line numbers useful for crash reports without shipping full debug info.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
