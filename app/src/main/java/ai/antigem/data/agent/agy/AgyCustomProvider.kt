package ai.antigem.data.agent.agy

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Custom provider for Antigravity: OpenAI-compatible or Anthropic-compatible endpoints
 * (e.g. FreeLLMAPI on localhost:3001, Ollama, LM Studio, vLLM, etc.)
 * When enabled, Antigravity chat routes through this provider instead of the Google agy --hub.
 */
object AgyCustomProvider {

    enum class Protocol(val label: String) {
        OPENAI("openai"),
        ANTHROPIC("anthropic"),
        GEMINI("gemini");

        companion object {
            fun fromString(s: String): Protocol = entries.firstOrNull { it.label == s } ?: OPENAI
        }
    }

    data class CustomModel(
        val id: String,
        val name: String = id
    )

    data class State(
        val enabled: Boolean = false,
        val protocol: Protocol = Protocol.OPENAI,
        val baseUrl: String = "http://localhost:3001/v1",
        val apiKey: String = "",
        val models: List<CustomModel> = emptyList(),
        val selectedModelId: String = "",
        val fetchingModels: Boolean = false,
        val fetchError: String? = null
    ) {
        val hasModels: Boolean get() = models.isNotEmpty()
        val selectedModel: CustomModel? get() = models.firstOrNull { it.id == selectedModelId }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private lateinit var app: Context
    private lateinit var file: AtomicFile

    fun init(context: Context) {
        app = context.applicationContext
        file = AtomicFile(File(app.noBackupFilesDir, "agy-custom-provider.json"))
        try {
            val json = JSONObject(file.readFully().decodeToString())
            val protocol = Protocol.fromString(json.optString("protocol", "openai"))
            val baseUrl = json.optString("baseUrl", "http://localhost:3001/v1")
            val apiKey = json.optString("apiKey", "")
            val enabled = json.optBoolean("enabled", false)
            val selectedModelId = json.optString("selectedModelId", "")
            val modelsArr = json.optJSONArray("models") ?: JSONArray()
            val models = (0 until modelsArr.length()).mapNotNull { i ->
                val obj = modelsArr.optJSONObject(i) ?: return@mapNotNull null
                val id = obj.optString("id", "").ifBlank { return@mapNotNull null }
                CustomModel(id = id, name = obj.optString("name", id))
            }
            _state.value = State(
                enabled = enabled,
                protocol = protocol,
                baseUrl = baseUrl,
                apiKey = apiKey,
                models = models,
                selectedModelId = selectedModelId
            )
        } catch (_: Exception) {
            // First launch or corrupted file: use defaults
        }
    }

    fun isActive(): Boolean = _state.value.enabled && _state.value.hasModels

    private fun persist() {
        val s = _state.value
        val json = JSONObject().apply {
            put("enabled", s.enabled)
            put("protocol", s.protocol.label)
            put("baseUrl", s.baseUrl)
            put("apiKey", s.apiKey)
            put("selectedModelId", s.selectedModelId)
            put("models", JSONArray().apply {
                s.models.forEach { m ->
                    put(JSONObject().put("id", m.id).put("name", m.name))
                }
            })
        }
        val bytes = json.toString().encodeToByteArray()
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
        }
    }

    fun setEnabled(enabled: Boolean) {
        _state.value = _state.value.copy(enabled = enabled)
        scope.launch { lock.withLock { persist() } }
    }

    fun setProtocol(protocol: Protocol) {
        val current = _state.value
        val newUrl = when {
            protocol == Protocol.OPENAI && current.baseUrl.endsWith("/") -> current.baseUrl.dropLast(1)
            protocol == Protocol.OPENAI && !current.baseUrl.endsWith("/v1") && !current.baseUrl.contains("/v1/") ->
                if (current.baseUrl.endsWith("/v1")) current.baseUrl else current.baseUrl.trimEnd('/') + "/v1"
            protocol == Protocol.ANTHROPIC && current.baseUrl.endsWith("/v1") ->
                current.baseUrl.removeSuffix("/v1")
            else -> current.baseUrl
        }
        _state.value = current.copy(protocol = protocol, baseUrl = newUrl)
        scope.launch { lock.withLock { persist() } }
    }

    fun setBaseUrl(url: String) {
        _state.value = _state.value.copy(baseUrl = url.trim())
        scope.launch { lock.withLock { persist() } }
    }

    fun setApiKey(key: String) {
        _state.value = _state.value.copy(apiKey = key)
        scope.launch { lock.withLock { persist() } }
    }

    fun addModel(id: String) {
        val trimmed = id.trim()
        if (trimmed.isBlank()) return
        val current = _state.value
        if (current.models.any { it.id == trimmed }) return
        val newModels = current.models + CustomModel(id = trimmed)
        val selected = current.selectedModelId.ifBlank { trimmed }
        _state.value = current.copy(models = newModels, selectedModelId = selected)
        scope.launch { lock.withLock { persist() } }
    }

