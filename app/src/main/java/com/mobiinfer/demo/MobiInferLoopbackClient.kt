package com.mobiinfer.demo

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.nio.charset.StandardCharsets

/** Private loopback-only OpenAI SSE transport used by MobiInfer's native MoE server. */
internal object MobiInferLoopbackClient {
    private const val HOST = "127.0.0.1"
    private const val PATH = "/v1/chat/completions"
    private const val MAX_EVENT_CHARS = 4 * 1024 * 1024
    private const val MAX_ERROR_BYTES = 8 * 1024

    data class Message(val role: String, val content: String, val imageDataUris: List<String> = emptyList())
    data class Sampling(
        val temperature: Float, val topK: Int, val topP: Float, val minP: Float,
        val repeatPenalty: Float, val repeatLastN: Int, val presencePenalty: Float,
        val frequencyPenalty: Float, val seed: Int,
    )
    data class Request(
        val model: String, val messages: List<Message>, val maxTokens: Int,
        val enableThinking: Boolean, val sampling: Sampling,
    )
    data class ToolCall(val id: String, val name: String, val arguments: String)
    data class Completion(val finishReason: String?, val toolCalls: List<ToolCall>)

    sealed interface Event {
        data class PrefillProgress(val processed: Int, val total: Int, val cached: Int, val timeMs: Long) : Event
        data class ReasoningDelta(val text: String) : Event
        data class ContentDelta(val text: String) : Event
        data class ToolCallDelta(val index: Int, val name: String?, val arguments: String?) : Event
        data class Completed(val result: Completion) : Event
    }

    class LocalServerException(val statusCode: Int, val body: String) :
        IOException("MobiInfer loopback HTTP " + statusCode + ": " + body.take(240)) {
        val isContextOverflow: Boolean
            get() = statusCode == 400 &&
                (body.contains("exceed_context_size_error", true) || body.contains("context_length_exceeded", true))
    }

    fun buildUrl(port: Int): URL {
        require(port in 1024..65535) { "Loopback port is outside the permitted range" }
        return URL("http", HOST, port, PATH)
    }

    fun serialize(request: Request): String {
        val root = JsonObject()
        root.addProperty("model", request.model)
        root.addProperty("stream", true)
        root.addProperty("mobi_progress", true)
        root.add("stream_options", JsonObject().apply { addProperty("include_usage", true) })
        val messages = JsonArray()
        request.messages.forEach { message ->
            val item = JsonObject()
            item.addProperty("role", message.role)
            if (message.imageDataUris.isEmpty()) item.addProperty("content", message.content)
            else {
                val parts = JsonArray()
                message.imageDataUris.forEach { uri ->
                    parts.add(JsonObject().apply {
                        addProperty("type", "image_url")
                        add("image_url", JsonObject().apply { addProperty("url", uri) })
                    })
                }
                parts.add(JsonObject().apply { addProperty("type", "text"); addProperty("text", message.content) })
                item.add("content", parts)
            }
            messages.add(item)
        }
        root.add("messages", messages)
        if (request.maxTokens > 0) root.addProperty("max_tokens", request.maxTokens)
        root.add("chat_template_kwargs", JsonObject().apply { addProperty("enable_thinking", request.enableThinking) })
        val sample = request.sampling
        if (sample.temperature.isFinite()) root.addProperty("temperature", sample.temperature)
        root.addProperty("top_k", sample.topK.coerceAtLeast(0))
        if (sample.topP.isFinite()) root.addProperty("top_p", sample.topP)
        if (sample.minP.isFinite()) root.addProperty("min_p", sample.minP)
        if (sample.repeatPenalty.isFinite()) root.addProperty("repeat_penalty", sample.repeatPenalty)
        root.addProperty("repeat_last_n", sample.repeatLastN.coerceAtLeast(0))
        if (sample.presencePenalty.isFinite()) root.addProperty("presence_penalty", sample.presencePenalty)
        if (sample.frequencyPenalty.isFinite()) root.addProperty("frequency_penalty", sample.frequencyPenalty)
        if (sample.seed >= 0) root.addProperty("seed", sample.seed)
        return Gson().toJson(root)
    }

