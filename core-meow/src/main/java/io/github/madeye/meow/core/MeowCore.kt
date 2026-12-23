package io.github.madeye.meow.core

/**
 * JNI surface of the meow-android FFI crate, copied into CMFA's
 * core-meow module. The package/class name is load-bearing: the Rust
 * symbols are `Java_io_github_madeye_meow_core_MeowCore_*`.
 */
object MeowCore {
    init {
        System.loadLibrary("meow_android_ffi")
        nativeInit()
    }

    external fun nativeInit()
    external fun nativeSetHomeDir(dir: String)
    external fun nativeStartEngine(
        addr: String,
        secret: String,
        mode: String,
        builtinDns: Boolean,
        lanShare: Boolean,
    ): Int
    external fun nativeSetBuiltinDns(builtinDns: Boolean): Int
    external fun nativeSetLanShare(lanShare: Boolean): Int
    external fun nativeApiSecret(): String?
    external fun nativeTunIpv6(): Boolean
    external fun nativeStopEngine()

    /**
     * [protector] is any object with `protect(Int): Boolean` (CMFA's
     * markSocket bridge); [context] is an Android Context used for
     * connection-owner UID/package lookups.
     */
    external fun nativeStartTun2Socks(protector: Any, context: Any, fd: Int, dnsPort: Int): Int
    external fun nativeIsRunning(): Boolean
    external fun nativeGetUploadTraffic(): Long
    external fun nativeGetDownloadTraffic(): Long
    external fun nativeValidateConfig(yaml: String): Int
    external fun nativeGetLastError(): String
    external fun nativeVersion(): String
    external fun nativeGetLogs(): String

    // CMFA core-meow additions.
    external fun nativeSetOverrideYaml(yaml: String)
    external fun nativeEffectiveInbound(yaml: String): String
    external fun nativeStrippedConfig(yaml: String): String
    external fun nativeSetLogLevel(level: String): Int
    external fun nativeSetMixedListener(
        enabled: Boolean,
        bind: String,
        port: Int,
        authentication: String,
    ): Int
    external fun nativeSyncDnsResolver()
}
