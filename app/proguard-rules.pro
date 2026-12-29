# Keep GeckoView JNI and WebExtension bridge classes intact
-keep class org.mozilla.gecko.** { *; }
-keep class org.mozilla.geckoview.** { *; }
-keep class com.dextop.rust.crash.** { *; }
# Keep Rust JNI reverse-upcall targets invoked by name from upcall.rs
-keepclassmembers class com.dextop.rust.adblock.ObliviousHttpRelayBridge {
    java.lang.String forwardUpstreamBlockingJson(java.lang.String, java.lang.String, java.lang.String, java.lang.String, java.lang.String, byte[]);
}
-keepclassmembers class com.dextop.rust.mcp.DextopMcpServer {
    java.lang.String executeToolBlockingJson(java.lang.String, java.lang.String);
}
-dontwarn org.mozilla.**
-keepattributes *Annotation*,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
