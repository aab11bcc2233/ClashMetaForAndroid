package com.github.kr328.clash

import android.app.Application
import android.content.Context
import com.github.kr328.clash.common.Global
import com.github.kr328.clash.common.compat.currentProcessName
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.github.kr328.clash.common.log.DiagLog
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.api.CoreEvents
import com.github.kr328.clash.core.api.ProxyCore
import com.github.kr328.clash.recovery.VpnRecovery
import com.github.kr328.clash.remote.Remote
import com.github.kr328.clash.service.util.sendServiceRecreated
import com.github.kr328.clash.util.clashDir
import java.io.File
import java.io.FileOutputStream

@Suppress("unused")
class MainApplication : Application() {

    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)

        Global.init(this)
        // Diagnostic log first, so core install failures and crashes
        // from here on leave evidence (see DiagLog).
        DiagLog.init(this, currentProcessName)
        DiagLog.installCrashHandler()
        installProxyCore()
        // DiagLog (common) cannot see ProxyCore (core); hand it the
        // abstract queryMemory as a provider. Whichever kernel is
        // installed answers, or returns null (mihomo / no session).
        DiagLog.coreMemoryProvider = { release -> Clash.queryMemory(release) }
    }

    /**
     * Concord builds (-PproxyCore=concord) swap the kernel before anything
     * touches Clash, in both the UI and the :background service process.
     * Reflection keeps the mihomo build free of a compile/runtime link to
     * the adapter (it is compileOnly there); a failure here must not take
     * the app down, so it falls back to the default core and logs.
     */
    private fun installProxyCore() {
        when (BuildConfig.PROXY_CORE) {
            "concord" -> runCatching {
                val type = Class.forName("com.github.kr328.clash.core.concord.ConcordCore")
                val core = type.getConstructor(File::class.java, Int::class.javaPrimitiveType)
                    .newInstance(clashDir, android.os.Build.VERSION.SDK_INT) as ProxyCore
                Clash.core = core
                Log.d("Proxy core: concord")
            }.onFailure { Log.e("Proxy core: concord install failed, staying on mihomo", it) }
            "meow" -> runCatching {
                val type = Class.forName("com.github.kr328.clash.core.meow.MeowCore")
                val core = type.getConstructor(
                    File::class.java, Int::class.javaPrimitiveType, Context::class.java,
                ).newInstance(clashDir, android.os.Build.VERSION.SDK_INT, this) as ProxyCore
                Clash.core = core
                Log.d("Proxy core: meow")
            }.onFailure { Log.e("Proxy core: meow install failed, staying on mihomo", it) }
        }
    }

    override fun onCreate() {
        super.onCreate()

        val processName = currentProcessName
        extractGeoFiles()
        registerUnsupportedNotice()

        Log.d("Process $processName started")

        if (processName == packageName) {
            Remote.launch()
            // Arm VPN auto-recovery (watchdog + periodic check) if
            // the VPN was intended to be running.
            VpnRecovery.init(this)
        } else {
            sendServiceRecreated()
        }
    }

    /**
     * Unsupported kernel features are safe no-ops in the adapter; surface
     * them as a toast (throttled in CoreEvents) instead of crashing.
     * Reports may arrive on background threads, so hop to the main thread.
     */
    private fun registerUnsupportedNotice() {
        val mainHandler = Handler(Looper.getMainLooper())
        CoreEvents.handler = { core, feature ->
            mainHandler.post {
                Toast.makeText(
                    this,
                    "当前内核（$core）不支持：$feature",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun extractGeoFiles() {
        clashDir.mkdirs()

        val updateDate = packageManager.getPackageInfo(packageName, 0).lastUpdateTime
        // Concord builds bundle no geo assets at all (the kernel
        // downloads a geo file itself only if a rule needs one); a
        // missing asset must not take onCreate down. Files left by an
        // older install are deleted above once the app updates.
        for (name in listOf("geoip.metadb", "geosite.dat", "ASN.mmdb", "BundleMRS.7z")) {
            val file = File(clashDir, name)
            if (file.exists() && file.lastModified() < updateDate) {
                file.delete()
            }
            if (!file.exists()) {
                runCatching {
                    // Open the asset first: creating the output file
                    // before a missing-asset throw would leave a 0-byte
                    // placeholder that looks "present" to the kernel and
                    // blocks its on-demand geo download.
                    assets.open(name).use { input ->
                        FileOutputStream(file).use { out ->
                            input.copyTo(out)
                        }
                    }
                }.onFailure {
                    file.delete()
                    Log.d("Geo asset $name not bundled, skipping")
                }
            }
        }
    }

    fun finalize() {
        Global.destroy()
    }
}
