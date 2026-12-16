# Keep GeckoView JNI and WebExtension bridge classes intact
-keep class org.mozilla.gecko.** { *; }
-keep class org.mozilla.geckoview.** { *; }
-keep class com.dextop.rust.crash.** { *; }
-dontwarn org.mozilla.**
-keepattributes *Annotation*,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
