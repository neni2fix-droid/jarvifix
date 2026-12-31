package com.nenifix.jarvis

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

private const val MCP_STREAMABLE_PROTOCOL = "2025-03-26"
private const val MCP_LEGACY_PROTOCOL = "2024-11-05"
private val MCP_STREAMABLE_VERSIONS = setOf("2025-03-26", "2025-06-18", "2025-11-25")

class ProviderReplyException(message: String) : Exception(message)

class JarvisViewModel(application: Application) : AndroidViewModel(application) {
    private val db = HistoryDb(application)

    var messages by mutableStateOf(db.messages())
        private set
    var memories by mutableStateOf(db.memories())
        private set
    var busy by mutableStateOf(false)
        private set
    var status by mutableStateOf("LOCAL MODE · READY")
        private set
    var mcpStatus by mutableStateOf("Not connected")
        private set
    var mcpTools by mutableStateOf(emptyList<String>())
        private set
    var speechCue by mutableStateOf<SpeechCue?>(null)
        private set

    private var chatJob: Job? = null
    private var mcpJob: Job? = null
    private var speechSeq = 0L

    fun updateStatus(value: String) {
        status = value
    }

    fun reportSpeechError(message: String) {
        status = message
    }

    fun consumeSpeechCue() {
        speechCue = null
    }

    fun addMemory(value: String) {
        db.addMemory(value)
        memories = db.memories()
    }

    fun clearChat() {
        db.clearChat()
        messages = emptyList()
    }

    fun clearMemories() {
        db.clearMemories()
        memories = emptyList()
    }

    fun sendChat(prompt: String, apiKey: String, model: String) {
        val old = messages
        messages = old + ChatMessage("user", prompt)
        db.add("user", prompt)
        if (apiKey.isBlank()) {
            val reply = "AI provider is not configured. Open Settings and add your OpenRouter API key. Your conversation is saved on this device."
            messages = messages + ChatMessage("assistant", reply)
            db.add("assistant", reply)
            return
        }
        busy = true
        status = "SECURE REQUEST · OPENROUTER"
        chatJob = viewModelScope.launch {
            try {
                val reply = askOpenRouter(apiKey, model, old, prompt, memories)
                messages = messages + ChatMessage("assistant", reply)
                db.add("assistant", reply)
                speechSeq += 1
                speechCue = SpeechCue(speechSeq, reply)
                status = "CONNECTED · READY"
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProviderReplyException) {
                status = e.message ?: "Provider returned an error"
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val error = "Request failed: " + (e.message ?: "unknown error")
                messages = messages + ChatMessage("assistant", error)
                db.add("assistant", error)
                status = "REQUEST ERROR"
            } finally {
                busy = false
            }
        }
    }

    fun discoverMcpInvalidUrl() {
        mcpStatus = "Enter a valid HTTPS MCP endpoint"
    }

    fun discoverMcp(endpoint: String) {
        mcpJob?.cancel()
        mcpJob = viewModelScope.launch {
            mcpStatus = "Connecting and discovering tools…"
            try {
                mcpTools = discoverMcpTools(endpoint)
                mcpStatus = "Connected · ${mcpTools.size} tools discovered"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                mcpStatus = "MCP error: ${e.message ?: "connection failed"}"
            }
        }
    }

    override fun onCleared() {
        db.close()
        super.onCleared()
    }
}

data class SpeechCue(val id: Long, val text: String)

private class ActiveConnections {
    private val connections = CopyOnWriteArrayList<HttpURLConnection>()
    fun track(conn: HttpURLConnection) { connections.add(conn) }
    fun untrack(conn: HttpURLConnection) { connections.remove(conn) }
    fun disconnectAll() { connections.forEach { runCatching { it.disconnect() } } }
}

private suspend fun <T> withTrackedIo(block: (ActiveConnections) -> T): T = withContext(Dispatchers.IO) {
    val active = ActiveConnections()
    val job = currentCoroutineContext()[Job]
    val handle = job?.invokeOnCompletion { cause -> if (cause != null) active.disconnectAll() }
    try {
        block(active)
    } finally {
        handle?.dispose()
        active.disconnectAll()
    }
}

