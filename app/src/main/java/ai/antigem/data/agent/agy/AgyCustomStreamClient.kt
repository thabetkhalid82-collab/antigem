package ai.antigem.data.agent.agy

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

/**
 * OpenAI-compatible and Anthropic-compatible streaming client for Antigravity custom provider.
 * Reuses SSE (Server-Sent Events) parsing to stream chat completions from local or remote endpoints
 * like FreeLLMAPI (localhost:3001), Ollama, LM Studio, vLLM, LiteLLM, etc.
 */
object AgyCustomStreamClient {

    data class StreamEvent(
        val content: String = "",
        val thinkingContent: String = "",
        val isDone: Boolean = false,
        val error: String? = null,
        val model: String? = null,
        val finishReason: String? = null
    )

    data class ChatMessage(
        val role: String,
        val content: String
    )

    /**
     * Streams a chat completion from the configured custom provider endpoint.
     * Supports both OpenAI-compatible (POST /chat/completions) and Anthropic-compatible (POST /messages) formats.
     */
    fun streamChat(
        messages: List<ChatMessage>,
        model: String,
        temperature: Float = 0.7f,
        maxTokens: Int = 4096
    ): Flow<StreamEvent> = flow {
        val provider = AgyCustomProvider.state.value
        val url = AgyCustomProvider.chatUrl()
        val conn = try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000
                readTimeout = 300_000 // 5 minutes for long generations
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "text/event-stream")
                if (provider.apiKey.isNotBlank()) {
                    when (provider.protocol) {
                        AgyCustomProvider.Protocol.ANTHROPIC -> {
                            setRequestProperty("x-api-key", provider.apiKey)
                            setRequestProperty("anthropic-version", "2023-06-01")
                        }
                        else -> {
                            setRequestProperty("Authorization", "Bearer ${provider.apiKey}")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            emit(StreamEvent(error = "Connection failed: ${e.message}"))
            return@flow
        }

        try {
            // Build request body
            val body = when (provider.protocol) {
                AgyCustomProvider.Protocol.ANTHROPIC -> buildAnthropicBody(messages, model, maxTokens, temperature)
                else -> buildOpenAIBody(messages, model, maxTokens, temperature)
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(body.toString())
                writer.flush()
            }

            val responseCode = conn.responseCode
            if (responseCode != 200) {
                val errBody = try {
                    conn.errorStream?.bufferedReader()?.readText()?.take(500) ?: "HTTP $responseCode"
                } catch (_: Exception) { "HTTP $responseCode" }
                emit(StreamEvent(error = "Server error ($responseCode): $errBody"))
                return@flow
            }

            val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
            when (provider.protocol) {
                AgyCustomProvider.Protocol.ANTHROPIC -> parseAnthropicStream(reader) { emit(it) }
                else -> parseOpenAIStream(reader) { emit(it) }
            }
            reader.close()
            emit(StreamEvent(isDone = true))
        } catch (e: Exception) {
            if (coroutineContext.isActive) {
                emit(StreamEvent(error = "Stream error: ${e.message}"))
            }
        } finally {
            conn.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    private fun buildOpenAIBody(
        messages: List<ChatMessage>,
        model: String,
        maxTokens: Int,
        temperature: Float
    ): JSONObject {
        val msgsArray = JSONArray()
        messages.forEach { msg ->
            msgsArray.put(JSONObject().apply {
                put("role", msg.role)
                put("content", msg.content)
            })
        }
        return JSONObject().apply {
            put("model", model)
            put("messages", msgsArray)
            put("stream", true)
            put("temperature", temperature.toDouble())
            put("max_tokens", maxTokens)
        }
    }

    private fun buildAnthropicBody(
        messages: List<ChatMessage>,
        model: String,
        maxTokens: Int,
        temperature: Float
    ): JSONObject {
        // Extract system message
        val systemMsg = messages.firstOrNull { it.role == "system" }?.content
        val chatMessages = messages.filter { it.role != "system" }
        val msgsArray = JSONArray()
        chatMessages.forEach { msg ->
            msgsArray.put(JSONObject().apply {
                put("role", msg.role)
                put("content", msg.content)
            })
        }
        return JSONObject().apply {
            put("model", model)
            put("messages", msgsArray)
            put("max_tokens", maxTokens)
            put("stream", true)
            put("temperature", temperature.toDouble())
            if (!systemMsg.isNullOrBlank()) {
                put("system", systemMsg)
            }
        }
    }

    /**
     * Parses OpenAI-compatible SSE stream:
     * data: {"choices":[{"delta":{"content":"..."}}]}
     * data: [DONE]
     */
    private suspend fun parseOpenAIStream(
        reader: BufferedReader,
        emit: suspend (StreamEvent) -> Unit
    ) {
        var line: String?
        while (reader.readLine().also { line = it } != null) {
            val l = line ?: continue
            if (!l.startsWith("data: ")) continue
            val data = l.removePrefix("data: ").trim()
            if (data == "[DONE]") {
                return
            }
            try {
                val json = JSONObject(data)
                val choices = json.optJSONArray("choices") ?: continue
                if (choices.length() == 0) continue
                val choice = choices.getJSONObject(0)
                val delta = choice.optJSONObject("delta") ?: continue
                val content = delta.optString("content", "")
                val reasoning = delta.optString("reasoning_content", "")
                    .ifBlank { delta.optString("reasoning", "") }
                val finishReason = choice.optString("finish_reason", null)
                val model = json.optString("model", null)
                if (content.isNotEmpty() || reasoning.isNotEmpty() || finishReason != null) {
                    emit(StreamEvent(
                        content = content,
                        thinkingContent = reasoning,
                        model = model,
                        finishReason = finishReason
                    ))
                }
            } catch (_: Exception) {
                // Skip malformed JSON lines
            }
        }
    }

    /**
     * Parses Anthropic-compatible SSE stream:
     * event: content_block_delta
     * data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"..."}}
     * event: message_stop
     */
    private suspend fun parseAnthropicStream(
        reader: BufferedReader,
        emit: suspend (StreamEvent) -> Unit
    ) {
        var line: String?
        var currentEvent = ""
        while (reader.readLine().also { line = it } != null) {
            val l = line ?: continue
            when {
                l.startsWith("event: ") -> {
                    currentEvent = l.removePrefix("event: ").trim()
                }
                l.startsWith("data: ") -> {
                    val data = l.removePrefix("data: ").trim()
                    try {
                        val json = JSONObject(data)
                        val type = json.optString("type", "")
                        when (type) {
                            "content_block_delta" -> {
                                val delta = json.optJSONObject("delta") ?: continue
                                val deltaType = delta.optString("type", "")
                                when (deltaType) {
                                    "text_delta" -> {
                                        val text = delta.optString("text", "")
                                        if (text.isNotEmpty()) emit(StreamEvent(content = text))
                                    }
                                    "thinking_delta" -> {
                                        val thinking = delta.optString("thinking", "")
                                        if (thinking.isNotEmpty()) emit(StreamEvent(thinkingContent = thinking))
                                    }
                                }
                            }
                            "message_delta" -> {
                                val delta = json.optJSONObject("delta")
                                val stopReason = delta?.optString("stop_reason", null)
                                val model = json.optJSONObject("message")?.optString("model", null)
                                if (stopReason != null) {
                                    emit(StreamEvent(finishReason = stopReason, model = model))
                                }
                            }
                            "message_stop" -> return
                        }
                    } catch (_: Exception) {
                        // Skip malformed
                    }
                }
                l.isEmpty() -> currentEvent = ""
            }
        }
    }

    /**
     * Non-streaming call for simple request/response (used for model fetching, health checks, etc.)
     */
    suspend fun chatSync(
        messages: List<ChatMessage>,
        model: String,
        temperature: Float = 0.7f,
        maxTokens: Int = 1024
    ): Result<String> {
        val provider = AgyCustomProvider.state.value
        val url = AgyCustomProvider.chatUrl()
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            if (provider.apiKey.isNotBlank()) {
                when (provider.protocol) {
                    AgyCustomProvider.Protocol.ANTHROPIC -> {
                        conn.setRequestProperty("x-api-key", provider.apiKey)
                        conn.setRequestProperty("anthropic-version", "2023-06-01")
                    }
                    else -> conn.setRequestProperty("Authorization", "Bearer ${provider.apiKey}")
                }
            }

            val body = when (provider.protocol) {
                AgyCustomProvider.Protocol.ANTHROPIC -> buildAnthropicBody(messages, model, maxTokens, temperature)
                    .apply { put("stream", false) }
                else -> buildOpenAIBody(messages, model, maxTokens, temperature)
                    .apply { put("stream", false) }
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()); it.flush() }

            if (conn.responseCode != 200) {
                val err = conn.errorStream?.bufferedReader()?.readText()?.take(300) ?: "HTTP ${conn.responseCode}"
                Result.failure(Exception(err))
            } else {
                val resp = conn.inputStream.bufferedReader().readText()
                val json = JSONObject(resp)
                val content = when (provider.protocol) {
                    AgyCustomProvider.Protocol.ANTHROPIC -> {
                        val blocks = json.optJSONArray("content")
                        if (blocks != null && blocks.length() > 0) {
                            blocks.getJSONObject(0).optString("text", "")
                        } else ""
                    }
                    else -> {
                        json.optJSONArray("choices")
                            ?.optJSONObject(0)
                            ?.optJSONObject("message")
                            ?.optString("content", "") ?: ""
                    }
                }
                Result.success(content)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
