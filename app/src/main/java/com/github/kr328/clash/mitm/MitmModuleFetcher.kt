package com.github.kr328.clash.mitm

import com.github.kr328.clash.common.log.DiagLog
import com.github.kr328.clash.core.model.MitmModuleEntry
import com.github.kr328.clash.core.model.MitmModuleStore
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads MITM module text (Surge .sgmodule / Loon .lpx) and stores
 * it via [MitmModuleStore]. Some module hosts (kelee.one) answer 403
 * to non-browser user agents, so send a common browser UA.
 */
object MitmModuleFetcher {
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
    private const val MAX_BYTES = 2 * 1024 * 1024

    fun fetchText(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        connection.setRequestProperty("User-Agent", USER_AGENT)
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val bytes = connection.inputStream.use { it.readBytes() }
            if (bytes.size > MAX_BYTES) throw IllegalStateException("module too large")
            return bytes.toString(Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    /** Module display name from `#!name=...`, falling back to the URL tail. */
    fun parseName(text: String, url: String): String {
        for (line in text.lineSequence().take(20)) {
            val trimmed = line.trim()
            if (trimmed.startsWith("#!name=")) {
                return trimmed.removePrefix("#!name=").trim()
                    .ifBlank { url.substringAfterLast('/') }
            }
        }
        return url.substringAfterLast('/').ifBlank { url }
    }

    /** Fetch + store one module; returns the stored entry. */
    fun addOrUpdate(clashDir: File, url: String, enabled: Boolean = true): MitmModuleEntry {
        val text = fetchText(url)
        val entry = MitmModuleEntry(
            id = MitmModuleStore.idFor(url),
            name = parseName(text, url),
            url = url,
            enabled = enabled,
            updatedAt = System.currentTimeMillis(),
        )
        MitmModuleStore.save(clashDir, entry, text)
        DiagLog.log("mitm", "module stored: ${entry.name} (${text.length} chars) from $url")
        return entry
    }

    /**
     * Refresh every enabled module. Returns true when any stored text
     * changed. Failures keep the previous version and are logged.
     */
    fun refreshEnabled(clashDir: File): Boolean {
        var changed = false
        for (entry in MitmModuleStore.list(clashDir).filter { it.enabled }) {
            try {
                val text = fetchText(entry.url)
                if (text != MitmModuleStore.text(clashDir, entry)) {
                    MitmModuleStore.save(clashDir, entry.copy(
                        name = parseName(text, entry.url),
                        updatedAt = System.currentTimeMillis(),
                    ), text)
                    DiagLog.log("mitm", "module updated: ${entry.name}")
                    changed = true
                }
            } catch (e: Exception) {
                DiagLog.log("mitm", "module update failed: ${entry.name} (${entry.url})", e)
            }
        }
        return changed
    }
}