private fun openPost(url: String): HttpURLConnection {
    return (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        connectTimeout = 12000
        readTimeout = 20000
        doOutput = true
        setRequestProperty("Content-Type", "application/json")
        setRequestProperty("Accept", "application/json, text/event-stream")
    }
}

private fun readHttpBody(conn: HttpURLConnection, code: Int): String {
    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
    return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
}

private fun httpError(prefix: String, code: Int, raw: String): IllegalStateException {
    val detail = raw.trim().take(240)
    return IllegalStateException(if (detail.isEmpty()) "$prefix $code" else "$prefix $code: $detail")
}

private suspend fun discoverMcpTools(endpoint: String): List<String> = withTrackedIo { active ->
    try {
        discoverStreamableHttp(endpoint, active)
    } catch (e: CancellationException) {
        throw e
    } catch (e: StreamableHttpRejected) {
        try {
            discoverLegacySse(endpoint, active)
        } catch (legacy: CancellationException) {
            throw legacy
        } catch (legacy: Exception) {
            throw IllegalStateException(
                "This MCP server rejected Streamable HTTP (${e.message}). Legacy HTTP+SSE fallback also failed: ${legacy.message ?: "connection failed"}"
            )
        }
    }
}

private class StreamableHttpRejected(message: String) : Exception(message)

private fun discoverStreamableHttp(endpoint: String, active: ActiveConnections): List<String> {
    fun post(payload: JSONObject, session: String?, protocolVersion: String?): Triple<JSONObject?, String?, Int> {
        val conn = openPost(endpoint)
        active.track(conn)
        try {
            if (session != null) conn.setRequestProperty("MCP-Session-Id", session)
            if (protocolVersion != null) conn.setRequestProperty("MCP-Protocol-Version", protocolVersion)
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val raw = readHttpBody(conn, code)
            if ((code == 404 || code == 405) && payload.optString("method") == "initialize") {
                throw StreamableHttpRejected("MCP HTTP $code")
            }
            if (code !in 200..299) throw httpError("MCP HTTP", code, raw)
            val requestId = if (payload.has("id") && !payload.isNull("id")) payload.get("id") else null
            if (requestId == null) return Triple(null, conn.getHeaderField("Mcp-Session-Id"), code)
            val parsed = parseMcpResponse(raw, conn.contentType, requestId)
            return Triple(parsed, conn.getHeaderField("Mcp-Session-Id"), code)
        } finally {
            active.untrack(conn)
            conn.disconnect()
        }
    }

    val init = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize")
        .put(
            "params", JSONObject().put("protocolVersion", MCP_STREAMABLE_PROTOCOL).put("capabilities", JSONObject())
                .put("clientInfo", JSONObject().put("name", "NENIFIX JARVIS").put("version", "0.2.0"))
        )
    val (initialized, session, initCode) = post(init, null, null)
    if (initialized == null) throw IllegalStateException("MCP initialize returned HTTP $initCode with no JSON-RPC response")
    if (initialized.has("error")) throw IllegalStateException(initialized.getJSONObject("error").optString("message", "MCP initialize failed"))
    val negotiated = initialized.optJSONObject("result")?.optString("protocolVersion").orEmpty()
    if (negotiated.isBlank()) throw IllegalStateException("MCP server did not return a protocol version")
    val streamable = negotiated in MCP_STREAMABLE_VERSIONS || negotiated >= MCP_STREAMABLE_PROTOCOL
    if (!streamable) {
        throw IllegalStateException(
            "MCP server negotiated protocol $negotiated. This app requires Streamable HTTP protocol $MCP_STREAMABLE_PROTOCOL or later."
        )
    }
    val notification = JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized")
    try {
        post(notification, session, negotiated)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
    }
    val (listed, _, _) = post(
        JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/list").put("params", JSONObject()),
        session,
        negotiated
    )
    if (listed == null) throw IllegalStateException("MCP tools/list returned no JSON-RPC response")
    if (listed.has("error")) throw IllegalStateException(listed.getJSONObject("error").optString("message", "MCP tools/list failed"))
    return toolNames(listed)
}

