package com.github.kr328.clash.core.concord

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Minimal JSON-RPC 2.0 client over a Concord session.
 *
 * Wire format verified against concord-src schema/api.json, crates/rpc
 * (session.rs/envelope.rs) and FlClash-pre lib/core/api/core_client.dart +
 * core_watch.dart:
 * - The first call on a session must be core.hello, else every other call
 *   is refused with error data state "hello_required" (see ConcordCore).
 * - Unary calls complete via id-matched responses.
 * - Stream methods (traffic.watch, log.watch, ...) answer the opening call
 *   with result {"sub": <id>, "snapshot": <event|null>}; further batches
 *   arrive as notifications {"method":"$/event","params":{"sub":…,
 *   "data":[…events…],"dropped":n}} or {"sub":…,"resync":true} when the
 *   subscription fell too far behind and must be reopened.
 * - Flow control: the server sends at most `credit` batches (default 4,
 *   schema limits.defaultCredit); the client tops up with notifications
 *   {"method":"$/credit","params":{"sub":…,"n":k}} and cancels a call or
 *   subscription with {"method":"$/cancel","params":{"id":<request id>}}.
 */
class ConcordRpc(private val session: Long) {
    private val nextId = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonElement>>()
    private val streamsBySub = ConcurrentHashMap<Long, Stream>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Internal, not private: WatchHandle's internal constructor takes a
    // Stream, and Kotlin (unlike Java) does not let an outer class see an
    // inner class's private constructor, so private here cannot compile.
    internal class Stream(
        val method: String,
        val params: JsonElement,
        val handler: (JsonElement) -> Unit,
        @Volatile var requestId: Long = 0,
        @Volatile var cancelled: Boolean = false,
    )

    /** Session ended core-side: fail everything in flight, never hang. */
    fun onClosed() {
        val error = ConcordRpcException("concord session closed")
        pending.values.forEach { it.completeExceptionally(error) }
        pending.clear()
        streamsBySub.clear()
    }

    fun onMessage(bytes: ByteArray): Boolean {
        val msg = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        val id = msg["id"]?.jsonPrimitive?.longOrNull
        if (id != null) {
            val deferred = pending.remove(id) ?: return true
            val error = msg["error"]
            if (error != null) deferred.completeExceptionally(ConcordRpcException(error.toString()))
            else deferred.complete(msg["result"] ?: JsonNull)
            return true
        }
        if (msg["method"]?.jsonPrimitive?.contentOrNull == "\$/event") {
            val params = msg["params"]?.jsonObject ?: return true
            val sub = params["sub"]?.jsonPrimitive?.longOrNull ?: return true
            val stream = streamsBySub[sub] ?: return true
            if (params["resync"]?.jsonPrimitive?.booleanOrNull == true) {
                // Subscription is dead server-side; reopen it (the new
                // snapshot redelivers current state).
                streamsBySub.remove(sub)
                if (!stream.cancelled) scope.launch { open(stream) }
                return true
            }
            params["data"]?.jsonArray?.forEach { stream.handler(it) }
            // One batch consumed, one credit back (initial grant is 4).
            notify("\$/credit", buildJsonObject { put("sub", sub); put("n", 1) })
        }
        return true
    }

    private fun send(payload: JsonObject) {
        check(ConcordNative.nativeSend(session, payload.toString().encodeToByteArray())) {
            "concord_send failed"
        }
    }

    private fun notify(method: String, params: JsonElement) {
        send(buildJsonObject {
            put("jsonrpc", "2.0"); put("method", method); put("params", params)
        })
    }

    suspend fun call(method: String, params: JsonElement = JsonObject(emptyMap())): JsonElement {
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonElement>()
        pending[id] = deferred
        try {
            send(buildJsonObject {
                put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params)
            })
        } catch (e: Exception) {
            pending.remove(id)
            throw e
        }
        return deferred.await()
    }

    /**
     * Opens a stream subscription; [handler] receives the snapshot (when
     * the method has one) and then each event. The returned handle's
     * cancel() sends $/cancel for the opening request id.
     */
    suspend fun watch(
        method: String,
        params: JsonElement = JsonObject(emptyMap()),
        handler: (JsonElement) -> Unit,
    ): WatchHandle {
        val stream = Stream(method, params, handler)
        open(stream)
        return WatchHandle(stream)
    }

    private suspend fun open(stream: Stream) {
        val id = nextId.getAndIncrement()
        stream.requestId = id
        val deferred = CompletableDeferred<JsonElement>()
        pending[id] = deferred
        try {
            send(buildJsonObject {
                put("jsonrpc", "2.0"); put("id", id)
                put("method", stream.method); put("params", stream.params)
            })
        } catch (e: Exception) {
            pending.remove(id)
            throw e
        }
        val result = deferred.await().jsonObject
        val sub = result["sub"]?.jsonPrimitive?.longOrNull
            ?: throw ConcordRpcException("${stream.method}: open result has no sub: $result")
        if (stream.cancelled) {
            notify("\$/cancel", buildJsonObject { put("id", id) })
            return
        }
        streamsBySub[sub] = stream
        notify("\$/credit", buildJsonObject { put("sub", sub); put("n", INITIAL_CREDIT) })
        result["snapshot"]?.takeIf { it !is JsonNull }?.let(stream.handler)
    }

    inner class WatchHandle internal constructor(private val stream: Stream) {
        fun cancel() {
            stream.cancelled = true
            streamsBySub.entries.removeIf { it.value === stream }
            notify("\$/cancel", buildJsonObject { put("id", stream.requestId) })
        }
    }

    private companion object {
        const val INITIAL_CREDIT = 4 // schema limits.defaultCredit
    }
}

class ConcordRpcException(message: String) : IllegalStateException(message)
