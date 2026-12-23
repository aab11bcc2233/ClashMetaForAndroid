package com.github.kr328.clash.core.api

import java.io.File

/**
 * Config dialect translation seam for low-cost kernel switching.
 *
 * The stored profile is never mutated. Before [ProxyCore.load], the shell
 * passes the profile file through the active dialect, which may rewrite it
 * into a temp file in the target kernel's dialect (e.g. downgrading
 * fake-ip-filter-mode: rule to whitelist for meow-rs, stripping keys the
 * kernel does not read) and collect human-readable warnings. Warnings are
 * surfaced through [CoreEvents] like other unsupported notices.
 *
 * The default implementation is a pass-through; per-kernel dialects are
 * added alongside their adapters without touching app/service.
 */
interface ProfileDialect {
    data class Result(val file: File, val warnings: List<String> = emptyList())

    fun translate(source: File, coreName: String): Result
}

object PassthroughDialect : ProfileDialect {
    override fun translate(source: File, coreName: String): ProfileDialect.Result =
        ProfileDialect.Result(source)
}
