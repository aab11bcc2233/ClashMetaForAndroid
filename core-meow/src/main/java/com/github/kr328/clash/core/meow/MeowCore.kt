package com.github.kr328.clash.core.meow

import android.content.Context
import android.util.Base64
import com.github.kr328.clash.common.log.DiagLog
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.api.Capability
import com.github.kr328.clash.core.api.CoreEvents
import com.github.kr328.clash.core.api.ProxyCore
import com.github.kr328.clash.core.model.*
import io.github.madeye.meow.core.MeowCore as NativeMeow
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.json.*
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.Date

/** protect(fd) bridge the Rust SocketProtector calls reflectively. */
class ProtectBridge {
    @Volatile var markSocket: ((Int) -> Boolean)? = null
    fun protect(fd: Int): Boolean = markSocket?.invoke(fd) ?: false
}

/**
 * meow-rs adapter: FFI (meow-android glue) for lifecycle + TUN,
 * in-process external-controller HTTP for groups/providers/delay/logs.
 *
 * Override handling (user-named requirements):
 * - log-level: merged into the config at load AND live-applied via
 *   nativeSetLogLevel (reloadable tracing filter) + PATCH /configs,
 *   so Override Log Level changes Logcat immediately.
 * - LAN share: allow-lan/mixed-port/bind-address/authentication drive
 *   a real MixedListener through nativeSetMixedListener; the Running
 *   card reads the same effective values from queryConfiguration.
 * Other override fields merge over the profile YAML in Rust before
 * stripping (dns/sniffer/hosts included), so a shell reload applies
 * them; mode/tcp-concurrent/find-process-mode also PATCH live.
 */
