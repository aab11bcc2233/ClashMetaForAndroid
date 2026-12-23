package com.github.kr328.clash.common.log

/**
 * Kernel-reported memory breakdown, in KiB. Every field is nullable:
 * a kernel fills what it can account for and leaves the rest null
 * (mihomo/meow may return no breakdown at all). Process PSS/RSS
 * itself is shell-side and kernel-agnostic — see
 * [DiagLog.processPssKb] / [DiagLog.processRssKb] — so this type only
 * carries the core's own accounting on top of it.
 *
 * Lives in common (the leaf module) so both DiagLog (common) and the
 * ProxyCore interface (core) can use it without a dependency cycle.
 */
data class CoreMemory(
    /** Core-reported RSS of the process hosting the kernel. */
    val rssKb: Long? = null,
    val rssAnonKb: Long? = null,
    val rssFileKb: Long? = null,
    val nativeHeapKb: Long? = null,
)
