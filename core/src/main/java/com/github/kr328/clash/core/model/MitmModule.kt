package com.github.kr328.clash.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/** A MITM module (Surge .sgmodule / Loon .lpx text) handed to the kernel. */
data class MitmModule(val name: String, val text: String)

/** Stored module metadata; the module text lives in `<id>.module` beside it. */
@Serializable
data class MitmModuleEntry(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val updatedAt: Long = 0L,
)

/**
 * File-backed module store under `<clashDir>/mitm-modules/`, shared by the
 * main process (UI, update worker) and the :background process (kernel
 * reload). Index writes are atomic (tmp + rename); a corrupt index reads
 * as empty rather than crashing either process.
 */
object MitmModuleStore {
    private val json = Json { ignoreUnknownKeys = true }
    private val indexSerializer = ListSerializer(MitmModuleEntry.serializer())

    fun dir(clashDir: File): File = File(clashDir, "mitm-modules")

    fun idFor(url: String): String =
        MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(16)

    @Synchronized
    fun list(clashDir: File): List<MitmModuleEntry> {
        val index = File(dir(clashDir), "index.json")
        if (!index.isFile) return emptyList()
        return runCatching {
            json.decodeFromString(indexSerializer, index.readText())
        }.getOrDefault(emptyList())
    }

    fun text(clashDir: File, entry: MitmModuleEntry): String? =
        File(dir(clashDir), "${entry.id}.module").takeIf { it.isFile }?.readText()

    /** Enabled modules with readable text, in store order. */
    fun enabledModules(clashDir: File): List<MitmModule> =
        list(clashDir).filter { it.enabled }.mapNotNull { entry ->
            text(clashDir, entry)?.let { MitmModule(entry.name, it) }
        }

    @Synchronized
    fun save(clashDir: File, entry: MitmModuleEntry, text: String) {
        val dir = dir(clashDir).apply { mkdirs() }
        writeAtomic(File(dir, "${entry.id}.module"), text)
        val entries = list(clashDir).filter { it.id != entry.id } + entry
        writeAtomic(File(dir, "index.json"), json.encodeToString(indexSerializer, entries))
    }

    @Synchronized
    fun setEnabled(clashDir: File, id: String, enabled: Boolean) {
        val entries = list(clashDir).map {
            if (it.id == id) it.copy(enabled = enabled) else it
        }
        writeAtomic(File(dir(clashDir).apply { mkdirs() }, "index.json"),
            json.encodeToString(indexSerializer, entries))
    }

    @Synchronized
    fun remove(clashDir: File, id: String) {
        val dir = dir(clashDir)
        File(dir, "$id.module").delete()
        val entries = list(clashDir).filter { it.id != id }
        writeAtomic(File(dir.apply { mkdirs() }, "index.json"),
            json.encodeToString(indexSerializer, entries))
    }

    private fun writeAtomic(file: File, content: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(file)) {
            file.writeText(content)
            tmp.delete()
        }
    }
}
