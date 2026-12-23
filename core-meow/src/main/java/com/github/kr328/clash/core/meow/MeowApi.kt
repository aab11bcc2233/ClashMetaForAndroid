package com.github.kr328.clash.core.meow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Minimal client for the in-process meow-rs external-controller
 * (127.0.0.1, secret-guarded). The adapter's group/provider/delay/log
 * surface goes through here; lifecycle and TUN go through FFI.
 */
class MeowApi(
    @Volatile var baseUrl: String = "http://127.0.0.1:9090",
    @Volatile var secret: String = "",
) {
    class ApiException(val code: Int, message: String) : Exception("HTTP $code: $message")

    private fun connect(path: String, method: String): HttpURLConnection {
        val conn = URL(baseUrl + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 5_000
        conn.readTimeout = 30_000
        if (secret.isNotEmpty()) conn.setRequestProperty("Authorization", "Bearer $secret")
        return conn
    }

    fun request(path: String, method: String = "GET", body: String? = null): String {
        val conn = connect(path, method)
        try {
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val text = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
            }.getOrDefault("")
            if (code !in 200..299) throw ApiException(code, text.take(300))
            return text
        } finally {
            conn.disconnect()
        }
    }

    fun getJson(path: String): JsonElement = Json.parseToJsonElement(request(path))

    /** Streaming GET (logs): returns a reader the caller must close via [closeStream]. */
    fun openStream(path: String): Pair<HttpURLConnection, BufferedReader> {
        val conn = connect(path, "GET")
        conn.readTimeout = 0
        val code = conn.responseCode
        if (code !in 200..299) {
            val text = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }
                .getOrNull() ?: ""
            conn.disconnect()
            throw ApiException(code, text.take(300))
        }
        return conn to BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
    }

    companion object {
        fun encode(segment: String): String =
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
    }
}
