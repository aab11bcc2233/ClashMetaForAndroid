package com.github.kr328.clash.core.concord

import com.github.kr328.clash.common.log.CoreMemory
import com.github.kr328.clash.common.log.DiagLog
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.api.Capability
import com.github.kr328.clash.core.api.CoreEvents
import com.github.kr328.clash.core.api.ProxyCore
import com.github.kr328.clash.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.InetSocketAddress
import java.util.Date

/**
 * Concord adapter (PoC). Mainline methods are wired to JSON-RPC
 * (schema/api.json). Everything not yet wired — including the age-key
 * profile flow (the kernel decrypts age-armored providers, X25519 and
 * PQ, but no RPC takes a key for a whole profile) — is a safe
 * no-op/default plus a
 * throttled CoreEvents notice (toast in the app layer); it must never
 * throw into the UI. Synchronous ProxyCore signatures block on RPC via
 * runBlocking, matching the old JNI call semantics.
 */
class ConcordCore(private val home: File, private val sdkInt: Int) : ProxyCore {
    override val name: String = "concord"
    override fun capabilities(): Set<Capability> = setOf(
        Capability.FakeIpFilterRuleMode, Capability.Mitm, Capability.SmartGroup,
        Capability.LanAcl, Capability.ExternalController, Capability.PerProcessUid,
        Capability.MemoryStats, Capability.AgeSubscription
        // AgeSubscription via the fork's global age key (key generation
        // still unsupported); override slots are shell-simulated +
        // config.patch, not native slots.
    )