    fun removeModel(id: String) {
        val current = _state.value
        val newModels = current.models.filter { it.id != id }
        val selected = if (current.selectedModelId == id) (newModels.firstOrNull()?.id ?: "") else current.selectedModelId
        _state.value = current.copy(models = newModels, selectedModelId = selected)
        scope.launch { lock.withLock { persist() } }
    }

    fun selectModel(id: String) {
        _state.value = _state.value.copy(selectedModelId = id)
        scope.launch { lock.withLock { persist() } }
    }

    /**
     * Fetches models from the endpoint's /models endpoint (OpenAI format: GET {baseUrl}/models).
     * Works with OpenAI-compatible and Anthropic-compatible endpoints.
     */
    fun fetchModels() {
        val current = _state.value
        if (current.baseUrl.isBlank()) return
        _state.value = current.copy(fetchingModels = true, fetchError = null)
        scope.launch {
            lock.withLock {
                try {
                    val baseUrl = current.baseUrl.trimEnd('/')
                    val modelsUrl = if (current.protocol == Protocol.ANTHROPIC) {
                        // Anthropic doesn't have a standard /models endpoint, but some gateways support it
                        "$baseUrl/models"
                    } else {
                        // OpenAI-compatible: GET {baseUrl}/models
                        if (baseUrl.endsWith("/v1")) "$baseUrl/models" else "$baseUrl/v1/models"
                    }
                    val conn = URL(modelsUrl).openConnection() as HttpURLConnection
                    conn.connectTimeout = 10_000
                    conn.readTimeout = 15_000
                    conn.requestMethod = "GET"
                    if (current.apiKey.isNotBlank()) {
                        if (current.protocol == Protocol.ANTHROPIC) {
                            conn.setRequestProperty("x-api-key", current.apiKey)
                            conn.setRequestProperty("anthropic-version", "2023-06-01")
                        } else {
                            conn.setRequestProperty("Authorization", "Bearer ${current.apiKey}")
                        }
                    }
                    val responseCode = conn.responseCode
                    if (responseCode != 200) {
                        val errBody = try { conn.errorStream?.bufferedReader()?.readText()?.take(200) ?: "" } catch (_: Exception) { "" }
                        _state.value = _state.value.copy(
                            fetchingModels = false,
                            fetchError = "HTTP $responseCode: $errBody"
                        )
                        persist()
                        return@withLock
                    }
                    val body = conn.inputStream.bufferedReader().readText()
                    val json = JSONObject(body)
                    val data = json.optJSONArray("data") ?: json.optJSONArray("models")
                    val fetched = mutableListOf<CustomModel>()
                    if (data != null) {
                        for (i in 0 until data.length()) {
                            val obj = data.optJSONObject(i) ?: continue
                            val id = obj.optString("id", "").ifBlank { continue }
                            fetched.add(CustomModel(id = id, name = obj.optString("name", id)))
                        }
                    }
                    // Also handle Ollama-style {models: [{name: "...", model: "..."}]}
                    val modelsArr = json.optJSONArray("models")
                    if (modelsArr != null && fetched.isEmpty()) {
                        for (i in 0 until modelsArr.length()) {
                            val obj = modelsArr.optJSONObject(i) ?: continue
                            val id = obj.optString("model", "").ifBlank { obj.optString("name", "") }.ifBlank { continue }
                            fetched.add(CustomModel(id = id, name = obj.optString("name", id)))
                        }
                    }
                    val existingIds = _state.value.models.map { it.id }.toSet()
                    val newModels = _state.value.models + fetched.filter { it.id !in existingIds }
                    val selected = _state.value.selectedModelId.ifBlank { newModels.firstOrNull()?.id ?: "" }
                    _state.value = _state.value.copy(
                        models = newModels,
                        selectedModelId = selected,
                        fetchingModels = false,
                        fetchError = if (fetched.isEmpty()) "No models found" else null
                    )
                    persist()
                } catch (e: Exception) {
                    _state.value = _state.value.copy(
                        fetchingModels = false,
                        fetchError = e.message ?: "Unknown error"
                    )
                    persist()
                }
            }
        }
    }

    /** Returns the chat completions URL for the current configuration. */
    fun chatUrl(): String {
        val s = _state.value
        val base = s.baseUrl.trimEnd('/')
        return when (s.protocol) {
            Protocol.OPENAI -> if (base.endsWith("/v1")) "$base/chat/completions" else "$base/v1/chat/completions"
            Protocol.ANTHROPIC -> "$base/messages"
            Protocol.GEMINI -> base // Not used for custom provider streaming
        }
    }
}
