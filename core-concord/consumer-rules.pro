# ConcordCore is instantiated reflectively from MainApplication in
# -PproxyCore=concord builds; keep it and the JNI callback surface.
-keep class com.github.kr328.clash.core.concord.ConcordCore { <init>(...); }
-keep class com.github.kr328.clash.core.concord.ConcordNative { *; }
-keep interface com.github.kr328.clash.core.concord.ConcordDeliver { *; }
-keep interface com.github.kr328.clash.core.concord.ConcordPlatformHost { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