    /**
     * core.stats summary view: rss + process breakdown. Under real
     * trim pressure ([release]) ask the core to hand memory back
     * first. No session yet -> null; consumers fall back to
     * shell-side process RSS.
     */
    override fun queryMemory(release: Boolean): CoreMemory? {
        if (session == 0L) return null
        return runCatching {
            if (release) {
                runCatching { callBlocking("core.releaseMemory") }
                DiagLog.log("concord", "core.releaseMemory requested (trim pressure)")
            }
            val stats = callBlocking("core.stats", buildJsonObject {
                put("view", "summary")
            }).jsonObject
            val proc = stats["process"]?.jsonObject
            fun kb(obj: JsonObject?, key: String): Long? =
                obj?.get(key)?.jsonPrimitive?.longOrNull
                    ?.takeIf { it >= 0 }?.div(1024)
            CoreMemory(
                rssKb = kb(stats, "rss"),
                rssAnonKb = kb(proc, "rssAnonBytes"),
                rssFileKb = kb(proc, "rssFileBytes"),
                nativeHeapKb = kb(proc, "nativeHeapInUseBytes"),
            )
        }.getOrNull()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var rpc: ConcordRpc
    // Non-zero only once hello+init have succeeded on that session.
    @Volatile private var session: Long = 0
    private val sessionLock = Any()
    @Volatile private var serverVersion: String? = null
    @Volatile private var trafficNow: Traffic = 0
    @Volatile private var trafficTotal: Traffic = 0

    private fun ensureSession() {
        if (session != 0L) return
        // Binder threads and the runtime IO thread can both land here on
        // first use; without the lock a second caller would see a session
        // whose hello has not been sent yet (or rpc not yet assigned).
        synchronized(sessionLock) {
            if (session != 0L) return
            var client: ConcordRpc? = null
            var opened = 0L
            opened = ConcordNative.nativeOpen(object : ConcordDeliver {
                override fun onMessage(bytes: ByteArray): Boolean =
                    client?.onMessage(bytes) ?: false
                override fun onClosed() {
                    DiagLog.log("concord", "session closed by core id=$opened")
                    client?.onClosed()
                    // Core let go of the session: forget it so the next
                    // ensureSession opens a fresh one instead of reusing a
                    // dead id forever. No nativeClose — it is already gone.
                    synchronized(sessionLock) {
                        if (session == opened) {
                            session = 0
                            trafficWatch = null
                            logWatch = null
                            engineStateWatch = null
                            serviceFaults = emptyList()
                            listenerFault = null
                        }
                    }
                }
            })
            check(opened != 0L) { "concord_open_callback failed: core not up" }
            // Point the native signal handler at today's diag file
            // (refreshed on every new session, so the date stays right).
            DiagLog.currentFilePath()?.let {
                runCatching { ConcordNative.nativeInstallDiagSignalLog(it) }
            }
            val created = ConcordRpc(opened)
            client = created
            rpc = created
            try {
                runBlocking {
                    // core.hello must be the first call on a session; anything
                    // else is refused with "hello_required" (concord
                    // crates/rpc session.rs).
                    val hello = created.call("core.hello", buildJsonObject {
                        putJsonObject("protocol") { put("min", 1); put("max", 1) }
                        putJsonObject("client") { put("name", "cmfa"); put("version", "poc") }
                    })
                    // HelloResult.server {implementation, version, build}
                    serverVersion = hello.jsonObject["server"]?.jsonObject
                        ?.get("version")?.jsonPrimitive?.contentOrNull
                    created.call("core.init", buildJsonObject {
                        put("home", home.absolutePath); put("sdkInt", sdkInt)
                    })
                }
            } catch (e: Exception) {
                DiagLog.log("concord", "session hello/init failed", e)
                // Do not poison the state: close the half-open session and
                // leave session == 0 so a later call retries from scratch.
                runCatching { ConcordNative.nativeClose(opened) }
                throw e
            }
            session = opened
            startEngineStateWatch()
            startEventsWatch()
            DiagLog.log("concord", "session established id=$opened version=$serverVersion")
            DiagLog.memorySnapshot("session established")
        }
    }

    @Volatile private var trafficWatch: ConcordRpc.WatchHandle? = null

    private suspend fun startTrafficWatch() {
        if (trafficWatch != null) return
        // Traffic event (schema $defs/Traffic): up/down are bytes/sec,
        // totalUp/totalDown cumulative bytes since last traffic.reset.
        trafficWatch = rpc.watch("traffic.watch", buildJsonObject {
            put("intervalMs", 1000)
        }) { event ->
            val o = event.jsonObject
            trafficNow = packTraffic(
                o["up"]?.jsonPrimitive?.longOrNull ?: 0,
                o["down"]?.jsonPrimitive?.longOrNull ?: 0,
            )
            trafficTotal = packTraffic(
                o["totalUp"]?.jsonPrimitive?.longOrNull ?: 0,
                o["totalDown"]?.jsonPrimitive?.longOrNull ?: 0,
            )
        }
    }

    // engine.state faults (schema EngineStatus.faults): services the
    // core was asked to start but could not — e.g. the mixed listener
    // failing to bind. config.apply/patch still succeed, so without
    // this watch a dead LAN listener is invisible: the card shows the
    // configured port while nothing listens on it.
    @Volatile private var engineStateWatch: ConcordRpc.WatchHandle? = null
    @Volatile private var serviceFaults: List<String> = emptyList()
    @Volatile private var listenerFault: String? = null

    private fun startEngineStateWatch() {
        if (engineStateWatch != null) return
        scope.launch {
            runCatching {
                engineStateWatch = rpc.watch("engine.state") { event ->
                    onEngineStatus(event)
                }
            }.onFailure {
                DiagLog.log("concord", "listener: engine.state watch failed", it)
            }
        }
    }

    private fun onEngineStatus(event: JsonElement) {
        val faults = event.jsonObject["faults"]?.jsonArray.orEmpty().map { element ->
            val o = element.jsonObject
            val service = o["service"]?.jsonPrimitive?.contentOrNull ?: "?"
            val name = o["name"]?.jsonPrimitive?.contentOrNull
            val address = o["address"]?.jsonPrimitive?.contentOrNull
            val reason = o["reason"]?.jsonPrimitive?.contentOrNull ?: "other"
            val message = o["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
            Triple(service, reason, listOfNotNull(
                service, name, address, reason, message.ifEmpty { null },
            ).joinToString(" "))
        }
        val formatted = faults.map { it.third }
        val previous = serviceFaults
        serviceFaults = formatted
        listenerFault = faults.firstOrNull {
            it.first in setOf("mixed", "socks", "http", "listener")
        }?.let { "${it.second}: ${it.third}" }
        (formatted - previous.toSet()).forEach { fault ->
            DiagLog.log("concord", "listener: fault $fault")
            CoreEvents.reportNotice("listener:$fault", "监听启动失败：$fault")
        }
        (previous - formatted.toSet()).forEach { fault ->
            DiagLog.log("concord", "listener: fault cleared $fault")
        }
    }

    /**
     * Snapshot of current faults into the diag log after a lifecycle
     * step. Delayed: faults arrive on the engine.state stream, which
     * may lag the apply/patch/start call that produced them.
     */
    private fun logFaults(step: String) {
        scope.launch {
            delay(1_000)
            val faults = serviceFaults
            DiagLog.log("concord",
                "listener: faults after $step: " +
                    if (faults.isEmpty()) "none" else faults.joinToString("; "))
        }
    }

    override fun coreVersion(): String =
        serverVersion?.let { "concord $it" } ?: name

    private fun callBlocking(method: String, params: JsonElement = JsonObject(emptyMap())): JsonElement {
        ensureSession()
        return try {
            runBlocking { rpc.call(method, params) }
        } catch (e: Exception) {
            // Throttled: a dead core would otherwise spam one entry per
            // UI query. Lifecycle methods matter most for diagnosis.
            DiagLog.logThrottled("rpc:$method", "concord", "RPC $method failed: ${e.message}")
            throw e
        }
    }

    /** Report an unsupported feature (throttled toast) and keep going. */
    private fun unsupported(feature: String) = CoreEvents.reportUnsupported(name, feature)

    private fun <T> unsupported(feature: String, fallback: T): T {
        unsupported(feature)
        return fallback
    }

    private fun completed(): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().apply { complete(Unit) }

    // Override dual slots simulated shell-side; merged and pushed via
    // config.patch (see applyOverrides). The Persist slot is stored
    // on disk (home/override-persist.json) so it survives process
    // death / app update, matching the Go core's persist semantics;
    // the Session slot stays memory-only by design.
    private val overrides = mutableMapOf<Clash.OverrideSlot, ConfigurationOverride>()
    private val persistOverrideFile = File(home, "override-persist.json")
    private val overrideJson = Json { ignoreUnknownKeys = true }

    init {
        runCatching {
            if (persistOverrideFile.isFile) {
                val restored = overrideJson.decodeFromString(
                    ConfigurationOverride.serializer(), persistOverrideFile.readText()
                )
                overrides[Clash.OverrideSlot.Persist] = restored
                DiagLog.log("concord", "override: persist slot restored from disk")
            }
        }.onFailure {
            DiagLog.log("concord", "override: persist slot restore failed", it)
        }
    }

    private fun savePersistOverride() {
        runCatching {
            val current = synchronized(overrides) { overrides[Clash.OverrideSlot.Persist] }
            if (current == null) {
                persistOverrideFile.delete()
            } else {
                home.mkdirs()
                val tmp = File(home, "override-persist.json.tmp")
                tmp.writeText(overrideJson.encodeToString(ConfigurationOverride.serializer(), current))
                if (!tmp.renameTo(persistOverrideFile)) {
                    persistOverrideFile.writeText(overrideJson.encodeToString(ConfigurationOverride.serializer(), current))
                    tmp.delete()
                }
            }
        }.onFailure {
            DiagLog.log("concord", "override: persist slot save failed", it)
        }
    }

    // store-selected: embedded Concord ignores the profile flag and
    // uses only the selections the host supplies with config.apply
    // (compatibility.md "Embedded cores use the selections supplied
    // by the host"), so the adapter is the store: picks persist to
    // home/selected.json (atomic tmp+rename, like the override
    // slot), ride along on every apply, and events.watch state
    // changes keep the file current for picks made anywhere (app UI
    // via proxy.select, dashboard via external-controller, core
    // fallback clears). Implemented here, not in ProxyCore: mihomo
    // stores picks itself and must not get a second replay, and
    // core-meow keeps its own behaviour untouched.
    private val selectionFile = File(home, "selected.json")
    private val selections = mutableMapOf<String, String>()
    @Volatile private var storeSelected = true
    @Volatile private var eventsWatch: ConcordRpc.WatchHandle? = null

    init {
        runCatching {
            if (selectionFile.isFile) {
                val restored = overrideJson.decodeFromString(
                    MapSerializer(String.serializer(), String.serializer()),
                    selectionFile.readText(),
                )
                synchronized(selections) { selections.putAll(restored) }
                DiagLog.log("concord", "selection: restored ${restored.size} pick(s) from disk")
            }
        }.onFailure {
            DiagLog.log("concord", "selection: restore failed", it)
        }
    }

    private fun saveSelections() {
        if (!storeSelected) return
        runCatching {
            val snapshot = synchronized(selections) { selections.toMap() }
            home.mkdirs()
            val tmp = File(home, "selected.json.tmp")
            tmp.writeText(overrideJson.encodeToString(
                MapSerializer(String.serializer(), String.serializer()), snapshot))
            if (!tmp.renameTo(selectionFile)) {
                selectionFile.writeText(overrideJson.encodeToString(
                    MapSerializer(String.serializer(), String.serializer()), snapshot))
                tmp.delete()
            }
        }.onFailure {
            DiagLog.log("concord", "selection: save failed", it)
        }
    }

    private fun recordSelection(group: String, proxy: String) {
        if (!storeSelected || group.isEmpty()) return
        val changed = synchronized(selections) {
            if (proxy.isEmpty()) selections.remove(group) != null
            else selections.put(group, proxy) != proxy
        }
        if (changed) {
            DiagLog.log("concord", "selection: $group -> ${proxy.ifEmpty { "(cleared)" }}")
            saveSelections()
        }
    }

    private fun startEventsWatch() {
        if (eventsWatch != null) return
        scope.launch {
            runCatching {
                // state=true: stateChanged for every pick change from
                // any origin (host/controller/core), in effect order.
                eventsWatch = rpc.watch("events.watch", buildJsonObject {
                    put("state", true)
                }) { event ->
                    val change = event.jsonObject["change"]?.jsonObject
                    if (change?.get("type")?.jsonPrimitive?.contentOrNull == "selected") {
                        recordSelection(
                            change["group"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            change["proxy"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        )
                    }
                }
            }.onFailure {
                DiagLog.log("concord", "selection: events.watch failed", it)
            }
        }
    }

    // profile.store-selected from the profile text (block or inline
    // form); absent means true, matching mihomo/standalone Concord.
    // Embedded core ignores the flag, so the adapter honours it:
    // false = neither restore nor record picks for this profile.
    private fun profileStoreSelected(configFile: File): Boolean {
        val lines = runCatching { configFile.readLines() }.getOrDefault(emptyList())
        var inProfile = false
        for (line in lines) {
            Regex("""^profile:\s*\{(.*)\}""").find(line)?.let { inline ->
                Regex("""store-selected:\s*(true|false)""")
                    .find(inline.groupValues[1])?.let {
                        return it.groupValues[1] == "true"
                    }
                return true
            }
            if (Regex("""^profile:\s*(#.*)?$""").containsMatchIn(line)) {
                inProfile = true
                continue
            }
            if (inProfile) {
                if (line.isNotBlank() && !line[0].isWhitespace()) break
                Regex("""^\s+store-selected:\s*(true|false)""").find(line)?.let {
                    return it.groupValues[1] == "true"
                }
            }
        }
        return true
    }

    private fun selectionJson(configFile: File): JsonObject {
        storeSelected = profileStoreSelected(configFile)
        val picks = if (storeSelected) synchronized(selections) { selections.toMap() }
            else emptyMap()
        DiagLog.log("concord",
            "selection: store-selected=$storeSelected, applying ${picks.size} pick(s)")
        return buildJsonObject { picks.forEach { (group, proxy) -> put(group, proxy) } }
    }

    // uid -> package, fed by notifyInstalledAppsChanged, for the core's
    // resolvePackage callback (PROCESS rules).
    @Volatile private var packagesByUid: Map<Int, String> = emptyMap()

    @Volatile private var lastProfile: File? = null

    // Enabled MITM modules injected into the profile at load time
    // (see mergedConfigFile). decrypt-tls stays false: modules here
    // are rule-only (URL-REGEX/USER-AGENT over plaintext HTTP), so no
    // CA is generated and HTTPS is untouched.
    @Volatile private var mitmModules: List<MitmModule> = emptyList()

    override fun setMitmModules(modules: List<MitmModule>) {
        if (modules == mitmModules) return
        mitmModules = modules
        DiagLog.log("concord", "mitm modules set: ${modules.map { it.name }}")
        // Apply immediately when a profile is already in force.
        lastProfile?.let { profile ->
            scope.launch {
                runCatching { load(profile).await() }
                    .onFailure {
                        DiagLog.log("concord", "mitm module reload failed", it)
                        CoreEvents.reportNotice("mitm-reload",
                            "MITM module reload failed: ${it.message}")
                    }
            }
        }
    }

    /**
     * Profile file to hand config.apply: the original, or a merged
     * copy under home with a mitm section appended when modules are
     * enabled. A profile that already declares mitm: is left alone
     * (its own section wins; injection skipped and logged) rather
     * than risking a duplicate-key config.
     */
    private fun mergedConfigFile(configFile: File): File {
        val modules = mitmModules
        if (modules.isEmpty()) return configFile
        val text = runCatching { configFile.readText() }.getOrElse {
            DiagLog.log("concord", "mitm: cannot read profile, injection skipped", it)
            return configFile
        }
        if (Regex("(?m)^mitm\\s*:").containsMatchIn(text)) {
            DiagLog.log("concord",
                "mitm: profile already has a mitm section, module injection skipped")
            CoreEvents.reportNotice("mitm-profile-section",
                "Profile already has a mitm section; MITM modules not injected")
            return configFile
        }
        val merged = File(home, "config-with-mitm.yaml")
        val out = StringBuilder(text)
        if (!text.endsWith("\n")) out.append("\n")
        out.append("mitm:\n  enable: true\n  decrypt-tls: false\n  modules:\n")
        for (module in modules) {
            out.append("    - name: ").append(yamlQuoted(module.name)).append("\n")
            out.append("      text: |\n")
            module.text.lineSequence().forEach { line ->
                out.append("        ").append(line).append("\n")
            }
        }
        runCatching { merged.writeText(out.toString()) }.getOrElse {
            DiagLog.log("concord", "mitm: cannot write merged config, injection skipped", it)
            return configFile
        }
        DiagLog.log("concord",
            "mitm: injected ${modules.size} module(s) into ${merged.absolutePath}")
        return merged
    }

    private fun yamlQuoted(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    // --- mainline ---
    /**
     * HostSettings for config.apply. Embedded Concord ignores the
     * profile's external-controller/secret (compatibility.md: the host
     * sets them itself), so without this nothing ever binds the
     * controller port. Override wins; otherwise fall back to the
     * profile's top-level external-controller/secret lines so a plain
     * profile works with no Override set.
     */
    @Volatile private var lastController: String? = null
    @Volatile private var lastSecret: String? = null

    // The profile's age key from the subscription UI (app database, not
    // the profile file). Rides config.apply/validate as the core's
    // global key; null clears it on the next apply.
    @Volatile private var ageSecretKey: String? = null

    // Top-level YAML scalar: whole value, quotes stripped (with
    // double-quote escapes undone), inline comment dropped only
    // when unquoted. A secret may contain '#' or spaces inside
    // quotes; a [^#\s]+ capture would truncate it.
    private fun yamlScalar(raw: String): String? {
        val v = raw.trim()
        if (v.isEmpty()) return null
        if (v.startsWith("\"")) {
            val end = generateSequence(1) { it + 1 }
                .firstOrNull { it >= v.length || (v[it] == '"' && v[it - 1] != '\\') }
                ?: return null
            if (end >= v.length) return null
            return v.substring(1, end)
                .replace("\\\"", "\"").replace("\\\\", "\\")
                .takeIf { it.isNotBlank() }
        }
        if (v.startsWith("'")) {
            val end = v.indexOf('\'', 1)
            if (end < 0) return null
            return v.substring(1, end).replace("''", "'")
                .takeIf { it.isNotBlank() }
        }
        return v.substringBefore(" #").trim().takeIf { it.isNotBlank() }
    }

    private fun hostSettings(configFile: File): JsonObject {
        val merged = synchronized(overrides) {
            mergeOverrides(
                overrides[Clash.OverrideSlot.Persist],
                overrides[Clash.OverrideSlot.Session],
            )
        }
        var controller = merged?.externalController?.takeIf { it.isNotBlank() }
        var secret = merged?.secret?.takeIf { it.isNotBlank() }
        if (controller == null || secret == null) {
            val lines = runCatching { configFile.readLines() }.getOrDefault(emptyList())
            for (line in lines) {
                val match = Regex("""^(external-controller|secret):\s*(.+)$""")
                    .find(line) ?: continue
                val value = yamlScalar(match.groupValues[2]) ?: continue
                if (match.groupValues[1] == "external-controller" && controller == null)
                    controller = value
                if (match.groupValues[1] == "secret" && secret == null)
                    secret = value
            }
        }
        // An age-encrypted profile cannot be scanned for the
        // controller/secret lines; reuse the last pair learned from a
        // plaintext profile, persisted in the app-private home dir.
        val hostFile = File(home, "controller-host.txt")
        if (controller != null && secret != null) {
            runCatching { hostFile.writeText("$controller\n$secret\n") }
        } else if (controller == null && secret == null) {
            val saved = runCatching { hostFile.readLines() }.getOrDefault(emptyList())
            if (saved.size >= 2 && saved[0].isNotBlank()) {
                controller = saved[0].trim()
                secret = saved[1].trim().takeIf { it.isNotBlank() }
                DiagLog.log("concord",
                    "external-controller from saved host settings (encrypted profile?)")
            }
        }
        lastController = controller
        lastSecret = secret
        DiagLog.log("concord",
            "external-controller host setting: ${controller ?: "none"}" +
                " secret=${if (secret == null) "none" else "len " + secret.length}")
        return buildJsonObject {
            controller?.let { put("externalController", it) }
            secret?.let { put("secret", it) }
            put("ageSecretKey", ageSecretKey ?: "")
        }
    }

    override fun load(path: File): CompletableDeferred<Unit> {
        ensureSession()
        return scope.async {
            // CMFA hands load() the profile *directory*; the config
            // file inside it is always config.yaml (Go core does the
            // same join natively). Concord opens the path as a file.
            val configFile = if (path.isDirectory) File(path, "config.yaml") else path
            val effective = mergedConfigFile(configFile)
            rpc.call("config.apply", buildJsonObject {
                putJsonObject("source") {
                    putJsonObject("whole") {
                        put("path", effective.absolutePath)
                        put("selection", selectionJson(configFile))
                        put("host", hostSettings(configFile))
                    }
                }
            })
            lastProfile = path
            DiagLog.log("concord", "profile applied: ${configFile.absolutePath}")
            // Start traffic stream once a profile is in force.
            startTrafficWatch()
            applyOverrides()
            // Concord's controller task binds once per settings change
            // and never retries a failed bind (e.g. port still held by
            // a previous process at first start); re-applying the same
            // address is deduped. Toggle through empty to force a
            // rebind on every load.
            lastController?.let { controller ->
                runCatching {
                    rpc.call("config.patch", buildJsonObject {
                        put("externalController", "")
                        put("secret", "")
                    })
                    rpc.call("config.patch", buildJsonObject {
                        put("externalController", controller)
                        // Secret rides along: a patch that only moves
                        // the address leaves whatever secret the
                        // controller task already holds in force.
                        lastSecret?.let { put("secret", it) }
                    })
                    DiagLog.log("concord", "external-controller rebound: $controller")
                }.onFailure {
                    DiagLog.log("concord", "external-controller rebind failed", it)
                }
            }
            logFaults("profile applied")
            Unit
        }.asCompletable()
    }

    override fun startTun(fd: Int, stack: String, gateway: String, portal: String, dns: String,
        markSocket: (Int) -> Boolean,
        querySocketUid: (protocol: Int, source: InetSocketAddress, target: InetSocketAddress) -> Int) {
        ensureSession()
        // Registered before tun.start: the core protects every outbound
        // socket through here and asks who owns a connection for
        // PROCESS rules. querySocketUid is CMFA's existing
        // ConnectivityManager.getConnectionOwnerUid wrapper (TunModule).
        ConcordNative.nativeSetPlatformHost(object : ConcordPlatformHost {
            override fun protect(fd: Int): Boolean = markSocket(fd)
            override fun resolveUid(protocol: Int, source: String, target: String): Int =
                runCatching {
                    querySocketUid(protocol, parseHostPort(source), parseHostPort(target))
                }.getOrElse { -1 }
            override fun resolvePackage(uid: Int): String = packagesByUid[uid] ?: ""
        })
        try {
            val handle = ConcordNative.nativeAdoptFd(fd)
            check(handle != 0L) { "concord_adopt_fd failed" }
            callBlocking("tun.start", buildJsonObject {
                putJsonObject("source") { put("kind", "inherited"); put("handle", handle) }
                // CMFA packs IPv4+IPv6 into one comma-joined string
                // (TunService.open); Concord parses each array entry as
                // a single CIDR/IP and rejects the joined form.
                putJsonArray("address") {
                    gateway.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                        .forEach { add(it) }
                }
                putJsonArray("dns") {
                    dns.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                        .forEach { add(it) }
                }
                // stack/portal have no TunStartParams fields; Concord uses its own Rust stack.
            })
            DiagLog.log("concord", "tun.start ok fd=$fd")
        } catch (e: Exception) {
            DiagLog.log("concord", "tun.start failed fd=$fd", e)
            // Do not leave a host registered for a TUN that never started
            // (FlClash clears it on both paths too).
            runCatching { ConcordNative.nativeSetPlatformHost(null) }
            throw e
        }
    }

    override fun stopTun() {
        DiagLog.log("concord", "stopTun")
        try {
            callBlocking("tun.stop")
        } finally {
            // Otherwise the core keeps calling protect() on a stopped
            // VpnService for outbound sockets after the VPN is down.
            runCatching { ConcordNative.nativeSetPlatformHost(null) }
        }
    }

    // proxy.groups result (schema $defs/ProxyGroups): order[] is display
    // order with GLOBAL first, groups[] GroupInfo{name,type,now?,all?,
    // testUrl,hidden,…}, nodes[] NodeInfo{name,type,provider?}. Member
    // delay is not in there; it comes from proxy.states (see queryGroup).
    // Filtering mirrors the Go original (golang/native/tunnel/proxies.go
    // QueryProxyGroupNames): direct mode lists nothing, GLOBAL only in
    // global mode, hidden groups skipped, excludeNotSelectable keeps only
    // type == "Selector". Mode is config.general.mode (rule|global|direct).
    override fun queryGroupNames(excludeNotSelectable: Boolean): List<String> {
        val mode = callBlocking("config.general").jsonObject["mode"]
            ?.jsonPrimitive?.contentOrNull ?: "rule"
        if (mode == "direct") return emptyList()
        val result = callBlocking("proxy.groups").jsonObject
        val groups = result["groups"]?.jsonArray
            ?.associateBy { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull }
            ?: return emptyList()
        val order = result["order"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?: groups.keys.filterNotNull()
        return order.filter { name ->
            val group = groups[name]?.jsonObject ?: return@filter false
            when {
                name == "GLOBAL" -> mode == "global"
                group["hidden"]?.jsonPrimitive?.booleanOrNull == true -> false
                excludeNotSelectable ->
                    group["type"]?.jsonPrimitive?.contentOrNull == "Selector"
                else -> true
            }
        }
    }

    override fun queryGroup(name: String, sort: ProxySort): ProxyGroup {
        val result = callBlocking("proxy.groups").jsonObject
        val groups = result["groups"]?.jsonArray
            ?.map { it.jsonObject } ?: return ProxyGroup("Unknown", emptyList(), "")
        val group = groups.firstOrNull {
            it["name"]?.jsonPrimitive?.contentOrNull == name
        } ?: return ProxyGroup("Unknown", emptyList(), "")
        val groupTypes = groups.associate {
            it["name"]?.jsonPrimitive?.contentOrNull to
                (it["type"]?.jsonPrimitive?.contentOrNull ?: "")
        }
        val nodeTypes = result["nodes"]?.jsonArray?.associate {
            it.jsonObject["name"]?.jsonPrimitive?.contentOrNull to
                (it.jsonObject["type"]?.jsonPrimitive?.contentOrNull ?: "")
        } ?: emptyMap()
        val members = group["all"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
        val delays = queryDelays(members, group["testUrl"]?.jsonPrimitive?.contentOrNull)
        // Title/subtitle/delay/isGroup mirror convertProxies in proxies.go:
        // title = name, subtitle = type (the uiSubtitlePattern split is not
        // applied here; ProxyCore has no pattern input), delay = last delay
        // for the group's test URL, 0 when never tested.
        val proxies = members.map { member ->
            val isGroup = member in groupTypes
            val type = if (isGroup) groupTypes[member] ?: "" else nodeTypes[member] ?: ""
            Proxy(
                name = member,
                title = member.trim(),
                subtitle = type.trim(),
                type = type,
                delay = delays[member] ?: 0,
                isGroup = isGroup,
            )
        }
        val sorted = when (sort) {
            ProxySort.Title -> proxies.sortedBy { it.title }
            ProxySort.Delay -> proxies.sortedBy { it.delay }
            ProxySort.Default -> proxies
        }
        return ProxyGroup(
            type = group["type"]?.jsonPrimitive?.contentOrNull ?: "",
            proxies = sorted,
            // GroupInfo.now is absent for load balancing (no single member).
            now = group["now"]?.jsonPrimitive?.contentOrNull ?: ""
        )
    }

    // proxy.states {names} -> {proxies: ProxyState{name,udp,alive,history,
    // extra:[{url,alive,history}]}}; DelayRecord{time: unix ms, delay: ms,
    // 0 = failed test}. Prefer the per-URL history matching the group's
    // testUrl (Go: LastDelayForTestUrl, defaulting to the gstatic URL),
    // else the overall history; last record wins.
    private fun queryDelays(names: List<String>, testUrl: String?): Map<String, Int> {
        if (names.isEmpty()) return emptyMap()
        val url = testUrl?.takeIf { it.isNotEmpty() }
            ?: "https://www.gstatic.com/generate_204"
        val states = callBlocking("proxy.states", buildJsonObject {
            putJsonArray("names") { names.forEach { add(it) } }
        }).jsonObject["proxies"]?.jsonArray ?: return emptyMap()
        return states.mapNotNull { element ->
            val state = element.jsonObject
            val member = state["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val perUrl = state["extra"]?.jsonArray
                ?.firstOrNull { it.jsonObject["url"]?.jsonPrimitive?.contentOrNull == url }
                ?.jsonObject?.get("history")?.jsonArray
            val history = perUrl ?: state["history"]?.jsonArray
            val delay = history?.lastOrNull()?.jsonObject
                ?.get("delay")?.jsonPrimitive?.intOrNull ?: 0
            member to delay
        }.toMap()
    }

    // proxy.select {group, proxy} -> {changed, seq}; an empty proxy name
    // clears the pick. True on any success (even unchanged), matching the
    // Go PatchSelector, which only fails for unknown/non-selectable groups.
    override fun patchSelector(selector: String, name: String): Boolean = try {
        callBlocking("proxy.select", buildJsonObject { put("group", selector); put("proxy", name) })
        recordSelection(selector, name)
        true
    } catch (e: Exception) { false }

    override fun queryTrafficNow(): Traffic = trafficNow
    override fun queryTrafficTotal(): Traffic = trafficTotal

    @Volatile private var logWatch: ConcordRpc.WatchHandle? = null

    override fun subscribeLogcat(): ReceiveChannel<LogMessage> {
        ensureSession()
        val channel = Channel<LogMessage>(32)
        // LogEntry (schema $defs/LogEntry): level debug|info|warning|error|
        // silent, time is unix milliseconds, text is the message body.
        scope.launch {
            logWatch?.cancel()
            // level=debug + ignoreLogLevel unset (default false): the core
            // filters by the profile/override log-level, matching upstream
            // CMFA's log.go subscribeLogcat (drops below log.Level()).
            logWatch = rpc.watch("log.watch", buildJsonObject {
                put("level", "debug")
            }) { event ->
                val o = event.jsonObject
                val level = when (o["level"]?.jsonPrimitive?.contentOrNull) {
                    "debug" -> LogMessage.Level.Debug
                    "warning" -> LogMessage.Level.Warning
                    "error" -> LogMessage.Level.Error
                    "silent" -> LogMessage.Level.Silent
                    else -> LogMessage.Level.Info
                }
                val time = o["time"]?.jsonPrimitive?.longOrNull
                channel.trySend(LogMessage(
                    level,
                    o["text"]?.jsonPrimitive?.contentOrNull ?: "",
                    if (time != null) Date(time) else Date(),
                ))
            }
        }
        return channel
    }

    override fun notifyDnsChanged(dns: List<String>) {
        callBlocking("network.update", buildJsonObject {
            putJsonArray("dnsServers") { dns.forEach { add(it) } }
        })
    }

    override fun suspendCore(suspended: Boolean) {
        // No-op, matching upstream CMFA: the Go bridge's suspend() is
        // deliberately empty, with a warning that stopping the core on
        // screen-off breaks new incoming connections while locked.
        // Mapping this to engine.stop/start (the previous behaviour)
        // killed the mixed listener on every screen-off, so LAN sharing
        // died whenever the phone locked and only recovered on unlock
        // or VPN restart. Concord has no finer-grained suspend RPC
        // (schema: engine.start/engine.stop only), so parity is no-op.
    }

    override fun forceGc() { callBlocking("core.releaseMemory") }

    // --- wired in phase 2 (schema-verified); failures stay safe ---
    // Internal lifecycle calls stay silent; user-facing ones report only
    // when the feature truly has no Concord equivalent.
    override fun reset() {
        DiagLog.log("concord", "reset (engine.stop)")
        // No session reset RPC; stop the engine and drop streams. The
        // next load() re-applies a profile on the same session.
        runCatching { callBlocking("engine.stop") }
        trafficWatch?.cancel(); trafficWatch = null
        logWatch?.cancel(); logWatch = null
    }

    override fun queryTunnelState(): TunnelState {
        val mode = runCatching {
            callBlocking("config.general").jsonObject["mode"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        return TunnelState(when (mode) {
            "direct" -> TunnelState.Mode.Direct
            "global" -> TunnelState.Mode.Global
            else -> TunnelState.Mode.Rule
        })
    }

    override fun notifyTimeZoneChanged(name: String, offset: Int) { /* no RPC equivalent */ }

    override fun notifyInstalledAppsChanged(uids: List<Pair<Int, String>>) {
        packagesByUid = uids.toMap()
    }

    // startHttp is NOT the external controller: the Go core opens an
    // ad-hoc HTTP proxy listener (native/proxy/http.go) and TunService
    // points the Android system proxy at it. Concord has no RPC to
    // create such a listener; the only HTTP-capable inbound is the
    // profile/override mixed-port listener. So: if a profile is
    // already applied and its mixed listener is reachable on loopback
    // without auth, hand that address to the system proxy; otherwise
    // return null and TunService simply skips the system proxy (the
    // TUN still captures everything). Never map this onto
    // externalController — that would point system-proxy apps at the
    // controller REST API. Note startHttp usually runs before load()
    // finishes (TunService.open vs ConfigurationModule), so the null
    // path is the common one until the shell reorders startup.
    override fun startHttp(listenAt: String): String? = runCatching {
        val general = callBlocking("config.general").jsonObject
        val mixedPort = general["mixedPort"]?.jsonPrimitive?.intOrNull ?: 0
        val bind = general["bindAddress"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val auth = general["authentication"]?.jsonArray?.isNotEmpty() == true
        if (mixedPort in 1..65535 && !auth &&
            bind in setOf("", "*", "0.0.0.0", "::", "127.0.0.1")
        ) "127.0.0.1:$mixedPort" else null
    }.getOrNull()

    override fun stopHttp() {
        // Nothing was opened by startHttp; the mixed listener belongs
        // to the profile and must not be torn down here.
    }

    // Go HealthCheck(name) tests every member of the named group through
    // its providers; delay.test over the group's members is the equivalent.
    override fun healthCheck(name: String): CompletableDeferred<Unit> =
        scope.async {
            val members = runCatching {
                callBlocking("proxy.groups").jsonObject["groups"]?.jsonArray
                    ?.firstOrNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull == name }
                    ?.jsonObject?.get("all")?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            }.getOrNull().orEmpty()
            if (members.isNotEmpty()) runDelayTest(members)
            Unit
        }.asCompletable()

    override fun healthCheckAll() {
        scope.launch {
            val groups = runCatching { queryGroupNames(false) }.getOrDefault(emptyList())
            groups.forEach { healthCheck(it).await() }
        }
    }

    private suspend fun runDelayTest(members: List<String>) {
        // delay.run was removed upstream; delay.test measures one proxy
        // per call, so fan out in bounded batches. Results land in the
        // core's proxy states, which the UI reads back.
        withTimeoutOrNull(DELAY_RUN_TIMEOUT_MS) {
            members.chunked(DELAY_TEST_BATCH).forEach { batch ->
                coroutineScope {
                    batch.map { member ->
                        async {
                            runCatching {
                                rpc.call("delay.test", buildJsonObject {
                                    put("proxy", member)
                                })
                            }
                        }
                    }.awaitAll()
                }
            }
        }
    }

    /** Cache-file mtime for a provider path (absolute, or home-relative). */
    private fun providerFileMtime(path: String?): Long {
        if (path.isNullOrEmpty()) return 0
        val file = File(path).let { if (it.isAbsolute) it else File(home, path) }
        return if (file.isFile) file.lastModified() else 0
    }

    override fun queryProviders(): List<Provider> = runCatching {
        callBlocking("provider.list").jsonObject["providers"]?.jsonArray
            ?.mapNotNull { element ->
                val o = element.jsonObject
                val name = o["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                Provider(
                    name = name,
                    type = if (o["type"]?.jsonPrimitive?.contentOrNull == "rule")
                        Provider.Type.Rule else Provider.Type.Proxy,
                    vehicleType = when (o["vehicleType"]?.jsonPrimitive?.contentOrNull) {
                        "File" -> Provider.VehicleType.File
                        "Inline" -> Provider.VehicleType.Inline
                        "Compatible" -> Provider.VehicleType.Compatible
                        else -> Provider.VehicleType.HTTP
                    },
                    // updatedAt is absent while the provider has never
                    // loaded (schema ProviderInfo). Fall back to the cache
                    // file's mtime — its existence means a load succeeded
                    // at some point — and only report 0 (UI: "Never") when
                    // there is no file either. Never fabricate epoch.
                    updatedAt = o["updatedAt"]?.jsonPrimitive?.longOrNull
                        ?.takeIf { it > 0 }
                        ?: providerFileMtime(o["path"]?.jsonPrimitive?.contentOrNull),
                )
            } ?: emptyList()
    }.getOrElse { emptyList() }

    override fun updateProvider(type: Provider.Type, name: String): CompletableDeferred<Unit> =
        scope.async {
            rpc.call("provider.update", buildJsonObject { put("name", name) })
            Unit
        }.asCompletable()

    // Go FetchAndValid: download config.yaml into the profile dir (when
    // forced/missing), report subscription info, fetch missing providers,
    // then parse. Here: download in Kotlin, validate via config.validate;
    // providers are fetched by the core itself on config.apply, so the
    // FetchProviders phase has no separate step. A subscription that is
    // not a Clash profile (link list) is detected via convert.decodeLinks
    // and reported as an error instead of silently "valid".
    override fun fetchAndValid(path: File, url: String, force: Boolean,
        reportStatus: (FetchStatus) -> Unit): CompletableDeferred<Unit> =
        scope.async {
            ensureSession()
            val configFile = File(path, "config.yaml")
            if (force || !configFile.exists()) {
                reportStatus(FetchStatus(
                    FetchStatus.Action.FetchConfiguration,
                    listOf(runCatching { URL(url).host }.getOrDefault(url)), -1, -1))
                downloadProfile(url, configFile, reportStatus)
            }
            reportStatus(FetchStatus(FetchStatus.Action.Verifying, emptyList(), -1, -1))
            val profileRef = profileRefOf(configFile)
            val issues = rpc.call("config.validate", buildJsonObject {
                putJsonObject("profile") { put("path", profileRef) }
                put("ageSecretKey", ageSecretKey ?: "")
            }).jsonObject["issues"]?.jsonArray.orEmpty()
            if (issues.isNotEmpty()) {
                val proxies = runCatching { countLinkListProxies(configFile) }
                    .getOrDefault(0)
                val first = issues.first().jsonObject["message"]
                    ?.jsonPrimitive?.contentOrNull ?: "invalid profile"
                throw IllegalStateException(
                    if (proxies > 0) "subscription is a link list, not a Clash profile: $first"
                    else first)
            }
            Unit
        }.asCompletable()

    /**
     * How many share links the downloaded file decodes to (0 for a YAML
     * profile or anything else). Link-list subscriptions arrive either
     * as plain lines or as one base64 blob; convert.decodeLinks takes
     * lines and answers one result array per line, empty for non-links.
     */
    private suspend fun countLinkListProxies(configFile: File): Int {
        if (configFile.length() > 4 * 1024 * 1024) return 0
        val text = configFile.readText().trim()
        val lines = if (text.contains("://")) {
            text.lines()
        } else {
            runCatching {
                String(java.util.Base64.getMimeDecoder().decode(text)).lines()
            }.getOrDefault(emptyList())
        }.map { it.trim() }.filter { it.isNotEmpty() }.take(2000)
        if (lines.isEmpty()) return 0
        val results = rpc.call("convert.decodeLinks", buildJsonObject {
            putJsonArray("lines") { lines.forEach { add(it) } }
        }).jsonObject["results"]?.jsonArray ?: return 0
        return results.count { (it as? JsonArray)?.isNotEmpty() == true }
    }

    private fun downloadProfile(url: String, target: File, reportStatus: (FetchStatus) -> Unit) {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        connection.setRequestProperty("User-Agent", "ClashMetaForAndroid/concord")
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
        connection: HttpURLConnection, reportStatus: (FetchStatus) -> Unit) {
        val userinfo = connection.getHeaderField("subscription-userinfo")
        val interval = connection.getHeaderField("profile-update-interval")
            ?.toLongOrNull()?.takeIf { it > 0 }
        if (userinfo == null && interval == null) return
        val fields = userinfo.orEmpty().split(';').mapNotNull {
            val parts = it.trim().split('=', limit = 2)
            if (parts.size == 2) parts[0].trim() to parts[1].trim().toLongOrNull() else null
        }.toMap()
        reportStatus(FetchStatus(
            FetchStatus.Action.SubscriptionInfo, emptyList(), -1, -1,
            subUpload = fields["upload"],
            subDownload = fields["download"],
            subTotal = fields["total"],
            subExpire = fields["expire"]?.times(1000),
            subUpdateInterval = interval?.let { maxOf(it * 3600_000, 15 * 60_000L) },
        ))
    }

    /** ProfileRef paths are relative to the core home directory. */
    private fun profileRefOf(file: File): String {
        val homePath = home.canonicalFile.toPath()
        val filePath = file.canonicalFile.toPath()
        return if (filePath.startsWith(homePath)) homePath.relativize(filePath).toString()
        else file.absolutePath
    }

    // Override dual slots: stored shell-side so settings UI round-trips;
    // the merged result is pushed via config.patch for the fields
    // ConfigPatchParams carries. DNS/sniffer/hosts overrides have no
    // patch equivalent and stay shell-side only (toast once per change).
    override fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride =
        synchronized(overrides) { overrides[slot] ?: ConfigurationOverride() }

    override fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride) {
        synchronized(overrides) { overrides[slot] = configuration }
        if (slot == Clash.OverrideSlot.Persist) savePersistOverride()
        scope.launch { applyOverrides() }
    }

    override fun clearOverride(slot: Clash.OverrideSlot) {
        synchronized(overrides) { overrides.remove(slot) }
        if (slot == Clash.OverrideSlot.Persist) savePersistOverride()
        scope.launch { applyOverrides() }
    }

    // Keys of the last config.patch actually sent. config.patch cannot
    // unset a field, so when a key disappears (Reset clears Persist
    // while Session still holds e.g. mode, or a field is blanked in
    // the UI) the profile must be re-applied first to roll that field
    // back, then the remaining patch re-sent.
    private var lastPatchKeys: Set<String> = emptySet()

    private suspend fun reapplyProfileForRollback(): Boolean {
        val profile = lastProfile ?: return false
        val configFile = if (profile.isDirectory) File(profile, "config.yaml") else profile
        return runCatching {
            rpc.call("config.apply", buildJsonObject {
                putJsonObject("source") {
                    putJsonObject("whole") {
                        put("path", mergedConfigFile(configFile).absolutePath)
                        put("selection", selectionJson(configFile))
                        put("host", hostSettings(configFile))
                    }
                }
            })
            DiagLog.log("concord", "override: profile re-applied for rollback")
            logFaults("override rollback")
            true
        }.onFailure {
            DiagLog.log("concord", "override: rollback failed", it)
        }.getOrDefault(false)
    }

    private suspend fun applyOverrides() {
        val merged = synchronized(overrides) {
            val persist = overrides[Clash.OverrideSlot.Persist]
            val sessionOverride = overrides[Clash.OverrideSlot.Session]
            mergeOverrides(persist, sessionOverride)
        }
        val patch = if (merged == null) JsonObject(emptyMap()) else overridePatch(merged)
        val shrank = synchronized(overrides) {
            val removed = lastPatchKeys - patch.keys
            lastPatchKeys = patch.keys
            removed.isNotEmpty()
        }
        if (shrank && !reapplyProfileForRollback()) return
        if (patch.isEmpty()) return
        runCatching { rpc.call("config.patch", patch) }
            .onFailure {
                DiagLog.log("concord", "listener: config.patch failed", it)
                logFaults("config.patch failure")
                unsupported("override apply")
            }
            .onSuccess { logFaults("config.patch") }
        if (merged != null && hasUnpatchableOverride(merged)) unsupported("override (dns/sniffer/hosts)")
    }

    private fun mergeOverrides(
        persist: ConfigurationOverride?, session: ConfigurationOverride?
    ): ConfigurationOverride? {
        if (persist == null) return session
        if (session == null) return persist
        // Session wins per-field, mirroring the Go dual-slot semantics.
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
            secret = session.secret ?: persist.secret,
            hosts = session.hosts ?: persist.hosts,
            unifiedDelay = session.unifiedDelay ?: persist.unifiedDelay,
            tcpConcurrent = session.tcpConcurrent ?: persist.tcpConcurrent,
            findProcessMode = session.findProcessMode ?: persist.findProcessMode,
            geodataMode = session.geodataMode ?: persist.geodataMode,
            externalControllerCors = mergeCors(persist.externalControllerCors, session.externalControllerCors),
            dns = mergeDns(persist.dns, session.dns),
            app = ConfigurationOverride.App(
                appendSystemDns = session.app.appendSystemDns ?: persist.app.appendSystemDns),
            sniffer = mergeSniffer(persist.sniffer, session.sniffer),
            geoxurl = ConfigurationOverride.GeoXUrl(
                geoip = session.geoxurl.geoip ?: persist.geoxurl.geoip,
                mmdb = session.geoxurl.mmdb ?: persist.geoxurl.mmdb,
                geosite = session.geoxurl.geosite ?: persist.geoxurl.geosite),
        )
    }

    private fun mergeCors(
        p: ConfigurationOverride.ExternalControllerCors,
        s: ConfigurationOverride.ExternalControllerCors,
    ) = ConfigurationOverride.ExternalControllerCors(
        allowOrigins = s.allowOrigins ?: p.allowOrigins,
        allowPrivateNetwork = s.allowPrivateNetwork ?: p.allowPrivateNetwork,
    )

    private fun mergeDns(
        p: ConfigurationOverride.Dns, s: ConfigurationOverride.Dns,
    ) = ConfigurationOverride.Dns(
        enable = s.enable ?: p.enable,
        preferH3 = s.preferH3 ?: p.preferH3,
        listen = s.listen ?: p.listen,
        ipv6 = s.ipv6 ?: p.ipv6,
        useHosts = s.useHosts ?: p.useHosts,
        enhancedMode = s.enhancedMode ?: p.enhancedMode,
        nameServer = s.nameServer ?: p.nameServer,
        fallback = s.fallback ?: p.fallback,
        defaultServer = s.defaultServer ?: p.defaultServer,
        fakeIpFilter = s.fakeIpFilter ?: p.fakeIpFilter,
        fakeIPFilterMode = s.fakeIPFilterMode ?: p.fakeIPFilterMode,
        fallbackFilter = ConfigurationOverride.DnsFallbackFilter(
            geoIp = s.fallbackFilter.geoIp ?: p.fallbackFilter.geoIp,
            geoIpCode = s.fallbackFilter.geoIpCode ?: p.fallbackFilter.geoIpCode,
            ipcidr = s.fallbackFilter.ipcidr ?: p.fallbackFilter.ipcidr,
            domain = s.fallbackFilter.domain ?: p.fallbackFilter.domain,
        ),
        nameserverPolicy = s.nameserverPolicy ?: p.nameserverPolicy,
    )

    private fun mergeSniffer(
        p: ConfigurationOverride.Sniffer, s: ConfigurationOverride.Sniffer,
    ): ConfigurationOverride.Sniffer {
        fun proto(
            a: ConfigurationOverride.ProtocolConig, b: ConfigurationOverride.ProtocolConig,
        ) = ConfigurationOverride.ProtocolConig(
            ports = b.ports ?: a.ports,
            overrideDestination = b.overrideDestination ?: a.overrideDestination,
        )
        return ConfigurationOverride.Sniffer(
            enable = s.enable ?: p.enable,
            sniff = ConfigurationOverride.Sniff(
                http = proto(p.sniff.http, s.sniff.http),
                tls = proto(p.sniff.tls, s.sniff.tls),
                quic = proto(p.sniff.quic, s.sniff.quic),
            ),
            forceDnsMapping = s.forceDnsMapping ?: p.forceDnsMapping,
            parsePureIp = s.parsePureIp ?: p.parsePureIp,
            overrideDestination = s.overrideDestination ?: p.overrideDestination,
            forceDomain = s.forceDomain ?: p.forceDomain,
            skipDomain = s.skipDomain ?: p.skipDomain,
            skipSrcAddress = s.skipSrcAddress ?: p.skipSrcAddress,
            skipDstAddress = s.skipDstAddress ?: p.skipDstAddress,
        )
    }

    private fun overridePatch(o: ConfigurationOverride): JsonObject = buildJsonObject {
        // Blank/out-of-range values mean "do not modify" in the UI;
        // sending them would override the profile (or reject the
        // whole patch). Same guard as externalController/secret.
        o.mixedPort?.takeIf { it in 0..65535 }?.let { put("mixedPort", it) }
        o.allowLan?.let { put("allowLan", it) }
        o.bindAddress?.takeIf { it.isNotBlank() }?.let { put("bindAddress", it) }
        o.authentication?.let { auth -> putJsonArray("authentication") { auth.forEach { add(it) } } }
        o.mode?.takeIf { it.name in setOf("Direct", "Global", "Rule") }
            ?.let { put("mode", it.name.lowercase()) }
        o.logLevel?.takeIf { it.name != "Unknown" }
            ?.let { put("logLevel", it.name.lowercase()) }
        o.ipv6?.let { put("ipv6", it) }
        o.unifiedDelay?.let { put("unifiedDelay", it) }
        o.tcpConcurrent?.let { put("tcpConcurrent", it) }
        o.findProcessMode?.let { put("findProcessMode", it.name.lowercase()) }
        o.externalController?.takeIf { it.isNotBlank() }?.let { put("externalController", it) }
        o.secret?.takeIf { it.isNotBlank() }?.let { put("secret", it) }
        val cors = o.externalControllerCors
        if (cors.allowOrigins != null || cors.allowPrivateNetwork != null) {
            putJsonObject("externalControllerCors") {
                cors.allowOrigins?.let { origins ->
                    putJsonArray("allowOrigins") { origins.forEach { add(it) } }
                }
                cors.allowPrivateNetwork?.let { put("allowPrivateNetwork", it) }
            }
        }
    }

    private fun hasUnpatchableOverride(o: ConfigurationOverride): Boolean =
        o.httpPort != null || o.socksPort != null || o.redirectPort != null ||
            o.tproxyPort != null || o.externalControllerTLS != null ||
            o.hosts != null || o.geodataMode != null ||
            o.app.appendSystemDns != null ||
            o.geoxurl.geoip != null || o.geoxurl.mmdb != null ||
            o.geoxurl.geosite != null ||
            o.dns.enable != null || o.dns.preferH3 != null ||
            o.dns.listen != null || o.dns.ipv6 != null ||
            o.dns.useHosts != null || o.dns.enhancedMode != null ||
            o.dns.nameServer != null || o.dns.fallback != null ||
            o.dns.defaultServer != null || o.dns.fakeIpFilter != null ||
            o.dns.fakeIPFilterMode != null ||
            o.dns.fallbackFilter.geoIp != null ||
            o.dns.fallbackFilter.geoIpCode != null ||
            o.dns.fallbackFilter.ipcidr != null ||
            o.dns.fallbackFilter.domain != null ||
            o.dns.nameserverPolicy != null ||
            o.sniffer.enable != null ||
            o.sniffer.sniff.http.ports != null ||
            o.sniffer.sniff.http.overrideDestination != null ||
            o.sniffer.sniff.tls.ports != null ||
            o.sniffer.sniff.tls.overrideDestination != null ||
            o.sniffer.sniff.quic.ports != null ||
            o.sniffer.sniff.quic.overrideDestination != null ||
            o.sniffer.forceDnsMapping != null ||
            o.sniffer.parsePureIp != null ||
            o.sniffer.overrideDestination != null ||
            o.sniffer.forceDomain != null || o.sniffer.skipDomain != null ||
            o.sniffer.skipSrcAddress != null ||
            o.sniffer.skipDstAddress != null

    // Effective inbound settings from config.general (schema GeneralState):
    // ports, allowLan and whether authentication is set (user names only
    // are exposed there, which is all the UI needs for the lock marker).
    override fun queryConfiguration(): UiConfiguration {
        val general = runCatching { callBlocking("config.general").jsonObject }
            .getOrNull() ?: return UiConfiguration()
        fun port(name: String): Int =
            general[name]?.jsonPrimitive?.intOrNull ?: 0
        return UiConfiguration(
            mixedPort = port("mixedPort"),
            socksPort = port("socksPort"),
            httpPort = port("port"),
            allowLan = general["allowLan"]?.jsonPrimitive?.booleanOrNull ?: false,
            hasAuthentication =
                (general["authentication"] as? JsonArray)?.isNotEmpty() == true,
            listenerFault = listenerFault,
        )
    }

    // Global age key: stored here, handed to the core with every
    // config.apply/validate (host.ageSecretKey). The core decrypts an
    // armored profile and providers without their own age-secret-key
    // with it; the key itself never enters the profile file or logs.
    override fun setAgeSecretKey(key: String?) {
        ageSecretKey = key?.trim()?.takeIf { it.isNotBlank() }
        DiagLog.log("concord", when {
            ageSecretKey == null -> "age secret key cleared"
            ageSecretKey!!.startsWith("AGE-SECRET-KEY-PQ-") ->
                "age secret key set (post-quantum)"
            else -> "age secret key set (x25519)"
        })
        // If a config is already in force, push it now so provider
        // refreshes use it without waiting for the next apply. Before
        // the first apply the patch is refused; the apply carries it.
        if (session != 0L) {
            scope.launch {
                runCatching {
                    rpc.call("config.patch", buildJsonObject {
                        put("ageSecretKey", ageSecretKey ?: "")
                    })
                }.onFailure {
                    DiagLog.log("concord",
                        "age secret key patch deferred to next apply: ${it.message}")
                }
            }
        }
    }
    override fun genX25519KeyPair(): AgeKeyPair = generateAgeKeyPair("x25519")
    override fun genHybridKeyPair(): AgeKeyPair =
        generateAgeKeyPair("mlkem768-x25519")

    private fun generateAgeKeyPair(kind: String): AgeKeyPair =
        runCatching {
            val result = callBlocking("age.generate", buildJsonObject {
                put("kind", kind)
            }).jsonObject
            AgeKeyPair(
                result["secretKey"]?.jsonPrimitive?.contentOrNull ?: "",
                result["publicKey"]?.jsonPrimitive?.contentOrNull ?: "",
            )
        }.getOrElse {
            DiagLog.log("concord", "age key generation failed", it)
            AgeKeyPair("", "")
        }
    // Local bech32 check (the UI validator gates key entry on this):
    // uppercase AGE-SECRET-KEY-1… / AGE-SECRET-KEY-PQ-1… with a valid
    // checksum, matching what the core accepts.
    override fun veritySecretKeys(vararg secretKeys: String): Boolean =
        secretKeys.isNotEmpty() && secretKeys.all { isAgeSecretKey(it.trim()) }
    override fun toPublicKeys(vararg secretKeys: String): List<String> =
        runCatching {
            callBlocking("age.publicKeys", buildJsonObject {
                putJsonArray("secretKeys") {
                    secretKeys.forEach { add(it.trim()) }
                }
            }).jsonObject["publicKeys"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?: emptyList()
        }.getOrElse {
            DiagLog.log("concord", "age public key derivation failed", it)
            emptyList()
        }

    override fun verityPublicKeys(vararg publicKeys: String): Boolean =
        runCatching {
            callBlocking("age.verifyPublicKeys", buildJsonObject {
                putJsonArray("publicKeys") {
                    publicKeys.forEach { add(it.trim()) }
                }
            }).jsonObject["valid"]?.jsonPrimitive?.booleanOrNull ?: false
        }.getOrDefault(false)
}

private const val DELAY_RUN_TIMEOUT_MS = 60_000L
private const val DELAY_TEST_BATCH = 16

/** Bech32 (BIP-173) checksum check for an age secret key string. */
private fun isAgeSecretKey(key: String): Boolean {
    val hrp = when {
        key.startsWith("AGE-SECRET-KEY-PQ-1") -> "AGE-SECRET-KEY-PQ-"
        key.startsWith("AGE-SECRET-KEY-1") -> "AGE-SECRET-KEY-"
        else -> return false
    }
    if (key != key.uppercase()) return false
    val data = key.substring(hrp.length + 1)
    if (data.length < 6) return false
    val charset = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    val values = data.lowercase().map { charset.indexOf(it) }
    if (values.any { it < 0 }) return false
    var chk = 1
    fun polymodStep(v: Int) {
        val top = chk shr 25
        chk = ((chk and 0x1ffffff) shl 5) xor v
        val gen = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)
        for (i in 0..4) if ((top shr i) and 1 == 1) chk = chk xor gen[i]
    }
    // The checksum is computed over the lower-case HRP even though the
    // key itself is upper-case (age identity encoding).
    for (c in hrp.lowercase()) polymodStep(c.code shr 5)
    polymodStep(0)
    for (c in hrp.lowercase()) polymodStep(c.code and 31)
    for (v in values) polymodStep(v)
    return chk == 1
}

/** Parses the core's "host:port" callback strings (IPv6 in brackets). */
private fun parseHostPort(value: String): InetSocketAddress {
    val host: String
    val port: Int
    if (value.startsWith("[")) {
        val close = value.indexOf(']')
        host = value.substring(1, close)
        port = value.substring(close + 2).toIntOrNull() ?: 0
    } else {
        host = value.substringBeforeLast(':')
        port = value.substringAfterLast(':').toIntOrNull() ?: 0
    }
    return InetSocketAddress(host, port)
}

/**
 * Packs up/down byte counts (or bytes/sec) into CMFA's Traffic Long:
 * upload in the high 32 bits, download in the low 32, each half scaled by
 * down_scale_traffic (core/src/main/cpp/bridge_helper.c): top 2 bits are a
 * unit tag (0=B, 1=KiB, 2=MiB, 3=GiB), low 30 bits hold value*100/unit.
 * core/util/Traffic.kt scaleTraffic() is the exact inverse. Thresholds
 * replicate the C code as-is, including its 1042 (not 1024) GiB cutoff.
 */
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
