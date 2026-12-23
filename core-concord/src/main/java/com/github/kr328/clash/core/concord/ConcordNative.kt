package com.github.kr328.clash.core.concord

import androidx.annotation.Keep

/**
 * JNI surface over libconcord.so, implemented by the Rust glue crate in
 * core-concord/jni (libcore_jni.so) against Concord's C ABI
 * (concord bins/android + crates/ffi):
 *   concord_start(on_thread_start, context)   (JNI_OnLoad, once per process)
 *   concord_set_platform_host(host)           (protect / resolveUid / resolvePackage)
 *   concord_open_callback(deliver, context, release) -> session u64
 *   concord_send(session, data, len) -> i32
 *   concord_close(session)
 *   concord_adopt_fd(fd) -> handle u64   (tun.start names it {"kind":"inherited","handle":…})
 * The platform host must be registered before tun.start so outbound
 * sockets can be protected; see ConcordCore.startTun.
 */
/** Session message sink; top-level so the Rust glue can bind it by name. */
@Keep
interface ConcordDeliver {
    /** Called on a core thread; bytes valid only during the call. Return false when host is gone. */
    fun onMessage(bytes: ByteArray): Boolean

    /** The core let go of the session; no further onMessage calls. */
    fun onClosed()
}

/** VpnService side callbacks the core calls from its own threads. */
@Keep
interface ConcordPlatformHost {
    fun protect(fd: Int): Boolean
    fun resolveUid(protocol: Int, source: String, target: String): Int
    fun resolvePackage(uid: Int): String
}

@Keep
object ConcordNative {
    @JvmStatic external fun nativeSetPlatformHost(host: ConcordPlatformHost?)
    @JvmStatic external fun nativeOpen(deliver: ConcordDeliver): Long
    @JvmStatic external fun nativeSend(session: Long, data: ByteArray): Boolean
    @JvmStatic external fun nativeClose(session: Long)
    @JvmStatic external fun nativeAdoptFd(fd: Int): Long

    /**
     * Install SIGSEGV/SIGABRT/SIGBUS/SIGILL handlers that append one
     * line to the diag log at [path] before re-raising with the default
     * handler (crash behaviour unchanged). Safe to call again to move
     * the target file (daily rotation).
     */
    @JvmStatic external fun nativeInstallDiagSignalLog(path: String)

    init {
        // Loading core_jni pulls in libconcord.so (DT_NEEDED), one core per
        // process; JNI_OnLoad starts it (concord_start).
        System.loadLibrary("core_jni")
    }
}
