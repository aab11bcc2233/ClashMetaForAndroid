package com.github.kr328.clash.common.log

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * File-backed diagnostic log for "the VPN stopped by itself" reports.
 * Event-driven only (lifecycle, session, crash, exit reasons) — never
 * per-connection traffic — so idle cost is zero writes and no wakeups.
 *
 * Files live in getExternalFilesDir(null)/logs/diag-YYYY-MM-DD.log so the
 * user can pull them with a file manager, no root/adb needed. Both the
 * main and :background processes append; O_APPEND single-line writes keep
 * concurrent appends from interleaving.
 */
object DiagLog {
    private const val RETAIN_DAYS = 7
    // Hard size caps: diagnostics must never grow unbounded.
    private const val MAX_FILE_BYTES = 512L * 1024          // per day file, then rotate to .1
    private const val MAX_DIR_BYTES = 4L * 1024 * 1024      // whole logs dir, oldest deleted
    private const val MAX_ENTRY_BYTES = 32 * 1024           // single entry (crash stacks)
    private const val THROTTLE_WINDOW_MS = 60_000L          // same-key repeats merged
    private const val WATERMARK_FILE = ".exit-watermark"

    @Volatile
    private var logDir: File? = null

    @Volatile
    private var processName: String = "?"

    private val lock = Any()
    private val throttle = HashMap<String, LongArray>() // key -> [windowStart, suppressed]
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    /**
     * Kernel memory-breakdown provider, registered by the app layer
     * after core install and backed by ProxyCore.queryMemory. The
     * type is the abstract [CoreMemory] (common module), so DiagLog
     * stays core-agnostic and no module cycle appears (core depends
     * on common, not the reverse). Argument true asks the kernel to
     * also release memory (trim pressure). Null provider / null
     * result (mihomo, no session) -> snapshot logs process numbers
     * only.
     */
    @Volatile
    var coreMemoryProvider: ((release: Boolean) -> CoreMemory?)? = null