private fun discoverLegacySse(endpoint: String, active: ActiveConnections): List<String> {
    val getConn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 12000
        readTimeout = 20000
        setRequestProperty("Accept", "text/event-stream")
    }
    active.track(getConn)
    try {
        val code = getConn.responseCode
        val contentType = getConn.contentType.orEmpty()
        if (code !in 200..299) {
            val raw = readHttpBody(getConn, code)
            throw httpError("Legacy MCP SSE HTTP", code, raw)
        }
        if (!contentType.contains("text/event-stream", ignoreCase = true) && contentType.isNotBlank()) {
            throw IllegalStateException("Legacy MCP GET did not return an SSE stream")
        }
        val reader = (getConn.inputStream ?: throw IllegalStateException("Legacy MCP SSE stream was empty"))
            .bufferedReader(Charsets.UTF_8)
        val messageUrl = waitForLegacyEndpoint(reader, endpoint)
        fun post(payload: JSONObject) {
            val conn = openPost(messageUrl)
            active.track(conn)
            try {
                conn.setRequestProperty("Accept", "application/json, text/event-stream")
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val postCode = conn.responseCode
                val raw = readHttpBody(conn, postCode)
                if (postCode !in 200..299) throw httpError("Legacy MCP HTTP", postCode, raw)
            } finally {
                active.untrack(conn)
                conn.disconnect()
            }
        }
        val init = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize")
            .put(
                "params", JSONObject().put("protocolVersion", MCP_LEGACY_PROTOCOL).put("capabilities", JSONObject())
                    .put("clientInfo", JSONObject().put("name", "NENIFIX JARVIS").put("version", "0.2.0"))
            )
        post(init)
        val initialized = waitForRpc(reader, 1)
        if (initialized.has("error")) throw IllegalStateException(initialized.getJSONObject("error").optString("message", "MCP initialize failed"))
        val negotiated = initialized.optJSONObject("result")?.optString("protocolVersion").orEmpty()
        if (negotiated.isNotBlank() && negotiated != MCP_LEGACY_PROTOCOL && negotiated >= MCP_STREAMABLE_PROTOCOL) {
            throw IllegalStateException("Legacy MCP server negotiated unexpected protocol $negotiated")
        }
        try {
            post(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        post(JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/list").put("params", JSONObject()))
        val listed = waitForRpc(reader, 2)
        if (listed.has("error")) throw IllegalStateException(listed.getJSONObject("error").optString("message", "MCP tools/list failed"))
        return toolNames(listed)
    } finally {
        active.untrack(getConn)
        getConn.disconnect()
    }
}

private fun waitForLegacyEndpoint(reader: BufferedReader, base: String): String {
    while (true) {
        val event = readSseEvent(reader) ?: throw IllegalStateException("Legacy MCP SSE stream ended before an endpoint event")
        if (event.data.isBlank()) continue
        if (event.event == null || event.event == "endpoint" || event.event == "message") {
            val data = event.data.trim()
            if (event.event == "endpoint" || data.startsWith("/") || data.startsWith("http://") || data.startsWith("https://")) {
                return URL(URL(base), data).toString()
            }
        }
    }
}

private fun waitForRpc(reader: BufferedReader, requestId: Any): JSONObject {
    while (true) {
        val event = readSseEvent(reader) ?: throw IllegalStateException("Legacy MCP SSE stream ended before the JSON-RPC response")
        if (event.data.isBlank()) continue
        findRpcResponse(event.data, requestId)?.let { return it }
    }
}

private data class SseEvent(val event: String?, val data: String)

private fun readSseEvent(reader: BufferedReader): SseEvent? {
    var eventName: String? = null
    val dataLines = mutableListOf<String>()
    while (true) {
        val line = reader.readLine() ?: return if (eventName == null && dataLines.isEmpty()) null else SseEvent(eventName, dataLines.joinToString("\n"))
        val trimmedEnd = line.removeSuffix("\r")
        when {
            trimmedEnd.isEmpty() -> {
                if (eventName != null || dataLines.isNotEmpty()) return SseEvent(eventName, dataLines.joinToString("\n"))
            }
            trimmedEnd.startsWith(":") -> {}
            trimmedEnd.startsWith("event:") -> eventName = sseFieldValue(trimmedEnd, "event:")
            trimmedEnd.startsWith("data:") -> dataLines.add(sseFieldValue(trimmedEnd, "data:"))
        }
    }
}

private fun parseSseEvents(raw: String): List<SseEvent> {
    val events = mutableListOf<SseEvent>()
    var eventName: String? = null
    val dataLines = mutableListOf<String>()
    fun flush() {
        if (eventName != null || dataLines.isNotEmpty()) events.add(SseEvent(eventName, dataLines.joinToString("\n")))
        eventName = null
        dataLines.clear()
    }
    raw.split('\n').forEach { line ->
        val trimmedEnd = line.removeSuffix("\r")
        when {
            trimmedEnd.isEmpty() -> flush()
            trimmedEnd.startsWith(":") -> {}
            trimmedEnd.startsWith("event:") -> eventName = sseFieldValue(trimmedEnd, "event:")
            trimmedEnd.startsWith("data:") -> dataLines.add(sseFieldValue(trimmedEnd, "data:"))
        }
    }
    flush()
    return events
}

private fun sseFieldValue(line: String, prefix: String): String {
    var value = line.removePrefix(prefix)
    if (value.startsWith(" ")) value = value.substring(1)
    return value
}

private fun parseMcpResponse(raw: String, contentType: String?, requestId: Any): JSONObject {
    val looksLikeSse = contentType?.contains("text/event-stream", ignoreCase = true) == true ||
        raw.lineSequence().any { val line = it.removeSuffix("\r"); line.startsWith("data:") || line.startsWith("event:") }
    if (looksLikeSse) {
        for (event in parseSseEvents(raw)) {
            if (event.data.isBlank()) continue
            findRpcResponse(event.data, requestId)?.let { return it }
        }
        throw IllegalStateException("MCP SSE stream did not include a JSON-RPC response for id $requestId")
    }
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) throw IllegalStateException("MCP response body was empty")
    findRpcResponse(trimmed, requestId)?.let { return it }
    throw IllegalStateException("MCP response did not include a JSON-RPC result for id $requestId")
}

private fun findRpcResponse(payload: String, requestId: Any): JSONObject? {
    val trimmed = payload.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("[")) {
        val batch = JSONArray(trimmed)
        for (i in 0 until batch.length()) {
            val item = batch.optJSONObject(i) ?: continue
            matchRpcResponse(item, requestId)?.let { return it }
        }
        return null
    }
    return matchRpcResponse(JSONObject(trimmed), requestId)
}

