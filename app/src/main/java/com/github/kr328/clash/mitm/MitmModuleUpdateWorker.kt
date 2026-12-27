package com.github.kr328.clash.mitm

import android.content.Context
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.github.kr328.clash.common.log.DiagLog
import com.github.kr328.clash.util.clashDir
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit

/**
 * Daily MITM module refresh via WorkManager (system-scheduled, no
 * polling or wakelocks). Changed modules are pushed to the kernel
 * through the same reload path as the settings UI; when the VPN is
 * not running the new text simply applies at the next profile load.
 */
class MitmModuleUpdateWorker(
    context: Context,
    params: WorkerParameters,
) : Worker(context, params) {

    override fun doWork(): Result {
        val changed = MitmModuleFetcher.refreshEnabled(applicationContext.clashDir)
        DiagLog.log("mitm", "periodic module update done, changed=$changed")
        if (changed) {
            runCatching {
                runBlocking { withClash { reloadMitmModules() } }
            }.onFailure {
                // Service not up: ConfigurationModule re-reads the
                // store before the next profile load anyway.
                DiagLog.log("mitm", "kernel reload after update skipped", it)
            }
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "mitm_module_update"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequest.Builder(
                MitmModuleUpdateWorker::class.java, 1, TimeUnit.DAYS,
            ).setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            ).build()
            // Same manual-init fallback as VpnRecovery: the default
            // initializer may be disabled in the manifest.
            val workManager = try {
                WorkManager.getInstance(context)
            } catch (e: IllegalStateException) {
                WorkManager.initialize(
                    context.applicationContext, Configuration.Builder().build())
                WorkManager.getInstance(context)
            }
            workManager.enqueueUniquePeriodicWork(
                WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
