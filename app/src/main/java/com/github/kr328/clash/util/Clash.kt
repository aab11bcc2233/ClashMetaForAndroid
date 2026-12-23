package com.github.kr328.clash.util

import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.github.kr328.clash.common.compat.startForegroundServiceCompat
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.log.DiagLog
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.recovery.VpnRecovery
import com.github.kr328.clash.service.ClashService
import com.github.kr328.clash.service.StatusProvider
import com.github.kr328.clash.service.TunService
import com.github.kr328.clash.service.util.sendBroadcastSelf

/**
 * [recovery] true when VpnRecovery is restarting after an unexpected
 * stop: same start path, but the crash-loop backoff state is kept
 * (a manual start resets it). [manual] false for boot/package-
 * replaced restore, which is not a user action.
 */
fun Context.startClashService(
    recovery: Boolean = false,
    manual: Boolean = true
): Intent? {
    val startTun = UiStore(this).enableVpn

    if (startTun) {
        val vpnRequest = VpnService.prepare(this)
        if (vpnRequest != null)
            return vpnRequest

        StatusProvider.vpnIntended = true
        startForegroundServiceCompat(TunService::class.intent)
    } else {
        StatusProvider.vpnIntended = true
        startForegroundServiceCompat(ClashService::class.intent)
    }

    if (!recovery)
        VpnRecovery.onStart(this, manual)

    return null
}

fun Context.stopClashService() {
    // Clear intent before the stop broadcast so the recovery
    // watchdog does not treat this as an unexpected stop.
    StatusProvider.vpnIntended = false
    DiagLog.log("recovery", "manual stop requested, intent cleared")
    VpnRecovery.onManualStop(this)
    sendBroadcastSelf(Intent(Intents.ACTION_CLASH_REQUEST_STOP))
}