private fun matchRpcResponse(obj: JSONObject, requestId: Any): JSONObject? {
    if (!obj.has("id") || obj.isNull("id")) return null
    if (obj.has("method") && !obj.has("result") && !obj.has("error")) return null
    return if (idsMatch(obj.get("id"), requestId)) obj else null
}

private fun idsMatch(left: Any, right: Any): Boolean {
    if (left == right) return true
    return left.toString() == right.toString()
}

private fun toolNames(listed: JSONObject): List<String> {
    val tools = listed.optJSONObject("result")?.optJSONArray("tools") ?: JSONArray()
    return (0 until tools.length()).mapNotNull { i -> tools.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() } }
}

private suspend fun askOpenRouter(apiKey: String, model: String, history: List<ChatMessage>, prompt: String, memories: List<String>): String = withTrackedIo { active ->
    val conn = (URL("https://openrouter.ai/api/v1/chat/completions").openConnection() as HttpURLConnection)
    active.track(conn)
    try {
        conn.requestMethod = "POST"
        conn.connectTimeout = 20000
        conn.readTimeout = 60000
        conn.doOutput = true
        conn.setRequestProperty("Authorization", "Bearer $apiKey")
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("HTTP-Referer", "https://nenifix.com")
        conn.setRequestProperty("X-Title", "NENIFIX JARVIS Android")
        val memoryContext = if (memories.isEmpty()) "" else "\nUser-approved long-term memory:\n" + memories.take(30).joinToString("\n- ", prefix = "- ")
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", "You are JARVIS, a precise, helpful personal assistant running in the user's Android phone. Be clear about actions you cannot perform. Never claim to have performed a phone action unless the Android app confirms it." + memoryContext))
        history.takeLast(24).forEach { messages.put(JSONObject().put("role", it.role).put("content", it.content)) }
        messages.put(JSONObject().put("role", "user").put("content", prompt))
        val body = JSONObject().put("model", model).put("messages", messages).put("temperature", 0.6)
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val raw = readHttpBody(conn, code)
        if (code !in 200..299) throw IllegalStateException("Provider error $code: " + (try { JSONObject(raw).optString("error") } catch (_: Exception) { raw.take(300) }))
        parseOpenRouterSuccess(raw)
    } finally {
        active.untrack(conn)
        conn.disconnect()
    }
}