    suspend fun stream(port: Int, token: String, request: Request, onEvent: suspend (Event) -> Unit): Completion =
        withContext(Dispatchers.IO) {
            require(!token.contains('\r') && !token.contains('\n')) { "Invalid loopback authorization token" }
            val connection = (buildUrl(port).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = 3_000
                readTimeout = 120_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("X-MobiInfer-Client", "app")
                setRequestProperty("Authorization", "Bearer " + token)
            }
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) connection.disconnect()
            }
            try {
                currentCoroutineContext().ensureActive()
                connection.outputStream.use { it.write(serialize(request).toByteArray(StandardCharsets.UTF_8)) }
                val code = connection.responseCode
                if (code !in 200..299) throw LocalServerException(code, readBounded(connection.errorStream, MAX_ERROR_BYTES))
                connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { parseSse(it, onEvent) }
            } finally {
                cancelHandle?.dispose()
                connection.disconnect()
            }
        }

    internal suspend fun parseSse(reader: BufferedReader, onEvent: suspend (Event) -> Unit): Completion {
        val data = StringBuilder()
        val calls = linkedMapOf<Int, ToolAccumulator>()
        var eventType = ""
        var finishReason: String? = null
        var done = false

        suspend fun flushEvent() {
            if (data.length == 0) { eventType = ""; return }
            val payload = data.toString().trim()
            data.setLength(0)
            val currentType = eventType
            eventType = ""
            if (payload.isEmpty()) return
            if (payload == "[DONE]") { done = true; return }
            val root = try { JsonParser.parseString(payload).asJsonObject }
                catch (t: Throwable) { throw IOException("Malformed MobiInfer SSE event", t) }
            val error = root.objectValue("error")
            if (error != null) {
                val type = error.stringValue("type")
                val code = error.intValue("code", if (type == "exceed_context_size_error") 400 else 500)
                throw LocalServerException(code, payload)
            }
            if (currentType == "error") throw LocalServerException(500, payload)
            val progress = root.objectValue("prompt_progress") ?: root.objectValue("mobi_progress")
            if (progress != null) {
                val total = progress.intValue("total", 0)
                if (total > 0) onEvent(Event.PrefillProgress(
                    progress.intValue("processed", 0), total,
                    progress.intValue("cache", 0), progress.longValue("time_ms", 0L),
                ))
            }
            val choice = root.arrayValue("choices")?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return
            choice.stringValue("finish_reason")?.let { finishReason = it }
            val delta = choice.objectValue("delta") ?: return
            delta.stringValue("reasoning_content")?.takeIf { it.isNotEmpty() }?.let { onEvent(Event.ReasoningDelta(it)) }
            delta.stringValue("content")?.takeIf { it.isNotEmpty() }?.let { onEvent(Event.ContentDelta(it)) }
            delta.arrayValue("tool_calls")?.forEach { raw ->
                if (!raw.isJsonObject) return@forEach
                val call = raw.asJsonObject
                val index = call.intValue("index", 0)
                val function = call.objectValue("function")
                val accumulator = calls.getOrPut(index) { ToolAccumulator() }
                call.stringValue("id")?.let { accumulator.id = it }
                function?.stringValue("name")?.let { accumulator.name = it }
                function?.stringValue("arguments")?.let { accumulator.arguments.append(it) }
                onEvent(Event.ToolCallDelta(index, function?.stringValue("name"), function?.stringValue("arguments")))
            }
        }

        while (true) {
            currentCoroutineContext().ensureActive()
            val line = reader.readLine() ?: break
            if (line.isEmpty()) {
                flushEvent()
                if (done) break
            } else if (!line.startsWith(":")) {
                if (line.startsWith("event:")) eventType = line.substringAfter(':').trim()
                else if (line.startsWith("data:")) {
                    val value = line.substringAfter(':').removePrefix(" ")
                    if (data.length + value.length + 1 > MAX_EVENT_CHARS) throw IOException("MobiInfer SSE event exceeded the safety limit")
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(value)
                }
            }
        }
        if (!done) flushEvent()
        val completion = Completion(
            finishReason,
            calls.entries.sortedBy { it.key }.map { (index, acc) ->
                ToolCall(acc.id.ifBlank { "call_" + index }, acc.name, acc.arguments.toString())
            },
        )
        onEvent(Event.Completed(completion))
        return completion
    }

    private class ToolAccumulator {
        var id = ""
        var name = ""
        val arguments = StringBuilder()
    }

    private fun JsonObject.stringValue(name: String): String? =
        get(name)?.takeUnless { it.isJsonNull || !it.isJsonPrimitive || !it.asJsonPrimitive.isString }?.asString
    private fun JsonObject.intValue(name: String, fallback: Int): Int =
        get(name)?.takeUnless { it.isJsonNull }?.let { runCatching { it.asInt }.getOrNull() } ?: fallback
    private fun JsonObject.longValue(name: String, fallback: Long): Long =
        get(name)?.takeUnless { it.isJsonNull }?.let { runCatching { it.asLong }.getOrNull() } ?: fallback
    private fun JsonObject.objectValue(name: String): JsonObject? = get(name)?.takeIf { it.isJsonObject }?.asJsonObject
    private fun JsonObject.arrayValue(name: String): JsonArray? = get(name)?.takeIf { it.isJsonArray }?.asJsonArray

    private fun readBounded(stream: java.io.InputStream?, limit: Int): String {
        if (stream == null) return ""
        return stream.use { input ->
            val output = ByteArrayOutputStream(minOf(limit, 1024))
            val buffer = ByteArray(1024)
            var remaining = limit
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (count <= 0) break
                output.write(buffer, 0, count)
                remaining -= count
            }
            String(output.toByteArray(), StandardCharsets.UTF_8)
        }
    }
}