    fun init(context: Context, process: String) {
        processName = process
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "logs")
        runCatching { dir.mkdirs() }
        logDir = dir
        cleanupOld(dir)
        log("diag", "process start name=$process pid=${Process.myPid()} " +
            "sdk=${Build.VERSION.SDK_INT} device=${Build.MANUFACTURER}/${Build.MODEL}")
        recordExitReasons(context)
        registerTrimCallbacks(context)
        memorySnapshot("process start")
    }

    /**
     * Memory-pressure early warning. onTrimMemory usually precedes a
     * LOW_MEMORY kill (though a hard kill can skip it), so logging the
     * level + a memory snapshot shows whether pressure built up slowly
     * or hit suddenly. Same level repeats are throttled to 1/minute.
     */
    private fun registerTrimCallbacks(context: Context) {
        runCatching {
            context.applicationContext.registerComponentCallbacks(object : ComponentCallbacks2 {
                override fun onTrimMemory(level: Int) {
                    logThrottled("trim:$level", "mem",
                        "onTrimMemory level=${trimName(level)}($level)")
                    // Levels are not one scale: RUNNING_* (5/10/15) mean
                    // device pressure while running, UI_HIDDEN (20) and
                    // above mean visibility/LRU position. A >= comparison
                    // against RUNNING_CRITICAL would treat every UI exit
                    // as critical pressure and release core memory, so
                    // match the running levels exactly. Note apps are
                    // not notified of RUNNING_* on API 34-37 at all; on
                    // those versions this stays log-only (UI_HIDDEN).
                    when (level) {
                        ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ->
                            memorySnapshot("trim ${trimName(level)}")
                        ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ->
                            memorySnapshot("trim ${trimName(level)}",
                                releaseCore = true)
                    }
                }

                override fun onLowMemory() {
                    logThrottled("lowmemory", "mem", "onLowMemory")
                    memorySnapshot("onLowMemory", releaseCore = true)
                }

                override fun onConfigurationChanged(newConfig: Configuration) {}
            })
        }
    }

    private fun trimName(level: Int): String = when (level) {
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "RUNNING_MODERATE"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
        ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "UI_HIDDEN"
        ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "BACKGROUND"
        ComponentCallbacks2.TRIM_MEMORY_MODERATE -> "MODERATE"
        ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "COMPLETE"
        else -> "level=$level"
    }

    /**
     * One-line memory snapshot. PSS/RSS from Debug.MemoryInfo +
     * /proc/self/status (VmRSS); the core shares this process
     * (:background), so process RSS already includes kernel memory —
     * the provider adds the core's own rss accounting when available.
     * Event-driven only, never polled.
     */
    fun memorySnapshot(reason: String, releaseCore: Boolean = false) {
        runCatching {
            val mi = Debug.MemoryInfo()
            Debug.getMemoryInfo(mi)
            val runtime = Runtime.getRuntime()
            val heapUsedKb = (runtime.totalMemory() - runtime.freeMemory()) / 1024
            val heapMaxKb = runtime.maxMemory() / 1024
            val nativeKb = Debug.getNativeHeapAllocatedSize() / 1024
            // Provider may RPC into the core; cap it so a wedged core
            // cannot stall the trim callback (main thread) — snapshot
            // still logs process numbers.
            val core = coreMemoryProvider?.let { provider ->
                var result: CoreMemory? = null
                val thread = Thread { result = runCatching { provider(releaseCore) }.getOrNull() }
                thread.isDaemon = true
                thread.start()
                thread.join(2_000)
                result
            }
            log("mem", "snapshot reason=$reason pss=${mi.totalPss}KB rss=${processRssKb()}KB " +
                "javaHeap=${heapUsedKb}/${heapMaxKb}KB nativeHeap=${nativeKb}KB " +
                "dalvikPss=${mi.dalvikPss}KB nativePss=${mi.nativePss}KB otherPss=${mi.otherPss}KB" +
                coreFragment(core))
        }
    }

    // Core breakdown fields, written only when the kernel reported
    // them; field names unchanged from the probe era for log compat.
    private fun coreFragment(core: CoreMemory?): String {
        if (core == null) return ""
        return buildString {
            core.rssKb?.let { append(" coreRss=${it}KB") }
            core.rssAnonKb?.let { append(" coreRssAnon=${it}KB") }
            core.rssFileKb?.let { append(" coreRssFile=${it}KB") }
            core.nativeHeapKb?.let { append(" coreNativeHeap=${it}KB") }
        }
    }

    /**
     * This process's PSS in KiB (-1 when unreadable), same caliber as
     * the snapshot's pss= field. Shell-side and kernel-agnostic: the
     * :background process hosts whichever kernel is packaged, and PSS
     * is the proportionally-shared footprint LOW_MEMORY kills weigh —
     * the number the Running card shows.
     */
    // Debug.getMemoryInfo walks the process's memory maps (smaps) —
    // far pricier than the /proc RSS read it replaced, and the card
    // polls on the 1s tick. Cache for 5s: the number needs no 1s
    // freshness. Diag snapshots read getMemoryInfo directly and are
    // unaffected.
    @Volatile
    private var cachedPssKb = -1L

    @Volatile
    private var cachedPssAtMs = 0L

    fun processPssKb(): Long {
        val now = SystemClock.elapsedRealtime()
        val cached = cachedPssKb
        if (cached > 0 && now - cachedPssAtMs < 5_000) {
            return cached
        }
        val fresh = runCatching {
            val mi = Debug.MemoryInfo()
            Debug.getMemoryInfo(mi)
            mi.totalPss.toLong().takeIf { it > 0 } ?: -1L
        }.getOrDefault(-1L)
        if (fresh > 0) {
            cachedPssKb = fresh
            cachedPssAtMs = now
        }
        return fresh
    }

    /**
     * This process's RSS in KiB (-1 when unreadable). Shell-side and
     * kernel-agnostic; kept for diag snapshots, where the RSS/PSS gap
     * shows shared and file-backed pages.
     */
    fun processRssKb(): Long = runCatching {
        File("/proc/self/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("VmRSS:") }
                ?.filter { it.isDigit() }?.toLongOrNull() ?: -1L
        }
    }.getOrDefault(-1L)

    /** Today's log file path, for the native signal handler. */
    fun currentFilePath(): String? = logDir?.let {
        // SimpleDateFormat is not thread-safe; all other uses hold lock.
        val day = synchronized(lock) { dayFormat.format(Date()) }
        File(it, "diag-$day.log").absolutePath
    }

    fun log(tag: String, message: String) = logThrottled(null, tag, message)

    /**
     * Like [log], but repeats with the same [key] inside one minute are
     * merged: first occurrence written, the rest counted and reported
     * once when the window rolls over. For high-frequency failures
     * (e.g. RPC errors against a dead core).
     */
    fun logThrottled(key: String?, tag: String, message: String) {
        val dir = logDir ?: return
        val now = Date()
        var text = message
        synchronized(lock) {
            if (key != null) {
                val state = throttle.getOrPut(key) { longArrayOf(0L, 0L) }
                if (now.time - state[0] < THROTTLE_WINDOW_MS) {
                    state[1]++
                    return
                }
                if (state[1] > 0) {
                    text = "$message (suppressed ${state[1]} repeats in last minute)"
                }
                state[0] = now.time
                state[1] = 0
            }
            var bytes = "${timeFormat.format(now)} [$processName/${Process.myPid()}] $tag: $text\n"
                .toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_ENTRY_BYTES) {
                bytes = bytes.copyOf(MAX_ENTRY_BYTES) +
                    "\n...[entry truncated at ${MAX_ENTRY_BYTES / 1024}KB]\n".toByteArray(Charsets.UTF_8)
            }
            runCatching {
                val file = File(dir, "diag-${dayFormat.format(now)}.log")
                if (file.length() + bytes.size > MAX_FILE_BYTES) rotate(dir, file)
                FileOutputStream(file, true).use { it.write(bytes) }
                enforceDirCap(dir)
            }
        }
    }

    /** Keep one previous segment (diag-YYYY-MM-DD.1.log), drop older. */
    private fun rotate(dir: File, file: File) {
        val rotated = File(dir, file.name.removeSuffix(".log") + ".1.log")
        rotated.delete()
        file.renameTo(rotated)
    }

    private fun enforceDirCap(dir: File) {
        val files = dir.listFiles()
            ?.filter { it.name.startsWith("diag-") }
            ?.sortedBy { it.lastModified() }
            ?: return
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= MAX_DIR_BYTES) break
            // Never delete today's active file to meet the cap; the
            // per-file rotation already bounds it.
            if (file.name == "diag-${dayFormat.format(Date())}.log") continue
            total -= file.length()
            file.delete()
        }
    }

    fun log(tag: String, message: String, throwable: Throwable) {
        log(tag, "$message\n${throwable.stackTraceToString()}")
    }

    /**
     * Persist uncaught Kotlin/Java crashes, then hand over to the
     * previous handler so crash behaviour (dialog, process death) is
     * unchanged.
     */
    fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            log("crash", "uncaught on thread ${thread.name}", throwable)
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                Process.killProcess(Process.myPid())
            }
        }
    }

    /**
     * ApplicationExitInfo (API 30+) tells us why previous processes of
     * this package died — system kill, native crash, ANR, user stop —
     * which is exactly what distinguishes a HyperOS kill from a core
     * crash. A timestamp watermark in the log dir keeps both processes
     * from recording the same exit twice.
     */
    private fun recordExitReasons(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        val dir = logDir ?: return
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 16)
            if (exits.isEmpty()) return
            val watermarkFile = File(dir, WATERMARK_FILE)
            RandomAccessFile(watermarkFile, "rw").use { raf ->
                raf.channel.lock().use {
                    val watermark = raf.readLine()?.toLongOrNull() ?: 0L
                    var newest = watermark
                    // Oldest first so the log reads chronologically.
                    for (exit in exits.sortedBy { it.timestamp }) {
                        if (exit.timestamp <= watermark) continue
                        newest = maxOf(newest, exit.timestamp)
                        log(
                            "exit",
                            "prev process=${exit.processName} pid=${exit.pid} " +
                                "reason=${reasonName(exit.reason)} status=${exit.status} " +
                                "at=${synchronized(lock) { timeFormat.format(Date(exit.timestamp)) }} " +
                                "importance=${exit.importance} pss=${exit.pss} rss=${exit.rss} " +
                                "desc=${exit.description}"
                        )
                    }
                    if (newest != watermark) {
                        raf.seek(0)
                        raf.setLength(0)
                        raf.write(newest.toString().toByteArray(Charsets.UTF_8))
                    }
                }
            }
        }
    }

    private fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_UNKNOWN -> "UNKNOWN"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED(native-crash?)"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
        else -> "reason=$reason"
    }

    private fun cleanupOld(dir: File) {
        runCatching {
            val cutoff = System.currentTimeMillis() - RETAIN_DAYS * 24L * 60 * 60 * 1000
            dir.listFiles()?.forEach { file ->
                if (file.name.startsWith("diag-") && file.lastModified() < cutoff) {
                    file.delete()
                }
            }
        }
    }
}