private fun parseOpenRouterSuccess(raw: String): String {
    val json = try {
        JSONObject(raw)
    } catch (_: Exception) {
        throw IllegalStateException("Provider returned invalid JSON")
    }
    providerErrorMessage(json)?.let { throw ProviderReplyException(it) }
    val choices = json.optJSONArray("choices")
    if (choices == null || choices.length() == 0) {
        throw ProviderReplyException("Provider returned no choices")
    }
    val choice = choices.optJSONObject(0) ?: throw ProviderReplyException("Provider returned no choices")
    val message = choice.optJSONObject("message")
    val text = message?.let { extractAssistantText(it) }
    if (!text.isNullOrBlank()) return text
    val finish = choice.optString("finish_reason").takeIf { it.isNotBlank() && it != "null" }
        ?: choice.opt("finish_reason")?.takeUnless { it == JSONObject.NULL }?.toString()
    val reason = if (finish.isNullOrBlank()) "no text content" else "finish_reason: $finish"
    throw IllegalStateException("The model returned no usable text ($reason)")
}

private fun providerErrorMessage(json: JSONObject): String? {
    if (!json.has("error") || json.isNull("error")) return null
    return when (val error = json.opt("error")) {
        is JSONObject -> error.optString("message").takeIf { it.isNotBlank() && it != "null" }
            ?: error.optString("code").takeIf { it.isNotBlank() }
            ?: "Provider returned an error"
        is String -> error.takeIf { it.isNotBlank() && it != "null" } ?: "Provider returned an error"
        else -> "Provider returned an error"
    }
}

private fun extractAssistantText(message: JSONObject): String? {
    if (!message.has("content") || message.isNull("content")) return null
    return when (val content = message.opt("content")) {
        is String -> content.takeIf { it.isNotBlank() }
        is JSONArray -> joinTextParts(content).takeIf { it.isNotBlank() }
        else -> null
    }
}

private fun joinTextParts(parts: JSONArray): String {
    val texts = mutableListOf<String>()
    for (i in 0 until parts.length()) {
        when (val part = parts.opt(i)) {
            is String -> if (part.isNotBlank()) texts.add(part)
            is JSONObject -> {
                if (part.isNull("text")) continue
                val type = part.optString("type")
                if (type.isBlank() || type == "text" || type == "output_text") {
                    val text = part.optString("text")
                    if (text.isNotBlank() && text != "null") texts.add(text)
                }
            }
        }
    }
    return texts.joinToString("")
}
