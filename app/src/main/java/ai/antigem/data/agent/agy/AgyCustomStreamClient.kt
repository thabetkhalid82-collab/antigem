package ai.antigem.data.agent.agy

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

object AgyCustomStreamClient {

    data class StreamEvent(
        val content: String = "",
        val thinkingContent: String = "",
        val isDone: Boolean = false,
        val error: String? = null,
        val model: String? = null,
        val finishReason: String? = null,
        val toolCalls: List<PendingToolCall> = emptyList()
    )

    data class PendingToolCall(val id: String, val name: String, val arguments: String)

    data class ChatMessage(
        val role: String,
        val content: String,
        val toolCallId: String? = null,
        val toolCalls: List<PendingToolCall>? = null
    )

    fun streamChat(
        messages: List<ChatMessage>,
        model: String,
        temperature: Float = 0.7f,
        maxTokens: Int = 4096,
        tools: JSONArray? = null
    ): Flow<StreamEvent> = flow {
        val provider = AgyCustomProvider.state.value
        val url = AgyCustomProvider.chatUrl()
        val conn = try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000; readTimeout = 300_000; requestMethod = "POST"; doOutput = true
                setRequestProperty("Content-Type", "application/json"); setRequestProperty("Accept", "text/event-stream")
                if (provider.apiKey.isNotBlank()) {
                    when (provider.protocol) {
                        AgyCustomProvider.Protocol.ANTHROPIC -> { setRequestProperty("x-api-key", provider.apiKey); setRequestProperty("anthropic-version", "2023-06-01") }
                        else -> setRequestProperty("Authorization", "Bearer ${provider.apiKey}")
                    }
                }
            }
        } catch (e: Exception) { emit(StreamEvent(error = "Connection failed: ${e.message}")); return@flow }
        try {
            val body = when (provider.protocol) {
                AgyCustomProvider.Protocol.ANTHROPIC -> buildAnthropicBody(messages, model, maxTokens, temperature, tools)
                else -> buildOpenAIBody(messages, model, maxTokens, temperature, tools)
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()); it.flush() }
            if (conn.responseCode != 200) {
                val errBody = try { conn.errorStream?.bufferedReader()?.readText()?.take(500) ?: "HTTP ${conn.responseCode}" } catch (_: Exception) { "HTTP ${conn.responseCode}" }
                emit(StreamEvent(error = "Server error (${conn.responseCode}): $errBody")); return@flow
            }
            val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
            when (provider.protocol) {
                AgyCustomProvider.Protocol.ANTHROPIC -> parseAnthropicStream(reader) { emit(it) }
                else -> parseOpenAIStream(reader) { emit(it) }
            }
            reader.close(); emit(StreamEvent(isDone = true))
        } catch (e: Exception) { emit(StreamEvent(error = "Stream error: ${e.message}")) } finally { conn.disconnect() }
    }.flowOn(Dispatchers.IO)

    private fun buildOpenAIBody(messages: List<ChatMessage>, model: String, maxTokens: Int, temperature: Float, tools: JSONArray?): JSONObject {
        val msgsArray = JSONArray()
        messages.forEach { msg ->
            val obj = JSONObject()
            obj.put("role", msg.role)
            if (msg.role == "tool") { obj.put("content", msg.content); obj.put("tool_call_id", msg.toolCallId ?: "") }
            else obj.put("content", msg.content)
            if (msg.role == "assistant" && msg.toolCalls != null && msg.toolCalls.isNotEmpty()) {
                val tcArray = JSONArray()
                msg.toolCalls.forEach { tc ->
                    tcArray.put(JSONObject().apply { put("id", tc.id); put("type", "function"); put("function", JSONObject().apply { put("name", tc.name); put("arguments", tc.arguments) }) })
                }
                obj.put("tool_calls", tcArray)
                if (msg.content.isBlank()) obj.put("content", JSONObject.NULL)
            }
            msgsArray.put(obj)
        }
        return JSONObject().apply {
            put("model", model); put("messages", msgsArray); put("stream", true); put("temperature", temperature.toDouble()); put("max_tokens", maxTokens)
            if (tools != null && tools.length() > 0) { put("tools", tools); put("tool_choice", "auto") }
        }
    }

    private fun buildAnthropicBody(messages: List<ChatMessage>, model: String, maxTokens: Int, temperature: Float, tools: JSONArray?): JSONObject {
        val systemMsg = messages.firstOrNull { it.role == "system" }?.content
        val chatMessages = messages.filter { it.role != "system" }
        val msgsArray = JSONArray()
        chatMessages.forEach { msgsArray.put(JSONObject().apply { put("role", it.role); put("content", it.content) }) }
        return JSONObject().apply {
            put("model", model); put("messages", msgsArray); put("max_tokens", maxTokens); put("stream", true); put("temperature", temperature.toDouble())
            if (!systemMsg.isNullOrBlank()) put("system", systemMsg)
            if (tools != null && tools.length() > 0) {
                val at = JSONArray()
                for (i in 0 until tools.length()) { val t = tools.getJSONObject(i); val f = t.optJSONObject("function") ?: continue; at.put(JSONObject().apply { put("name", f.optString("name")); put("description", f.optString("description")); put("input_schema", f.optJSONObject("parameters") ?: JSONObject().put("type", "object")) }) }
                put("tools", at)
            }
        }
    }

    private suspend fun parseOpenAIStream(reader: BufferedReader, emit: suspend (StreamEvent) -> Unit) {
        val tcAccum = mutableMapOf<Int, StringBuilder>(); val tcNames = mutableMapOf<Int, String>(); val tcIds = mutableMapOf<Int, String>()
        var line: String?
        while (reader.readLine().also { line = it } != null) {
            val l = line ?: continue; if (!l.startsWith("data: ")) continue
            val data = l.removePrefix("data: ").trim(); if (data == "[DONE]") return
            try {
                val json = JSONObject(data); val choices = json.optJSONArray("choices") ?: continue
                if (choices.length() == 0) continue; val choice = choices.getJSONObject(0)
                val delta = choice.optJSONObject("delta") ?: continue
                val content = delta.optString("content", ""); val reasoning = delta.optString("reasoning_content", "").ifBlank { delta.optString("reasoning", "") }
                val finishReason = choice.optString("finish_reason", null); val model = json.optString("model", null)
                val tcDelta = delta.optJSONArray("tool_calls")
                if (tcDelta != null) for (i in 0 until tcDelta.length()) {
                    val tc = tcDelta.getJSONObject(i); val idx = tc.optInt("index", i); val func = tc.optJSONObject("function")
                    if (func != null) { val n = func.optString("name", ""); val a = func.optString("arguments", ""); if (n.isNotBlank()) tcNames[idx] = (tcNames[idx] ?: "") + n; if (a.isNotBlank()) tcAccum.getOrPut(idx) { StringBuilder() }.append(a) }
                    val id = tc.optString("id", ""); if (id.isNotBlank()) tcIds[idx] = id
                }
                if (content.isNotEmpty() || reasoning.isNotEmpty()) emit(StreamEvent(content = content, thinkingContent = reasoning, model = model))
                if (finishReason != null) {
                    if (finishReason == "tool_calls" && tcNames.isNotEmpty()) {
                        val parsed = tcNames.keys.sorted().mapNotNull { idx -> val name = tcNames[idx] ?: return@mapNotNull null; PendingToolCall(id = tcIds[idx] ?: "call_$idx", name = name, arguments = tcAccum[idx]?.toString() ?: "{}") }
                        emit(StreamEvent(finishReason = "tool_calls", toolCalls = parsed, model = model))
                    } else emit(StreamEvent(finishReason = finishReason, model = model))
                    return
                }
            } catch (_: Exception) {}
        }
    }

    private suspend fun parseAnthropicStream(reader: BufferedReader, emit: suspend (StreamEvent) -> Unit) {
        var line: String?; val toolCalls = mutableListOf<PendingToolCall>(); var curId = ""; var curName = ""; var curArgs = StringBuilder()
        while (reader.readLine().also { line = it } != null) {
            val l = line ?: continue
            if (l.startsWith("data: ")) {
                val data = l.removePrefix("data: ").trim()
                try {
                    val json = JSONObject(data); val type = json.optString("type", "")
                    when (type) {
                        "content_block_start" -> { val b = json.optJSONObject("content_block"); if (b?.optString("type") == "tool_use") { curId = b.optString("id", ""); curName = b.optString("name", ""); curArgs = StringBuilder() } }
                        "content_block_delta" -> { val d = json.optJSONObject("delta") ?: continue; when (d.optString("type", "")) { "text_delta" -> { val t = d.optString("text", ""); if (t.isNotEmpty()) emit(StreamEvent(content = t)) }; "thinking_delta" -> { val t = d.optString("thinking", ""); if (t.isNotEmpty()) emit(StreamEvent(thinkingContent = t)) }; "input_json_delta" -> curArgs.append(d.optString("partial_json", "")) } }
                        "content_block_stop" -> { if (curName.isNotBlank()) { toolCalls.add(PendingToolCall(id = curId, name = curName, arguments = curArgs.toString())); curName = ""; curId = ""; curArgs = StringBuilder() } }
                        "message_delta" -> { val sr = json.optJSONObject("delta")?.optString("stop_reason", null); if (sr == "tool_use" && toolCalls.isNotEmpty()) emit(StreamEvent(finishReason = "tool_calls", toolCalls = toolCalls)) else if (sr != null) emit(StreamEvent(finishReason = sr)) }
                        "message_stop" -> return
                    }
                } catch (_: Exception) {}
            }
        }
    }
}
