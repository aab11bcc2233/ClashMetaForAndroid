package com.github.kr328.clash.core

import com.github.kr328.clash.common.log.CoreMemory
import com.github.kr328.clash.core.api.CoreEvents
import com.github.kr328.clash.core.api.PassthroughDialect
import com.github.kr328.clash.core.api.ProfileDialect
import com.github.kr328.clash.core.api.ProxyCore
import com.github.kr328.clash.core.model.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.ReceiveChannel
import java.io.File
import java.net.InetSocketAddress

/**
 * Forwarding shell kept for caller compatibility (app/service reference Clash).
 * Swap [core] to change kernels; default is the original mihomo adapter.
 */
object Clash {
    enum class OverrideSlot { Persist, Session }

    @Volatile
    var core: ProxyCore = MihomoCore()

    /** Dialect translation applied before load; swap with the kernel. */
    @Volatile
    var dialect: ProfileDialect = PassthroughDialect

    fun coreVersion(): String = core.coreVersion()
    fun reset() = core.reset()
    fun forceGc() = core.forceGc()
    fun suspendCore(suspended: Boolean) = core.suspendCore(suspended)
    fun queryMemory(release: Boolean = false): CoreMemory? = core.queryMemory(release)
    fun queryTunnelState(): TunnelState = core.queryTunnelState()
    fun queryTrafficNow(): Traffic = core.queryTrafficNow()
    fun queryTrafficTotal(): Traffic = core.queryTrafficTotal()
    fun notifyDnsChanged(dns: List<String>) = core.notifyDnsChanged(dns)
    fun notifyTimeZoneChanged(name: String, offset: Int) = core.notifyTimeZoneChanged(name, offset)
    fun notifyInstalledAppsChanged(uids: List<Pair<Int, String>>) = core.notifyInstalledAppsChanged(uids)
    fun startTun(fd: Int, stack: String, gateway: String, portal: String, dns: String,
        markSocket: (Int) -> Boolean,
        querySocketUid: (protocol: Int, source: InetSocketAddress, target: InetSocketAddress) -> Int
    ) = core.startTun(fd, stack, gateway, portal, dns, markSocket, querySocketUid)
    fun stopTun() = core.stopTun()
    fun startHttp(listenAt: String): String? = core.startHttp(listenAt)
    fun stopHttp() = core.stopHttp()
    fun queryGroupNames(excludeNotSelectable: Boolean): List<String> = core.queryGroupNames(excludeNotSelectable)
    fun queryGroup(name: String, sort: ProxySort): ProxyGroup = core.queryGroup(name, sort)
    fun healthCheck(name: String): CompletableDeferred<Unit> = core.healthCheck(name)
    fun healthCheckAll() = core.healthCheckAll()
    fun patchSelector(selector: String, name: String): Boolean = core.patchSelector(selector, name)
    fun fetchAndValid(path: File, url: String, force: Boolean, reportStatus: (FetchStatus) -> Unit): CompletableDeferred<Unit> =
        core.fetchAndValid(path, url, force, reportStatus)
    fun load(path: File): CompletableDeferred<Unit> {
        val translated = dialect.translate(path, core.name)
        translated.warnings.forEach { CoreEvents.reportUnsupported(core.name, it) }
        return core.load(translated.file)
    }
    fun queryProviders(): List<Provider> = core.queryProviders()
    fun updateProvider(type: Provider.Type, name: String): CompletableDeferred<Unit> = core.updateProvider(type, name)
    fun queryOverride(slot: OverrideSlot): ConfigurationOverride = core.queryOverride(slot)
    fun patchOverride(slot: OverrideSlot, configuration: ConfigurationOverride) = core.patchOverride(slot, configuration)
    fun clearOverride(slot: OverrideSlot) = core.clearOverride(slot)
    fun queryConfiguration(): UiConfiguration = core.queryConfiguration()
    fun setMitmModules(modules: List<MitmModule>) = core.setMitmModules(modules)
    fun subscribeLogcat(): ReceiveChannel<LogMessage> = core.subscribeLogcat()
    fun setAgeSecretKey(key: String?) = core.setAgeSecretKey(key)
    fun genX25519KeyPair(): AgeKeyPair = core.genX25519KeyPair()
    fun genHybridKeyPair(): AgeKeyPair = core.genHybridKeyPair()
    fun veritySecretKeys(vararg secretKeys: String): Boolean = core.veritySecretKeys(*secretKeys)
    fun toPublicKeys(vararg secretKeys: String): List<String> = core.toPublicKeys(*secretKeys)
    fun verityPublicKeys(vararg publicKeys: String): Boolean = core.verityPublicKeys(*publicKeys)
}
