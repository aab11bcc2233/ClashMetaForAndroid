package com.github.kr328.clash.core.api

import com.github.kr328.clash.common.log.CoreMemory
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.ReceiveChannel
import java.io.File
import java.net.InetSocketAddress

/**
 * Kernel abstraction. Signatures mirror the former Clash object one-to-one and
 * use only shell-side model types, so adapters (mihomo/Go, Concord, later
 * meow-rs) can be swapped without touching app/service callers.
 */
interface ProxyCore {
    val name: String
    fun capabilities(): Set<Capability>

    /** Kernel version string for the About page; must not load native code
     *  of a kernel that is not packaged in this build. */
    fun coreVersion(): String = name

    fun reset()
    fun forceGc()
    fun suspendCore(suspended: Boolean)
    /**
     * Kernel memory breakdown, or null when the kernel cannot report
     * one (no [Capability.MemoryStats], or no live session). Process
     * RSS is shell-side and does not go through here. [release] asks
     * the kernel to hand back reclaimable memory first (trim
     * pressure); kernels without such a knob ignore it.
     */
    fun queryMemory(release: Boolean = false): CoreMemory? = null
    fun queryTunnelState(): TunnelState
    fun queryTrafficNow(): Traffic
    fun queryTrafficTotal(): Traffic
    fun notifyDnsChanged(dns: List<String>)
    fun notifyTimeZoneChanged(name: String, offset: Int)
    fun notifyInstalledAppsChanged(uids: List<Pair<Int, String>>)
    fun startTun(
        fd: Int, stack: String, gateway: String, portal: String, dns: String,
        markSocket: (Int) -> Boolean,
        querySocketUid: (protocol: Int, source: InetSocketAddress, target: InetSocketAddress) -> Int
    )
    fun stopTun()
    fun startHttp(listenAt: String): String?
    fun stopHttp()
    fun queryGroupNames(excludeNotSelectable: Boolean): List<String>
    fun queryGroup(name: String, sort: ProxySort): ProxyGroup
    fun healthCheck(name: String): CompletableDeferred<Unit>
    fun healthCheckAll()
    fun patchSelector(selector: String, name: String): Boolean
    fun fetchAndValid(path: File, url: String, force: Boolean, reportStatus: (FetchStatus) -> Unit): CompletableDeferred<Unit>
    fun load(path: File): CompletableDeferred<Unit>
    fun queryProviders(): List<Provider>
    fun updateProvider(type: Provider.Type, name: String): CompletableDeferred<Unit>
    fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride
    fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride)
    fun clearOverride(slot: Clash.OverrideSlot)
    fun queryConfiguration(): UiConfiguration
    /**
     * Replace the MITM module set (Capability.Mitm kernels only).
     * Default is a no-op; unsupported kernels override to report via
     * CoreEvents. Must never throw into the UI.
     */
    fun setMitmModules(modules: List<MitmModule>) {}
    fun subscribeLogcat(): ReceiveChannel<LogMessage>
    fun setAgeSecretKey(key: String?)
    fun genX25519KeyPair(): AgeKeyPair
    fun genHybridKeyPair(): AgeKeyPair
    fun veritySecretKeys(vararg secretKeys: String): Boolean
    fun toPublicKeys(vararg secretKeys: String): List<String>
    fun verityPublicKeys(vararg publicKeys: String): Boolean
}

enum class Capability {
    FakeIpFilterRuleMode, Mitm, SmartGroup, TrustTunnel, LanAcl,
    OverrideSlots, PerProcessUid, AgeSubscription, ExternalController,
    MemoryStats
}

/**
 * Kept for adapters that prefer signalling internally; shell-facing
 * behaviour for unsupported features is safe defaults + [CoreEvents]
 * notice, never an exception reaching the UI.
 */
class UnsupportedCoreOperation(core: String, op: String, rpc: String?) :
    UnsupportedOperationException("$core does not support $op" + (rpc?.let { " (TODO: map to $it)" } ?: ""))