class MeowCore(
    private val home: File,
    private val sdkInt: Int,
    private val context: Context?,
) : ProxyCore {
    override val name: String = "meow"
    override fun capabilities(): Set<Capability> = setOf(
        Capability.FakeIpFilterRuleMode, Capability.LanAcl,
        Capability.ExternalController, Capability.PerProcessUid,
        Capability.TrustTunnel,
        // No AgeSubscription, no Mitm/SmartGroup, no MemoryStats
        // (shell PSS fallback covers the Running card).
    )

    override fun coreVersion(): String =
        runCatching { "meow-rs ${NativeMeow.nativeVersion()}" }.getOrDefault(name)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val api = MeowApi()
    private val meowHome = File(home, "meow")
    private val protectBridge = ProtectBridge()

    @Volatile private var loadedYaml: String? = null
    @Volatile private var groupOrder: List<String> = emptyList()
    @Volatile private var effective: JsonObject? = null
    @Volatile private var apiAddr: String = "127.0.0.1:9090"
    @Volatile private var tunRunning = false
    @Volatile private var systemProxyWanted = false
    @Volatile private var listenerBound = false

    private fun unsupported(feature: String) = CoreEvents.reportUnsupported(name, feature)
    private fun <T> unsupported(feature: String, fallback: T): T {
        unsupported(feature); return fallback
    }

    // ---- lifecycle -------------------------------------------------

    override fun load(path: File): CompletableDeferred<Unit> = scope.async {
        val configFile = if (path.isDirectory) File(path, "config.yaml") else path
        val yaml = configFile.readText()
        val merged = mergedOverride()
        NativeMeow.nativeSetOverrideYaml(buildOverrideYaml(merged))
        val eff = Json.parseToJsonElement(NativeMeow.nativeEffectiveInbound(yaml)).jsonObject
        effective = eff
        loadedYaml = yaml
        groupOrder = parseGroupOrder(yaml)
        val controller = eff["externalController"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val desiredAddr = normalizeController(controller)
        if (!NativeMeow.nativeIsRunning()) {
            startEngine(yaml, desiredAddr, merged)
        } else {
            if (desiredAddr != apiAddr && !tunRunning) {
                // External-controller is a startup snapshot in meow-rs;
                // restart the engine to move it (TUN not up yet).
                NativeMeow.nativeStopEngine()
                startEngine(yaml, desiredAddr, merged)
            } else {
                if (desiredAddr != apiAddr) unsupported("external-controller (live change)")
                reloadViaPut(yaml)
            }
        }
        applyMixedListener()
        applyLivePatch(merged)
        DiagLog.log("meow", "profile loaded: ${configFile.absolutePath}")
        Unit
    }.asCompletable()

    private fun startEngine(yaml: String, addr: String, merged: ConfigurationOverride?) {
        meowHome.mkdirs()
        seedGeo()
        File(meowHome, "config.yaml").writeText(yaml)
        NativeMeow.nativeSetHomeDir(meowHome.absolutePath)
        // No minted secret: meow-android minted a random one, which
        // made the web dashboard unusable (nobody knew the secret).
        // Like mihomo/Concord, the secret is the override/profile
        // `secret:` (merged in Rust) or none. Default bind is
        // loopback; a non-loopback controller without a secret is
        // LAN-open, so log that loudly.
        val secret = merged?.secret?.takeIf { it.isNotEmpty() } ?: ""
        val hasSecret = secret.isNotEmpty() ||
            effective?.get("hasSecret")?.jsonPrimitive?.booleanOrNull == true
        if (!addr.startsWith("127.") && !addr.startsWith("[::1]") && !hasSecret) {
            DiagLog.log("meow", "WARNING external-controller $addr has no secret; dashboard/API open to LAN")
        }
        apiAddr = addr
        val rc = NativeMeow.nativeStartEngine(addr, secret, "", false, false)
        check(rc == 0) { "meow engine start failed: ${NativeMeow.nativeGetLastError()}" }
        api.baseUrl = "http://127.0.0.1:${addr.substringAfterLast(':')}"
        api.secret = NativeMeow.nativeApiSecret().orEmpty()
        DiagLog.log("meow", "engine started api=$addr dashboard=http://$addr/ui/ secret=${if (hasSecret) "set" else "none"}")
    }

    private fun reloadViaPut(yaml: String) {
        val stripped = NativeMeow.nativeStrippedConfig(yaml)
        check(stripped.isNotEmpty()) {
            "strip config failed: ${NativeMeow.nativeGetLastError()}"
        }
        val payload = Base64.encodeToString(stripped.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        api.request(
            "/configs?force=true", "PUT",
            buildJsonObject { put("payload", payload) }.toString(),
        )
        // PUT swaps the tunnel resolver slot; tun2socks reads a static.
        NativeMeow.nativeSyncDnsResolver()
        api.secret = NativeMeow.nativeApiSecret().orEmpty()
        DiagLog.log("meow", "profile reloaded via PUT /configs")
    }

    private fun seedGeo() {
        // Geo-less build: seed Country.mmdb from a leftover mihomo geo
        // file when present; otherwise meow-config fetches on demand
        // via geox-url when a geo rule actually needs it.
        val target = File(meowHome, "Country.mmdb")
        if (target.exists() && target.length() > 0) return
        val legacy = File(home, "geoip.metadb")
        if (legacy.exists() && legacy.length() > 0) {
            runCatching { legacy.copyTo(target, overwrite = false) }
        }
    }

    private fun normalizeController(raw: String): String {
        val value = raw.trim()
        if (value.isEmpty()) return "127.0.0.1:9090"
        return when {
            value.startsWith(":") -> "0.0.0.0$value"
            value.contains(":") -> value
            else -> "127.0.0.1:$value"
        }
    }

    override fun reset() {
        runCatching { NativeMeow.nativeStopEngine() }
        tunRunning = false
        listenerBound = false
        DiagLog.log("meow", "engine reset")
    }

    override fun forceGc() { /* mimalloc returns pages; nothing to force */ }

    override fun suspendCore(suspended: Boolean) {
        // No engine stop/start on screen-off: keeping the engine up is
        // smoother than Concord's stop, and TUN stays owned by shell.
        DiagLog.log("meow", "suspendCore($suspended) no-op")
    }

    override fun startTun(
        fd: Int, stack: String, gateway: String, portal: String, dns: String,
        markSocket: (Int) -> Boolean,
        querySocketUid: (protocol: Int, source: InetSocketAddress, target: InetSocketAddress) -> Int,
    ) {
        // stack/portal/gateway/dns: meow tun2socks uses its lwIP stack
        // and in-process DNS intercept; CMFA's values are inert here
        // (same as Concord). querySocketUid is superseded by owner.rs
        // reading ConnectivityManager through the Context.
        protectBridge.markSocket = markSocket
        val ctx = context ?: throw IllegalStateException("meow core has no Context")
        val rc = NativeMeow.nativeStartTun2Socks(protectBridge, ctx, fd, 1053)
        check(rc == 0) { "tun2socks start failed: ${NativeMeow.nativeGetLastError()}" }
        tunRunning = true
        DiagLog.log("meow", "tun.start ok fd=$fd")
    }

    override fun stopTun() {
        // tun2socks stops with the engine (stop_engine); there is no
        // separate stop that keeps the fd. Shell closes the VPN after
        // this, and reset()/load() cycles the engine. Mark not running
        // so a later external-controller change may restart.
        tunRunning = false
        protectBridge.markSocket = null
        DiagLog.log("meow", "stopTun")
    }

    // ---- system proxy / LAN share ----------------------------------

    override fun startHttp(listenAt: String): String? {
        // System proxy wants a loopback HTTP/SOCKS mixed listener.
        // The mixed listener is shared with LAN share: when allow-lan
        // binds 0.0.0.0, loopback reaches the same socket.
        systemProxyWanted = true
        if (!NativeMeow.nativeIsRunning()) return null
        return if (applyMixedListener()) "127.0.0.1:${effectiveMixedPort()}" else null
    }

    override fun stopHttp() {
        systemProxyWanted = false
        applyMixedListener()
    }

    private fun effectiveMixedPort(): Int {
        val port = effective?.get("mixedPort")?.jsonPrimitive?.intOrNull ?: 0
        return if (port in 1..65535) port else 7890
    }

    /** Returns true when the mixed listener is bound. */
    private fun applyMixedListener(): Boolean {
        if (!NativeMeow.nativeIsRunning()) {
            listenerBound = false
            return false
        }
        val eff = effective
        val allowLan = eff?.get("allowLan")?.jsonPrimitive?.booleanOrNull ?: false
        val bindRaw = eff?.get("bindAddress")?.jsonPrimitive?.contentOrNull.orEmpty()
        val auth = eff?.get("authentication")?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        val enabled = allowLan || systemProxyWanted
        val bind = when {
            !allowLan -> "127.0.0.1"
            bindRaw.isEmpty() || bindRaw == "*" -> "0.0.0.0"
            else -> bindRaw
        }
        val rc = NativeMeow.nativeSetMixedListener(
            enabled, bind, effectiveMixedPort(), auth.joinToString("\n"),
        )
        listenerBound = enabled && rc == 0
        if (rc != 0) {
            DiagLog.log("meow", "mixed listener failed: ${NativeMeow.nativeGetLastError()}")
            unsupported("mixed-port listener (bind failed)")
        } else if (enabled) {
            DiagLog.log("meow", "mixed listener on $bind:${effectiveMixedPort()} lan=$allowLan")
        }
        return listenerBound
    }

    override fun queryConfiguration(): UiConfiguration {
        val eff = effective ?: return UiConfiguration()
        fun port(key: String) = eff[key]?.jsonPrimitive?.intOrNull ?: 0
        val allowLan = eff["allowLan"]?.jsonPrimitive?.booleanOrNull ?: false
        return UiConfiguration(
            mixedPort = if (listenerBound) effectiveMixedPort() else port("mixedPort"),
            socksPort = port("socksPort"),
            httpPort = port("httpPort"),
            // Only claim LAN sharing when the socket is actually bound
            // on a non-loopback address; the card shows IP:port then.
            allowLan = allowLan && listenerBound,
            hasAuthentication = eff["authentication"]?.jsonArray?.isNotEmpty() == true,
        )
    }

    // ---- groups / delay --------------------------------------------

    private fun proxiesJson(): JsonObject =
        api.getJson("/proxies").jsonObject["proxies"]?.jsonObject ?: JsonObject(emptyMap())

    override fun queryTunnelState(): TunnelState {
        val mode = runCatching {
            api.getJson("/configs").jsonObject["mode"]?.jsonPrimitive?.contentOrNull
        }.getOrNull() ?: effective?.get("mode")?.jsonPrimitive?.contentOrNull ?: "rule"
        return TunnelState(
            when (mode.lowercase()) {
                "global" -> TunnelState.Mode.Global
                "direct" -> TunnelState.Mode.Direct
                else -> TunnelState.Mode.Rule
            },
        )
    }

    override fun queryGroupNames(excludeNotSelectable: Boolean): List<String> =
        runCatching {
            val mode = queryTunnelState().mode
            if (mode == TunnelState.Mode.Direct) return emptyList()
            val proxies = proxiesJson()
            val groups = proxies.filterValues {
                it.jsonObject["all"] != null
            }
            val ordered = groupOrder.filter { it in groups } +
                groups.keys.filter { it !in groupOrder }
            ordered.filter { name ->
                val info = groups[name]!!.jsonObject
                if (name == "GLOBAL" && mode != TunnelState.Mode.Global) return@filter false
                if (info["hidden"]?.jsonPrimitive?.booleanOrNull == true) return@filter false
                if (excludeNotSelectable &&
                    info["type"]?.jsonPrimitive?.contentOrNull != "Selector"
                ) return@filter false
                true
            }
        }.getOrElse { emptyList() }

    override fun queryGroup(name: String, sort: ProxySort): ProxyGroup =
        runCatching {
            val proxies = proxiesJson()
            val info = proxies[name]?.jsonObject
                ?: return ProxyGroup("Unknown", emptyList(), "")
            val members = info["all"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            var list = members.map { member ->
                val m = proxies[member]?.jsonObject
                Proxy(
                    name = member,
                    title = member.trim(),
                    subtitle = m?.get("type")?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                    type = m?.get("type")?.jsonPrimitive?.contentOrNull.orEmpty(),
                    delay = m?.get("delay")?.jsonPrimitive?.intOrNull ?: 0,
                    isGroup = m?.get("all") != null,
                )
            }
            list = when (sort) {
                ProxySort.Title -> list.sortedBy { it.title }
                ProxySort.Delay -> list.sortedBy { if (it.delay == 0) Int.MAX_VALUE else it.delay }
                ProxySort.Default -> list
            }
            ProxyGroup(
                type = info["type"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                proxies = list,
                now = info["now"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }.getOrElse { ProxyGroup("Unknown", emptyList(), "") }

    override fun patchSelector(selector: String, name: String): Boolean = runCatching {
        api.request(
            "/proxies/${MeowApi.encode(selector)}", "PUT",
            buildJsonObject { put("name", name) }.toString(),
        )
        true
    }.getOrDefault(false)

    override fun healthCheck(name: String): CompletableDeferred<Unit> = scope.async {
        val info = runCatching {
            api.getJson("/group/${MeowApi.encode(name)}").jsonObject
        }.getOrNull()
        val url = info?.get("testUrl")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotEmpty() } ?: "http://www.gstatic.com/generate_204"
        // Group delay endpoint probes every member and records delays.
        runCatching {
            api.request(
                "/group/${MeowApi.encode(name)}/delay" +
                    "?url=${MeowApi.encode(url)}&timeout=5000",
            )
        }.onFailure { DiagLog.log("meow", "healthCheck $name failed", it) }
        Unit
    }.asCompletable()

    override fun healthCheckAll() {
        scope.launch {
            queryGroupNames(false).forEach { runCatching { healthCheck(it).await() } }
        }
    }

    // ---- traffic ----------------------------------------------------

    @Volatile private var lastUp = 0L
    @Volatile private var lastDown = 0L
    @Volatile private var lastTrafficAt = 0L

    override fun queryTrafficNow(): Traffic {
        val up = runCatching { NativeMeow.nativeGetUploadTraffic() }.getOrDefault(0)
        val down = runCatching { NativeMeow.nativeGetDownloadTraffic() }.getOrDefault(0)
        val now = System.currentTimeMillis()
        val dt = (now - lastTrafficAt).coerceAtLeast(1)
        val upRate = if (lastTrafficAt == 0L) 0 else (up - lastUp).coerceAtLeast(0) * 1000 / dt
        val downRate = if (lastTrafficAt == 0L) 0 else (down - lastDown).coerceAtLeast(0) * 1000 / dt
        lastUp = up; lastDown = down; lastTrafficAt = now
        return packTraffic(upRate, downRate)
    }

    override fun queryTrafficTotal(): Traffic = packTraffic(
        runCatching { NativeMeow.nativeGetUploadTraffic() }.getOrDefault(0),
        runCatching { NativeMeow.nativeGetDownloadTraffic() }.getOrDefault(0),
    )

    // ---- logs --------------------------------------------------------

    @Volatile private var logJob: Job? = null
    @Volatile private var logConn: HttpURLConnection? = null

    override fun subscribeLogcat(): ReceiveChannel<LogMessage> {
        val channel = Channel<LogMessage>(32)
        logJob?.cancel()
        runCatching { logConn?.disconnect() }
        logJob = scope.launch {
            // level=debug: filtering is the core's job (profile/override
            // log-level via the reloadable broadcast filter), matching
            // upstream CMFA. Reconnect while the channel is open so an
            // engine restart does not silently end Logcat.
            while (isActive) {
                try {
                    val (conn, reader) = api.openStream("/logs?level=debug")
                    logConn = conn
                    reader.useLines { lines ->
                        for (line in lines) {
                            if (!isActive) break
                            parseLogLine(line)?.let { channel.trySend(it) }
                        }
                    }
                } catch (e: Exception) {
                    if (!isActive) break
                    delay(1000)
                }
            }
        }
        channel.invokeOnClose {
            logJob?.cancel()
            runCatching { logConn?.disconnect() }
        }
        return channel
    }

    private fun parseLogLine(line: String): LogMessage? = runCatching {
        val obj = Json.parseToJsonElement(line).jsonObject
        val level = when (obj["type"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
            "debug" -> LogMessage.Level.Debug
            "info" -> LogMessage.Level.Info
            "warning", "warn" -> LogMessage.Level.Warning
            "error" -> LogMessage.Level.Error
            "silent" -> LogMessage.Level.Silent
            else -> LogMessage.Level.Unknown
        }
        val time = obj["time"]?.jsonPrimitive?.contentOrNull
            ?.let { parseRfc3339(it) } ?: Date()
        LogMessage(level, obj["payload"]?.jsonPrimitive?.contentOrNull.orEmpty(), time)
    }.getOrNull()

    // ---- providers ---------------------------------------------------

    override fun queryProviders(): List<Provider> = runCatching {
        val out = mutableListOf<Provider>()
        fun addAll(path: String, type: Provider.Type) {
            val providers = api.getJson(path).jsonObject["providers"]?.jsonObject ?: return
            for ((name, value) in providers) {
                val info = value.jsonObject
                val vehicle = when (info["vehicleType"]?.jsonPrimitive?.contentOrNull) {
                    "File" -> Provider.VehicleType.File
                    "Inline" -> Provider.VehicleType.Inline
                    "Compatible" -> Provider.VehicleType.Compatible
                    else -> Provider.VehicleType.HTTP
                }
                val updatedAt = info["updatedAt"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { parseRfc3339(it)?.time }
                    ?: providerCacheMtime(name)
                out += Provider(name, type, vehicle, updatedAt)
            }
        }
        addAll("/providers/proxies", Provider.Type.Proxy)
        addAll("/providers/rules", Provider.Type.Rule)
        out.sorted()
    }.getOrElse { emptyList() }

    private fun providerCacheMtime(name: String): Long {
        // meowHome holds provider caches; never fabricate epoch.
        val candidates = listOf(
            File(meowHome, "ruleset/$name.mrs"),
            File(meowHome, "ruleset/$name.yaml"),
            File(meowHome, "$name.yaml"),
        )
        return candidates.firstOrNull { it.exists() }?.lastModified() ?: 0L
    }

    override fun updateProvider(type: Provider.Type, name: String): CompletableDeferred<Unit> =
        scope.async {
            val path = when (type) {
                Provider.Type.Proxy -> "/providers/proxies/${MeowApi.encode(name)}"
                Provider.Type.Rule -> "/providers/rules/${MeowApi.encode(name)}"
            }
            api.request(path, "PUT")
            Unit
        }.asCompletable()

    // ---- fetch / validate ---------------------------------------------

    override fun fetchAndValid(
        path: File, url: String, force: Boolean,
        reportStatus: (FetchStatus) -> Unit,
    ): CompletableDeferred<Unit> = scope.async {
        val configFile = File(path, "config.yaml")
        if (force || !configFile.exists()) {
            reportStatus(
                FetchStatus(
                    FetchStatus.Action.FetchConfiguration,
                    listOf(runCatching { URL(url).host }.getOrDefault(url)), -1, -1,
                ),
            )
            downloadProfile(url, configFile, reportStatus)
        }
        reportStatus(FetchStatus(FetchStatus.Action.Verifying, emptyList(), -1, -1))
        meowHome.mkdirs()
        NativeMeow.nativeSetHomeDir(meowHome.absolutePath)
        NativeMeow.nativeSetOverrideYaml(buildOverrideYaml(mergedOverride()))
        val rc = NativeMeow.nativeValidateConfig(configFile.readText())
        check(rc == 0) { NativeMeow.nativeGetLastError() }
        Unit
    }.asCompletable()

    private fun downloadProfile(url: String, target: File, reportStatus: (FetchStatus) -> Unit) {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        connection.setRequestProperty("User-Agent", "ClashMetaForAndroid/meow")
        try {
            check(connection.responseCode in 200..299) {
                "download failed: HTTP ${connection.responseCode}"
            }
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "config.yaml.tmp")
            connection.inputStream.use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            check(tmp.renameTo(target)) { "cannot move downloaded profile into place" }
            reportSubscriptionInfo(connection, reportStatus)
        } finally {
            connection.disconnect()
        }
    }

    private fun reportSubscriptionInfo(
        connection: HttpURLConnection, reportStatus: (FetchStatus) -> Unit,
    ) {
        val userinfo = connection.getHeaderField("subscription-userinfo")
        val interval = connection.getHeaderField("profile-update-interval")
            ?.toLongOrNull()?.takeIf { it > 0 }
        if (userinfo == null && interval == null) return
        val fields = userinfo.orEmpty().split(';').mapNotNull {
            val parts = it.trim().split('=', limit = 2)
            if (parts.size == 2) parts[0].trim() to parts[1].trim().toLongOrNull() else null
        }.toMap()
        reportStatus(
            FetchStatus(
                FetchStatus.Action.SubscriptionInfo, emptyList(), -1, -1,
                subUpload = fields["upload"],
                subDownload = fields["download"],
                subTotal = fields["total"],
                subExpire = fields["expire"]?.times(1000),
                subUpdateInterval = interval?.let { maxOf(it * 3600_000, 15 * 60_000L) },
            ),
        )
    }

    // ---- override dual slots ------------------------------------------

    private val overrides = mutableMapOf<Clash.OverrideSlot, ConfigurationOverride>()

    override fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride =
        synchronized(overrides) { overrides[slot] ?: ConfigurationOverride() }

    override fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride) {
        synchronized(overrides) { overrides[slot] = configuration }
        scope.launch { applyOverrideLive() }
    }

    override fun clearOverride(slot: Clash.OverrideSlot) {
        synchronized(overrides) { overrides.remove(slot) }
        scope.launch { applyOverrideLive() }
    }

    private fun mergedOverride(): ConfigurationOverride? {
        val persist = synchronized(overrides) { overrides[Clash.OverrideSlot.Persist] }
        val session = synchronized(overrides) { overrides[Clash.OverrideSlot.Session] }
        if (persist == null) return session
        if (session == null) return persist
        // Session wins per-field, mirroring the Go dual-slot semantics.
        // Nested dns/sniffer/hosts: session block wins when it carries
        // any set field, else persist's (field-level merge happens in
        // Rust against the profile, not between slots).
        return ConfigurationOverride(
            httpPort = session.httpPort ?: persist.httpPort,
            socksPort = session.socksPort ?: persist.socksPort,
            redirectPort = session.redirectPort ?: persist.redirectPort,
            tproxyPort = session.tproxyPort ?: persist.tproxyPort,
            mixedPort = session.mixedPort ?: persist.mixedPort,
            authentication = session.authentication ?: persist.authentication,
            allowLan = session.allowLan ?: persist.allowLan,
            bindAddress = session.bindAddress ?: persist.bindAddress,
            mode = session.mode ?: persist.mode,
            logLevel = session.logLevel ?: persist.logLevel,
            ipv6 = session.ipv6 ?: persist.ipv6,
            externalController = session.externalController ?: persist.externalController,
            externalControllerTLS = session.externalControllerTLS ?: persist.externalControllerTLS,
            externalControllerCors = session.externalControllerCors,
            secret = session.secret ?: persist.secret,
            hosts = session.hosts ?: persist.hosts,
            unifiedDelay = session.unifiedDelay ?: persist.unifiedDelay,
            geodataMode = session.geodataMode ?: persist.geodataMode,
            tcpConcurrent = session.tcpConcurrent ?: persist.tcpConcurrent,
            findProcessMode = session.findProcessMode ?: persist.findProcessMode,
            dns = if (dnsHasFields(session.dns)) session.dns else persist.dns,
            app = session.app,
            sniffer = if (snifferHasFields(session.sniffer)) session.sniffer else persist.sniffer,
            geoxurl = session.geoxurl,
        )
    }

    private fun dnsHasFields(d: ConfigurationOverride.Dns): Boolean =
        d.enable != null || d.nameServer != null || d.fallback != null ||
            d.defaultServer != null || d.fakeIpFilter != null ||
            d.fakeIPFilterMode != null || d.enhancedMode != null ||
            d.nameserverPolicy != null || d.listen != null || d.ipv6 != null ||
            d.useHosts != null || d.preferH3 != null

    private fun snifferHasFields(s: ConfigurationOverride.Sniffer): Boolean =
        s.enable != null || s.forceDomain != null || s.skipDomain != null ||
            s.forceDnsMapping != null || s.parsePureIp != null ||
            s.overrideDestination != null

    /**
     * Live application without waiting for the shell reload:
     * log-level (FFI filter + PATCH), mode/tcp-concurrent/
     * find-process-mode (PATCH), LAN listener parameters (FFI).
     * Everything else lands on the reload the shell broadcasts after
     * patchOverride (load merges the override YAML in Rust).
     */
    private fun applyOverrideLive() {
        val merged = mergedOverride()
        NativeMeow.nativeSetOverrideYaml(buildOverrideYaml(merged))
        loadedYaml?.let { yaml ->
            effective = runCatching {
                Json.parseToJsonElement(NativeMeow.nativeEffectiveInbound(yaml)).jsonObject
            }.getOrNull() ?: effective
        }
        applyLivePatch(merged)
        applyMixedListener()
        if (merged?.externalControllerTLS != null) unsupported("external-controller-tls")
        if (merged?.geodataMode != null) unsupported("geodata-mode")
        if (merged?.app?.appendSystemDns != null) unsupported("append-system-dns")
    }

    private fun applyLivePatch(merged: ConfigurationOverride?) {
        merged?.logLevel?.let { level ->
            val wire = level.name.lowercase()
            // FFI first: reloads the tracing broadcast filter so
            // Logcat follows even before/without the API PATCH.
            NativeMeow.nativeSetLogLevel(wire)
            DiagLog.log("meow", "override log-level -> $wire")
        }
        if (!NativeMeow.nativeIsRunning()) return
        val patch = buildJsonObject {
            merged?.mode?.let { put("mode", it.name.lowercase()) }
            merged?.logLevel?.let { put("log-level", it.name.lowercase()) }
            merged?.tcpConcurrent?.let { put("tcp-concurrent", it) }
            merged?.findProcessMode?.let { put("find-process-mode", it.name.lowercase()) }
            // unified-delay: no PATCH field; PUT commit applies it.
        }
        if (patch.isNotEmpty()) {
            runCatching { api.request("/configs", "PATCH", patch.toString()) }
                .onFailure { DiagLog.log("meow", "PATCH /configs failed", it) }
        }
    }

    /** Override as YAML for the Rust merge (profile untouched). */
    private fun buildOverrideYaml(o: ConfigurationOverride?): String {
        if (o == null) return ""
        val sb = StringBuilder()
        fun scalar(key: String, value: Any?) {
            if (value != null) sb.appendLine("$key: ${yamlScalar(value)}")
        }
        fun stringList(key: String, values: List<String>?, indent: String = "") {
            if (values == null) return
            sb.appendLine("$indent$key:")
            values.forEach { sb.appendLine("$indent  - ${yamlScalar(it)}") }
        }
        scalar("port", o.httpPort)
        scalar("socks-port", o.socksPort)
        scalar("redir-port", o.redirectPort)
        scalar("tproxy-port", o.tproxyPort)
        scalar("mixed-port", o.mixedPort)
        stringList("authentication", o.authentication)
        scalar("allow-lan", o.allowLan)
        scalar("bind-address", o.bindAddress)
        scalar("mode", o.mode?.name?.lowercase())
        scalar("log-level", o.logLevel?.name?.lowercase())
        scalar("ipv6", o.ipv6)
        scalar("external-controller", o.externalController)
        scalar("secret", o.secret)
        scalar("unified-delay", o.unifiedDelay)
        scalar("tcp-concurrent", o.tcpConcurrent)
        scalar("find-process-mode", o.findProcessMode?.name?.lowercase())
        o.hosts?.let { hosts ->
            sb.appendLine("hosts:")
            hosts.forEach { (k, v) -> sb.appendLine("  ${yamlScalar(k)}: ${yamlScalar(v)}") }
        }
        if (dnsHasFields(o.dns)) {
            sb.appendLine("dns:")
            val d = o.dns
            fun dscalar(key: String, value: Any?) {
                if (value != null) sb.appendLine("  $key: ${yamlScalar(value)}")
            }
            dscalar("enable", d.enable)
            dscalar("prefer-h3", d.preferH3)
            dscalar("listen", d.listen)
            dscalar("ipv6", d.ipv6)
            dscalar("use-hosts", d.useHosts)
            dscalar(
                "enhanced-mode", when (d.enhancedMode) {
                    ConfigurationOverride.DnsEnhancedMode.FakeIp -> "fake-ip"
                    ConfigurationOverride.DnsEnhancedMode.Mapping -> "redir-host"
                    ConfigurationOverride.DnsEnhancedMode.None -> "normal"
                    null -> null
                },
            )
            stringList("nameserver", d.nameServer, "  ")
            stringList("fallback", d.fallback, "  ")
            stringList("default-nameserver", d.defaultServer, "  ")
            stringList("fake-ip-filter", d.fakeIpFilter, "  ")
            dscalar("fake-ip-filter-mode", d.fakeIPFilterMode?.name?.lowercase())
            d.nameserverPolicy?.let { policy ->
                sb.appendLine("  nameserver-policy:")
                policy.forEach { (k, v) ->
                    sb.appendLine("    ${yamlScalar(k)}: ${yamlScalar(v)}")
                }
            }
        }
        if (snifferHasFields(o.sniffer)) {
            sb.appendLine("sniffer:")
            val s = o.sniffer
            fun sscalar(key: String, value: Any?) {
                if (value != null) sb.appendLine("  $key: ${yamlScalar(value)}")
            }
            sscalar("enable", s.enable)
            sscalar("force-dns-mapping", s.forceDnsMapping)
            sscalar("parse-pure-ip", s.parsePureIp)
            sscalar("override-destination", s.overrideDestination)
            stringList("force-domain", s.forceDomain, "  ")
            stringList("skip-domain", s.skipDomain, "  ")
            stringList("skip-src-address", s.skipSrcAddress, "  ")
            stringList("skip-dst-address", s.skipDstAddress, "  ")
        }
        val geo = o.geoxurl
        if (geo.geoip != null || geo.mmdb != null || geo.geosite != null) {
            sb.appendLine("geox-url:")
            geo.geoip?.let { sb.appendLine("  geoip: ${yamlScalar(it)}") }
            geo.mmdb?.let { sb.appendLine("  mmdb: ${yamlScalar(it)}") }
            geo.geosite?.let { sb.appendLine("  geosite: ${yamlScalar(it)}") }
        }
        return sb.toString()
    }

    private fun yamlScalar(value: Any): String = when (value) {
        is Boolean, is Number -> value.toString()
        else -> "'" + value.toString().replace("'", "''") + "'"
    }

    // ---- misc ----------------------------------------------------------

    override fun notifyDnsChanged(dns: List<String>) {
        // meow-rs `system` nameservers resolve to no servers on
        // Android; profile DNS stands. Known gap, same as meow-android.
        DiagLog.log("meow", "notifyDnsChanged ignored (${dns.size} servers)")
    }

    override fun notifyTimeZoneChanged(name: String, offset: Int) { /* no-op */ }

    override fun notifyInstalledAppsChanged(uids: List<Pair<Int, String>>) {
        // owner.rs resolves uid->package itself via PackageManager.
    }

    // age-secret-key: unsupported by meow-rs (and Concord). No-op + toast.
    override fun setAgeSecretKey(key: String?) {
        if (!key.isNullOrBlank()) unsupported("age-secret-key")
    }
    override fun genX25519KeyPair(): AgeKeyPair =
        unsupported("age key generation", AgeKeyPair("", ""))
    override fun genHybridKeyPair(): AgeKeyPair =
        unsupported("age key generation", AgeKeyPair("", ""))
    override fun veritySecretKeys(vararg secretKeys: String): Boolean =
        unsupported("age-secret-key", false)
    override fun toPublicKeys(vararg secretKeys: String): List<String> =
        unsupported("age-secret-key", emptyList())
    override fun verityPublicKeys(vararg publicKeys: String): Boolean =
        unsupported("age-secret-key", false)

    private fun parseGroupOrder(yaml: String): List<String> {
        // /proxies is a HashMap; profile order is the display order.
        val names = mutableListOf<String>()
        var inGroups = false
        for (line in yaml.lineSequence()) {
            when {
                line.startsWith("proxy-groups:") -> inGroups = true
                inGroups && line.isNotEmpty() && !line[0].isWhitespace() &&
                    !line.startsWith("-") -> inGroups = false
                inGroups -> {
                    val match = Regex("""name:\s*([^,}]+)""").find(line)
                    if (match != null) {
                        names += match.groupValues[1].trim()
                            .removeSurrounding("'").removeSurrounding("\"")
                    }
                }
            }
        }
        return names
    }
}

private fun packTraffic(up: Long, down: Long): Traffic =
    (downScaleTraffic(up) shl 32) or downScaleTraffic(down)

private fun downScaleTraffic(value: Long): Long = when {
    value > 1042L * 1024 * 1024 ->
        ((value * 100 / 1024 / 1024 / 1024) and 0x3FFFFFFF) or (3L shl 30)
    value > 1024L * 1024 ->
        ((value * 100 / 1024 / 1024) and 0x3FFFFFFF) or (2L shl 30)
    value > 1024L ->
        ((value * 100 / 1024) and 0x3FFFFFFF) or (1L shl 30)
    else -> value and 0x3FFFFFFF
}

private fun Deferred<Unit>.asCompletable(): CompletableDeferred<Unit> =
    CompletableDeferred<Unit>().also { target ->
        invokeOnCompletion { error ->
            if (error != null) target.completeExceptionally(error) else target.complete(Unit)
        }
    }

/** RFC3339 ("2026-12-23T06:00:00Z" / with offset) without java.time (API 26+). */
private fun parseRfc3339(value: String): Date? {
    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
    )
    for (pattern in patterns) {
        val format = SimpleDateFormat(pattern, Locale.US)
        if (pattern.endsWith("'Z'")) format.timeZone = TimeZone.getTimeZone("UTC")
        runCatching { return format.parse(value) }
    }
    return null
}
