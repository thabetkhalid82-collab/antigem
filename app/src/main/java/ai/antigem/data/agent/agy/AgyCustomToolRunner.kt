package ai.antigem.data.agent.agy

import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.local.LocalEnvironmentManager
import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Secure tool executor for Antigravity Custom Provider.
 * All file operations are sandboxed to a per-session workspace directory.
 * Shell commands are filtered through a strict blocklist.
 */
object AgyCustomToolRunner {

    private const val TAG = "AgyCustomToolRunner"
    private const val MAX_OUTPUT_CHARS = 12_000
    private const val MAX_FILE_READ_CHARS = 50_000
    private const val FETCH_URL_MAX_BYTES = 2 * 1024 * 1024 // 2 MB

    /** Tracks repeated failing tool calls for anti-loop detection. */
    private val recentFailures = mutableListOf<String>() // "toolName:args_hash"
    private const val MAX_REPEATED_FAILURES = 3

    data class ToolResult(val toolCallId: String, val content: String, val isError: Boolean = false)

    /** Returns the sandbox workspace for a given session, creating it if needed. */
    fun workspaceFor(context: Context, sessionId: String): File {
        val safe = sessionId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(64)
        val dir = File(context.filesDir, "home/agy_workspaces/$safe")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** Total size of all workspaces (for cleanup UI). */
    fun totalWorkspaceSize(context: Context): Long {
        val root = File(context.filesDir, "home/agy_workspaces")
        if (!root.exists()) return 0L
        return root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /** Delete all workspaces. */
    fun clearAllWorkspaces(context: Context) {
        val root = File(context.filesDir, "home/agy_workspaces")
        if (root.exists()) root.deleteRecursively()
    }

    /** Delete one session workspace. */
    fun clearWorkspace(context: Context, sessionId: String) {
        workspaceFor(context, sessionId).deleteRecursively()
    }

    fun resetLoopDetection() { recentFailures.clear() }

    /** Check if the agent is stuck in a loop of repeated failures. */
    fun isLooping(): Boolean {
        if (recentFailures.size < MAX_REPEATED_FAILURES) return false
        val last = recentFailures.last()
        return recentFailures.takeLast(MAX_REPEATED_FAILURES).all { it == last }
    }

    fun toolsDefinition(): JSONArray {
        val tools = JSONArray()
        tools.put(mkTool("run_shell", "Execute a shell command in the sandboxed workspace (Termux/bash). Use for building projects, installing packages, running scripts, generating files. Returns stdout+stderr and exit code.", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("command", JSONObject().apply { put("type", "string"); put("description", "Shell command to execute") })
                put("timeout", JSONObject().apply { put("type", "integer"); put("description", "Timeout seconds (default 120, max 180)") })
            })
            put("required", JSONArray().apply { put("command") })
        }))
        tools.put(mkTool("read_file", "Read a file from the workspace.", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("path", JSONObject().apply { put("type", "string"); put("description", "File path relative to workspace") })
                put("start_line", JSONObject().apply { put("type", "integer") })
                put("end_line", JSONObject().apply { put("type", "integer") })
            })
            put("required", JSONArray().apply { put("path") })
        }))
        tools.put(mkTool("write_file", "Write content to a file in the workspace.", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("path", JSONObject().apply { put("type", "string") })
                put("content", JSONObject().apply { put("type", "string") })
            })
            put("required", JSONArray().apply { put("path"); put("content") })
        }))
        tools.put(mkTool("edit_file", "Edit a file by replacing exact old_text with new_text.", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("path", JSONObject().apply { put("type", "string") })
                put("old_text", JSONObject().apply { put("type", "string") })
                put("new_text", JSONObject().apply { put("type", "string") })
            })
            put("required", JSONArray().apply { put("path"); put("old_text"); put("new_text") })
        }))
        tools.put(mkTool("list_directory", "List files and directories.", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply { put("path", JSONObject().apply { put("type", "string"); put("description", "Relative path (default: workspace root)") }) })
        }))
        tools.put(mkTool("search_files", "Search for text in workspace files.", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("pattern", JSONObject().apply { put("type", "string") })
                put("path", JSONObject().apply { put("type", "string") })
            })
            put("required", JSONArray().apply { put("pattern") })
        }))
        tools.put(mkTool("fetch_url", "Fetch a web page and extract its text content (max 2MB).", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("url", JSONObject().apply { put("type", "string"); put("description", "HTTP(S) URL to fetch") })
            })
            put("required", JSONArray().apply { put("url") })
        }))
        tools.put(mkTool("generate_image", "Generate an image via the AI image API.", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("prompt", JSONObject().apply { put("type", "string") })
                put("filename", JSONObject().apply { put("type", "string") })
                put("size", JSONObject().apply { put("type", "string") })
            })
            put("required", JSONArray().apply { put("prompt") })
        }))
        tools.put(mkTool("generate_audio", "Generate speech audio from text.", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("text", JSONObject().apply { put("type", "string") })
                put("filename", JSONObject().apply { put("type", "string") })
                put("voice", JSONObject().apply { put("type", "string") })
            })
            put("required", JSONArray().apply { put("text") })
        }))
        return tools
    }

    private fun mkTool(name: String, desc: String, params: JSONObject): JSONObject = JSONObject().apply {
        put("type", "function")
        put("function", JSONObject().apply { put("name", name); put("description", desc); put("parameters", params) })
    }

    // ---- Path sandbox validation ----

    /** Validates that a path resolves strictly inside the workspace. Returns the canonical File or null. */
    private fun safePath(path: String, workspace: File): File? {
        val resolved = if (File(path).isAbsolute) File(path) else File(workspace, path)
        val canonical = try { resolved.canonicalFile } catch (_: Exception) { return null }
        val wsCanonical = try { workspace.canonicalFile } catch (_: Exception) { return null }
        if (!canonical.path.startsWith(wsCanonical.path + File.separator) && canonical != wsCanonical) return null
        // Block sensitive files
        val name = canonical.name.lowercase()
        if (name == ".encryption-key" || name == "agy-provider.json" || name == "agy-custom-provider.json") return null
        return canonical
    }

    // ---- Command blocklist ----

    private val DESTRUCTIVE_PATTERNS = listOf(
        Regex("""rm\s+(-[a-zA-Z]*r[a-zA-Z]*f|(-[a-zA-Z]*f[a-zA-Z]*r))\s+(/\s*$|/\s|~|\$HOME|\$PREFIX|/sdcard|/storage)""", RegexOption.IGNORE_CASE),
        Regex("""rm\s+-rf\s+/"""),
        Regex("""mkfs"""),
        Regex("""\bdd\s+.*of=/dev/"""),
        Regex("""\:\(\)\s*\{\s*\:\|\:\s*&\s*\}\s*;\s*\:"""),  // fork bomb
        Regex("""chmod\s+(-R\s+)?777\s+/"""),
        Regex("""chown\s+.*\s+/"""),
        Regex("""shutdown|reboot|halt|poweroff""", RegexOption.IGNORE_CASE),
        Regex("""format\s+[a-zA-Z]:""", RegexOption.IGNORE_CASE),
    )

    private val BLOCKED_PACKAGES = listOf(
        "torch", "tensorflow", "pytorch", "playwright", "chromium", "cuda", "nvidia-",
        "opencv-python-headless", "matplotlib", "qt5", "gtk", "wxpython"
    )

    /** Returns an error message if the command is blocked, or null if it's safe. */
    private fun checkCommandBlocked(command: String): String? {
        for (pattern in DESTRUCTIVE_PATTERNS) {
            if (pattern.containsMatchIn(command)) return "BLOCKED: Destructive command pattern detected: ${pattern.pattern.take(50)}"
        }
        val lower = command.lowercase()
        // Block pip install of giant packages
        if (lower.contains("pip install") || lower.contains("pip3 install")) {
            for (pkg in BLOCKED_PACKAGES) {
                if (lower.contains(pkg)) return "BLOCKED: Package '$pkg' is too large for mobile. Use a lighter alternative."
            }
        }
        // Block /sdcard and /storage access
        if (command.contains("/sdcard") || command.contains("/storage/emulated")) {
            return "BLOCKED: Access to /sdcard or /storage is not allowed. Use the workspace directory."
        }
        return null
    }

    // ---- Execute ----

    suspend fun execute(context: Context, toolCallId: String, toolName: String, arguments: String, sessionId: String = "default"): ToolResult = withContext(Dispatchers.IO) {
        try {
            val args = try { JSONObject(arguments) } catch (_: Exception) { JSONObject() }
            val workspace = workspaceFor(context, sessionId)

            // Anti-loop: check if this exact call recently failed
            val callKey = "$toolName:${arguments.hashCode()}"
            if (toolName != "run_shell" || args.optString("command", "").isBlank()) {
                // not a shell, check repeat
            }

            val result = when (toolName) {
                "run_shell" -> executeShell(context, toolCallId, args, workspace)
                "read_file" -> readFile(toolCallId, args, workspace)
                "write_file" -> writeFile(toolCallId, args, workspace)
                "edit_file" -> editFile(toolCallId, args, workspace)
                "list_directory" -> listDirectory(toolCallId, args, workspace)
                "search_files" -> searchFiles(context, toolCallId, args, workspace)
                "fetch_url" -> fetchUrl(toolCallId, args)
                "generate_image" -> generateImage(toolCallId, args, workspace)
                "generate_audio" -> generateAudio(toolCallId, args, workspace)
                else -> ToolResult(toolCallId, "Unknown tool: $toolName", isError = true)
            }

            // Track failures for loop detection
            if (result.isError) {
                recentFailures.add(callKey)
                if (recentFailures.size > 20) recentFailures.removeAt(0)
            } else {
                // Successful call resets the streak
                if (recentFailures.isNotEmpty() && recentFailures.last() == callKey) recentFailures.clear()
            }

            result
        } catch (e: Exception) {
            Log.e(TAG, "Tool execution error: ${e.message}", e)
            ToolResult(toolCallId, "Error: ${e.message}", isError = true)
        }
    }

    private suspend fun executeShell(context: Context, toolCallId: String, args: JSONObject, workspace: File): ToolResult {
        val command = args.optString("command", "")
        if (command.isBlank()) return ToolResult(toolCallId, "Error: command is required", isError = true)
        val blockReason = checkCommandBlocked(command)
        if (blockReason != null) return ToolResult(toolCallId, blockReason, isError = true)
        val timeout = args.optLong("timeout", 120L).coerceAtMost(180L)

        // Use Termux environment if available
        val termuxBash = File(context.filesDir, "usr/bin/bash")
        val termuxSh = File(context.filesDir, "usr/bin/sh")
        val hasTermux = termuxBash.canExecute() || termuxSh.canExecute()

        val customEnv = mutableMapOf<String, String>()
        if (hasTermux) {
            val prefix = File(context.filesDir, "usr").absolutePath
            customEnv["PREFIX"] = prefix
            customEnv["HOME"] = workspace.absolutePath
            customEnv["PATH"] = "$prefix/bin:$prefix/local/bin:/system/bin:/system/xbin"
            customEnv["LD_LIBRARY_PATH"] = "$prefix/lib"
            customEnv["TMPDIR"] = workspace.absolutePath
            customEnv["LANG"] = "en_US.UTF-8"
        }

        val result = LocalEnvironmentManager.executeCommand(
            command = command,
            context = context,
            workingDir = workspace.absolutePath,
            customEnv = customEnv.ifEmpty { null },
            timeoutSeconds = timeout
        )
        val output = buildString {
            append(result.output.take(MAX_OUTPUT_CHARS))
            if (result.output.length > MAX_OUTPUT_CHARS) append("\n\n[...output truncated at ${MAX_OUTPUT_CHARS} chars...]")
            append("\n\n[exit code: ${result.exitCode}, duration: ${result.durationMs}ms]")
        }
        return ToolResult(toolCallId, output, isError = result.exitCode != 0)
    }

    private fun readFile(toolCallId: String, args: JSONObject, workspace: File): ToolResult {
        val path = args.optString("path", "")
        if (path.isBlank()) return ToolResult(toolCallId, "Error: path is required", isError = true)
        val file = safePath(path, workspace) ?: return ToolResult(toolCallId, "Error: path is outside the workspace or blocked", isError = true)
        if (!file.exists()) return ToolResult(toolCallId, "Error: file not found: $path", isError = true)
        if (!file.isFile) return ToolResult(toolCallId, "Error: not a file: $path", isError = true)
        val startLine = if (args.has("start_line")) args.optInt("start_line", 1) else 1
        val endLine = if (args.has("end_line")) args.optInt("end_line", Int.MAX_VALUE) else Int.MAX_VALUE
        val lines = file.readLines()
        val total = lines.size
        val selected = lines.subList((startLine - 1).coerceAtLeast(0).coerceAtMost(total), endLine.coerceAtMost(total))
        val numbered = selected.mapIndexed { i, line -> "${(startLine + i).toString().padStart(4)}: $line" }.joinToString("\n")
        val result = "File: $path ($total lines)\n\n$numbered"
        return ToolResult(toolCallId, if (result.length > MAX_FILE_READ_CHARS) result.take(MAX_FILE_READ_CHARS) + "\n[...truncated...]" else result)
    }

    private fun writeFile(toolCallId: String, args: JSONObject, workspace: File): ToolResult {
        val path = args.optString("path", "")
        val content = args.optString("content", "")
        if (path.isBlank()) return ToolResult(toolCallId, "Error: path is required", isError = true)
        val file = safePath(path, workspace) ?: return ToolResult(toolCallId, "Error: path is outside the workspace", isError = true)
        file.parentFile?.mkdirs()
        file.writeText(content)
        return ToolResult(toolCallId, "Written ${content.length} chars to $path")
    }

    private fun editFile(toolCallId: String, args: JSONObject, workspace: File): ToolResult {
        val path = args.optString("path", "")
        val oldText = args.optString("old_text", "")
        val newText = args.optString("new_text", "")
        if (path.isBlank() || oldText.isBlank()) return ToolResult(toolCallId, "Error: path and old_text required", isError = true)
        val file = safePath(path, workspace) ?: return ToolResult(toolCallId, "Error: path outside workspace", isError = true)
        if (!file.exists()) return ToolResult(toolCallId, "Error: file not found", isError = true)
        val content = file.readText()
        if (!content.contains(oldText)) return ToolResult(toolCallId, "Error: old_text not found in file", isError = true)
        file.writeText(content.replaceFirst(oldText, newText))
        return ToolResult(toolCallId, "Edited $path")
    }

    private fun listDirectory(toolCallId: String, args: JSONObject, workspace: File): ToolResult {
        val path = args.optString("path", "").ifBlank { "." }
        val dir = safePath(path, workspace) ?: return ToolResult(toolCallId, "Error: path outside workspace", isError = true)
        if (!dir.exists()) return ToolResult(toolCallId, "Error: not found: $path", isError = true)
        if (!dir.isDirectory) return ToolResult(toolCallId, "Error: not a directory", isError = true)
        val entries = dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) ?: emptyList()
        val listing = entries.joinToString("\n") { f ->
            val type = if (f.isDirectory) "📁" else "📄"
            val size = if (f.isFile) " (${formatSize(f.length())})" else ""
            "$type ${f.name}$size"
        }
        return ToolResult(toolCallId, "Directory: $path\n\n$listing")
    }

    private suspend fun searchFiles(context: Context, toolCallId: String, args: JSONObject, workspace: File): ToolResult {
        val pattern = args.optString("pattern", "")
        if (pattern.isBlank()) return ToolResult(toolCallId, "Error: pattern required", isError = true)
        val path = args.optString("path", "").ifBlank { "." }
        val dir = safePath(path, workspace) ?: workspace
        val escaped = pattern.replace("\"", "\\\"")
        val result = LocalEnvironmentManager.executeCommand(
            command = "grep -rn \"$escaped\" . 2>/dev/null | head -50",
            context = context, workingDir = dir.absolutePath, timeoutSeconds = 30
        )
        return ToolResult(toolCallId, if (result.output.isNotBlank()) result.output.take(MAX_OUTPUT_CHARS) else "No matches found for: $pattern")
    }

    private fun fetchUrl(toolCallId: String, args: JSONObject): ToolResult {
        val urlStr = args.optString("url", "")
        if (urlStr.isBlank()) return ToolResult(toolCallId, "Error: url required", isError = true)
        // SSRF protection: block internal/LAN except configured FreeLLMAPI
        val provider = AgyCustomProvider.state.value
        val allowedHost = try { URL(provider.baseUrl).host } catch (_: Exception) { "localhost" }
        try {
            val parsed = URL(urlStr)
            val host = parsed.host.lowercase()
            if (host != allowedHost && (host == "localhost" || host == "127.0.0.1" || host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172."))) {
                return ToolResult(toolCallId, "BLOCKED: Internal/LAN URL not allowed (only the configured provider endpoint is exempt)", isError = true)
            }
            if (parsed.protocol != "http" && parsed.protocol != "https") {
                return ToolResult(toolCallId, "Error: only http(s) URLs are supported", isError = true)
            }
        } catch (e: Exception) { return ToolResult(toolCallId, "Error: invalid URL: ${e.message}", isError = true) }

        return try {
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000; conn.readTimeout = 30_000
            conn.setRequestProperty("User-Agent", "AntiGem/1.0")
            conn.instanceFollowRedirects = true
            val raw = conn.inputStream.use { it.readBytes() }
            val bytes = if (raw.size > FETCH_URL_MAX_BYTES) raw.copyOfRange(0, FETCH_URL_MAX_BYTES) else raw
            val text = String(bytes, Charsets.UTF_8)
            // Simple HTML-to-text: strip tags
            val plain = text.replace(Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), "")
                .replace(Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), "")
                .replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
            val truncated = plain.take(MAX_OUTPUT_CHARS)
            ToolResult(toolCallId, "Fetched $urlStr (${bytes.size} bytes):\n\n$truncated")
        } catch (e: Exception) { ToolResult(toolCallId, "Fetch error: ${e.message}", isError = true) }
    }

    private fun generateImage(toolCallId: String, args: JSONObject, workspace: File): ToolResult {
        val prompt = args.optString("prompt", "")
        if (prompt.isBlank()) return ToolResult(toolCallId, "Error: prompt required", isError = true)
        val filename = args.optString("filename", "generated_image.png").ifBlank { "generated_image.png" }
        val size = args.optString("size", "1024x1024").ifBlank { "1024x1024" }
        val outFile = safePath(filename, workspace) ?: return ToolResult(toolCallId, "Error: invalid filename", isError = true)
        val provider = AgyCustomProvider.state.value
        val root = normalizeBaseUrl(provider.baseUrl)
        return try {
            val body = JSONObject().apply { put("prompt", prompt); put("n", 1); put("size", size); put("response_format", "b64_json") }
            val conn = URL("$root/v1/images/generations").openConnection() as HttpURLConnection
            conn.connectTimeout = 60_000; conn.readTimeout = 120_000; conn.requestMethod = "POST"; conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            if (provider.apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${provider.apiKey}")
            conn.outputStream.use { it.write(body.toString().toByteArray()); it.flush() }
            if (conn.responseCode != 200) { val err = conn.errorStream?.bufferedReader()?.readText()?.take(300) ?: "HTTP ${conn.responseCode}"; return ToolResult(toolCallId, "Image generation failed: $err", isError = true) }
            val resp = JSONObject(conn.inputStream.bufferedReader().readText())
            val data = resp.optJSONArray("data") ?: return ToolResult(toolCallId, "No image data returned", isError = true)
            if (data.length() == 0) return ToolResult(toolCallId, "No image data returned", isError = true)
            val item = data.getJSONObject(0)
            val b64 = item.optString("b64_json", ""); val imageUrl = item.optString("url", "")
            outFile.parentFile?.mkdirs()
            if (b64.isNotBlank()) outFile.writeBytes(Base64.decode(b64, Base64.DEFAULT))
            else if (imageUrl.isNotBlank()) { val ic = URL(imageUrl).openConnection() as HttpURLConnection; ic.connectTimeout = 30_000; ic.readTimeout = 60_000; ic.inputStream.use { inp -> outFile.outputStream().use { out -> inp.copyTo(out) } } }
            else return ToolResult(toolCallId, "No image data in response", isError = true)
            if (!outFile.exists() || outFile.length() == 0L) return ToolResult(toolCallId, "Generated file is empty", isError = true)
            ToolResult(toolCallId, "Image saved: $filename (${formatSize(outFile.length())})")
        } catch (e: Exception) { ToolResult(toolCallId, "Image error: ${e.message}", isError = true) }
    }

    private fun generateAudio(toolCallId: String, args: JSONObject, workspace: File): ToolResult {
        val text = args.optString("text", "")
        if (text.isBlank()) return ToolResult(toolCallId, "Error: text required", isError = true)
        val filename = args.optString("filename", "speech.mp3").ifBlank { "speech.mp3" }
        val voice = args.optString("voice", "alloy").ifBlank { "alloy" }
        val outFile = safePath(filename, workspace) ?: return ToolResult(toolCallId, "Error: invalid filename", isError = true)
        val provider = AgyCustomProvider.state.value
        val root = normalizeBaseUrl(provider.baseUrl)
        return try {
            val body = JSONObject().apply { put("input", text); put("voice", voice); put("model", "tts-1") }
            val conn = URL("$root/v1/audio/speech").openConnection() as HttpURLConnection
            conn.connectTimeout = 30_000; conn.readTimeout = 120_000; conn.requestMethod = "POST"; conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            if (provider.apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${provider.apiKey}")
            conn.outputStream.use { it.write(body.toString().toByteArray()); it.flush() }
            if (conn.responseCode != 200) { val err = conn.errorStream?.bufferedReader()?.readText()?.take(300) ?: "HTTP ${conn.responseCode}"; return ToolResult(toolCallId, "Audio generation failed: $err", isError = true) }
            outFile.parentFile?.mkdirs()
            conn.inputStream.use { inp -> outFile.outputStream().use { out -> inp.copyTo(out) } }
            if (!outFile.exists() || outFile.length() == 0L) return ToolResult(toolCallId, "Generated file is empty", isError = true)
            ToolResult(toolCallId, "Audio saved: $filename (${formatSize(outFile.length())})")
        } catch (e: Exception) { ToolResult(toolCallId, "Audio error: ${e.message}", isError = true) }
    }

    private fun normalizeBaseUrl(baseUrl: String): String { var r = baseUrl.trimEnd('/'); if (r.endsWith("/v1")) r = r.dropLast(3); return r }
    private fun formatSize(bytes: Long): String = when { bytes < 1024 -> "$bytes B"; bytes < 1024 * 1024 -> "${bytes / 1024} KB"; else -> "${"%.1f".format(bytes / (1024.0 * 1024.0))} MB" }

    fun defaultSystemPrompt(workspacePath: String): String = """You are an autonomous AI agent inside AntiGem on Android. Your sandboxed workspace is: $workspacePath

TOOLS: run_shell, read_file, write_file, edit_file, list_directory, search_files, fetch_url, generate_image, generate_audio.

RULES:
1. DO tasks end-to-end with tools. Don't just describe — EXECUTE.
2. ALL file paths are relative to the workspace. Never use absolute paths outside it.
3. For documents: use run_shell with pip install + python3 scripts. Always verify files exist and are non-empty.
4. For Arabic .docx: use python-docx with RTL XML (w:bidi on paragraphs, w:rtl on runs). Use Arabic fonts.
5. For Arabic PDF: use fpdf2 + arabic-reshaper + python-bidi. Install: pip install fpdf2 arabic-reshaper python-bidi. Use font: /system/fonts/NotoNaskhArabic-Regular.ttf (check existence first, fallback to /system/fonts/NotoSansArabic-Regular.ttf).
6. For websites: create site/ folder with index.html, css/, js/. Use run_shell to start a preview server if needed.
7. If a command fails, read the error, fix it, retry. But if the same command fails 2+ times, try a different approach.
8. Always use run_shell working directory = workspace. Never access /sdcard, /storage, or system directories.
9. Keep output concise. Large outputs are truncated automatically.
10. After creating files, list_directory to verify they exist and report their paths and sizes."""
}
