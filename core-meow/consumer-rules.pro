# MeowCore adapter is instantiated reflectively from MainApplication in
# -PproxyCore=meow builds; keep it and the JNI surface.
-keep class com.github.kr328.clash.core.meow.MeowCore { <init>(...); }
-keep class io.github.madeye.meow.core.MeowCore { *; }
-keep class com.github.kr328.clash.core.meow.ProtectBridge { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
