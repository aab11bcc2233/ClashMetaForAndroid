package com.github.kr328.clash.core.api

import java.util.concurrent.ConcurrentHashMap

/**
 * Unified "unsupported feature" notice channel.
 *
 * Kernel adapters (Concord, later meow-rs) must never crash the shell for a
 * feature they do not implement: they return a safe default and report the
 * feature here. The app layer registers [handler] once (toast on the main
 * thread); reports are throttled per feature so repeated UI operations do
 * not spam. MihomoCore supports everything and never reports.
 */
object CoreEvents {
    @Volatile
    var handler: ((core: String, feature: String) -> Unit)? = null

    /** Raw user-visible notice (e.g. a listener that failed to bind). */
    @Volatile
    var noticeHandler: ((message: String) -> Unit)? = null

    private const val THROTTLE_MS = 30_000L
    private val lastShown = ConcurrentHashMap<String, Long>()

    fun reportUnsupported(core: String, feature: String) {
        val now = System.currentTimeMillis()
        val key = "$core:$feature"
        val last = lastShown[key] ?: 0L
        if (now - last < THROTTLE_MS) return
        lastShown[key] = now
        try {
            handler?.invoke(core, feature)
        } catch (_: Throwable) {
            // A broken notice handler must never take the core down.
        }
    }

    fun reportNotice(key: String, message: String) {
        val now = System.currentTimeMillis()
        if (now - (lastShown[key] ?: 0L) < THROTTLE_MS) return
        lastShown[key] = now
        try {
            noticeHandler?.invoke(message)
        } catch (_: Throwable) {
            // A broken notice handler must never take the core down.
        }
    }
}
