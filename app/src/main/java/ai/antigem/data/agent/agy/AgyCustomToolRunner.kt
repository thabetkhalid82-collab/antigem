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
 * Executes tools that the LLM requests during an Antigravity Custom Provider chat.
 * Supports shell commands, file I/O, search, and media generation via FreeLLMAPI.
 */
object AgyCustomToolRunner {

    private const val TAG = "AgyCustomToolRunner"
    private const val MAX_OUTPUT = 12_000

    data class ToolResult(
        val toolCallId: String,
        val content: String,
        val isError: Boolean = false
    )

    // ---- Security: sandbox workspace ----

    fun workspaceFor(context: Context, sessionId: String): File {
        val safe = sessionId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(64)
        val dir = File(context.filesDir, "home/agy_workspaces/$safe")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun totalWorkspaceSize(context: Context): Long {
        val root = File(context.filesDir, "home/agy_workspaces")
        if (!root.exists()) return 0L
        return root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun clearAllWorkspaces(context: Context) {
        File(context.filesDir, "home/agy_workspaces").deleteRecursively()
    }

    private fun safePath(path: String, workspace: File): File? {
        val resolved = if (File(path).isAbsolute) File(path) else File(workspace, path)
        val canonical = try { resolved.canonicalFile } catch (_: Exception) { return null }
        val wsCanonical = try { workspace.canonicalFile } catch (_: Exception) { return null }
        if (!canonical.path.startsWith(wsCanonical.path + File.separator) && canonical != wsCanonical) return null
        val n = canonical.name.lowercase()
        if (n == ".encryption-key" || n == "agy-provider.json" || n == "agy-custom-provider.json") return null
        return canonical
    }

    // ---- Security: command blocklist ----

    private fun isCommandBlocked(command: String): String? {
        val lower = command.lowercase()
        if (lower.contains("rm -rf /") || lower.contains("rm -rf ~") || lower.contains("rm -rf \$home") || lower.contains("rm -rf \$prefix")) return "BLOCKED: Destructive rm command"
        if (lower.contains("/sdcard") || lower.contains("/storage/emulated")) return "BLOCKED: Access to /sdcard or /storage not allowed"
        if (lower.contains("mkfs") || lower.contains("dd if=")) return "BLOCKED: Dangerous system command"
        if (lower.contains("pip install") || lower.contains("pip3 install")) {
            for (pkg in listOf("torch", "tensorflow", "playwright", "chromium", "cuda", "nvidia")) {
                if (lower.contains(pkg)) return "BLOCKED: Package '$pkg' too large for mobile"
            }
        }
        return null
    }

    // ---- Anti-loop detection ----

    private val recentFailures = mutableListOf<String>()

    fun resetLoopDetection() { recentFailures.clear() }

    fun isLooping(): Boolean {
        if (recentFailures.size < 3) return false
        val last = recentFailures.last()
        return recentFailures.takeLast(3).all { it == last }
    }

    fun toolsDefinition(): JSONArray {
        val tools = JSONArray()
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "run_shell")
                put("description", "Execute a shell command in the project workspace (Termux/bash). Use for building projects, installing packages, running scripts, generating files (PDF, DOCX, XLSX, PPTX, HTML, etc). Returns stdout+stderr and exit code.")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("command", JSONObject().apply { put("type", "string"); put("description", "The shell command to execute") })
                        put("workdir", JSONObject().apply { put("type", "string"); put("description", "Working directory (optional, defaults to project directory)") })
                        put("timeout", JSONObject().apply { put("type", "integer"); put("description", "Timeout in seconds (default 120)") })
                    })
                    put("required", JSONArray().apply { put("command") })
                })
            })
        })
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "read_file")
                put("description", "Read a file from the workspace. Returns the file content with line numbers.")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("path", JSONObject().apply { put("type", "string"); put("description", "File path (relative to project or absolute)") })
                        put("start_line", JSONObject().apply { put("type", "integer"); put("description", "Start line (1-based, optional)") })
                        put("end_line", JSONObject().apply { put("type", "integer"); put("description", "End line (inclusive, optional)") })
                    })
                    put("required", JSONArray().apply { put("path") })
                })
            })
        })
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "write_file")
                put("description", "Write content to a file in the workspace. Creates parent directories if needed.")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("path", JSONObject().apply { put("type", "string"); put("description", "File path") })
                        put("content", JSONObject().apply { put("type", "string"); put("description", "File content to write") })
                    })
                    put("required", JSONArray().apply { put("path"); put("content") })
                })
            })
        })
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "edit_file")
                put("description", "Edit a file by replacing exact old_text with new_text.")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("path", JSONObject().apply { put("type", "string") })
                        put("old_text", JSONObject().apply { put("type", "string"); put("description", "Exact text to find") })
                        put("new_text", JSONObject().apply { put("type", "string"); put("description", "Replacement text") })
                    })
                    put("required", JSONArray().apply { put("path"); put("old_text"); put("new_text") })
                })
            })
        })
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "list_directory")
                put("description", "List files and directories in a path.")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("path", JSONObject().apply { put("type", "string"); put("description", "Directory path (default: project root)") })
                    })
                })
            })
        })
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "search_files")
                put("description", "Search for a text pattern in files using grep.")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("pattern", JSONObject().apply { put("type", "string"); put("description", "Text or regex pattern to search") })
                        put("path", JSONObject().apply { put("type", "string"); put("description", "Directory to search (default: project root)") })
                    })
                    put("required", JSONArray().apply { put("pattern") })
                })
            })
        })
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "generate_image")
                put("description", "Generate an image using the AI image generation API. Saves to workspace and returns the file path.")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("prompt", JSONObject().apply { put("type", "string"); put("description", "Image description") })
                        put("filename", JSONObject().apply { put("type", "string"); put("description", "Output filename (e.g. 'logo.png')") })
                        put("size", JSONObject().apply { put("type", "string"); put("description", "Image size like '1024x1024' (optional)") })
                    })
                    put("required", JSONArray().apply { put("prompt") })
                })
            })
        })
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "generate_audio")
                put("description", "Generate speech audio from text using the TTS API. Saves to workspace.")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("text", JSONObject().apply { put("type", "string"); put("description", "Text to speak") })
                        put("filename", JSONObject().apply { put("type", "string"); put("description", "Output filename (e.g. 'narration.mp3')") })
                        put("voice", JSONObject().apply { put("type", "string"); put("description", "Voice name (optional)") })
                    })
                    put("required", JSONArray().apply { put("text") })
                })
            })
        })
        return tools
    }

    suspend fun execute(context: Context, toolCallId: String, toolName: String, arguments: String, sessionId: String = "default"): ToolResult = withContext(Dispatchers.IO) {
        try {
            val args = try { JSONObject(arguments) } catch (_: Exception) { JSONObject() }
            val workspace = workspaceFor(context, sessionId)
            val projectDir = workspace.absolutePath
            val result = when (toolName) {
                "run_shell" -> executeShell(context, toolCallId, args, projectDir)
                "read_file" -> readFile(toolCallId, args, projectDir)
                "write_file" -> writeFile(toolCallId, args, projectDir)
                "edit_file" -> editFile(toolCallId, args, projectDir)
                "list_directory" -> listDirectory(toolCallId, args, projectDir)
                "search_files" -> searchFiles(context, toolCallId, args, projectDir)
                "generate_image" -> generateImage(toolCallId, args, projectDir)
                "generate_audio" -> generateAudio(toolCallId, args, projectDir)
                else -> ToolResult(toolCallId, "Unknown tool: $toolName", isError = true)
            }
            // Track for loop detection
            val key = "$toolName:${arguments.hashCode()}"
            if (result.isError) { recentFailures.add(key); if (recentFailures.size > 20) recentFailures.removeAt(0) }
            else if (recentFailures.isNotEmpty() && recentFailures.last() == key) recentFailures.clear()
            result
        } catch (e: Exception) {
            Log.e(TAG, "Tool execution error: ${e.message}", e)
            ToolResult(toolCallId, "Error: ${e.message}", isError = true)
        }
    }

    private fun resolvePath(path: String, projectDir: String): File {
        val f = File(path)
        return if (f.isAbsolute) f else File(projectDir, path)
    }

    private suspend fun executeShell(context: Context, toolCallId: String, args: JSONObject, projectDir: String): ToolResult {
        val command = args.optString("command", "")
        if (command.isBlank()) return ToolResult(toolCallId, "Error: command is required", isError = true)
        val blockReason = isCommandBlocked(command)
        if (blockReason != null) return ToolResult(toolCallId, blockReason, isError = true)
        val workdir = args.optString("workdir", "").ifBlank { projectDir }
        val timeout = args.optLong("timeout", 120L)
        val result = LocalEnvironmentManager.executeCommand(command = command, context = context, workingDir = workdir, timeoutSeconds = timeout)
        val output = buildString { append(result.output.take(MAX_OUTPUT)); if (result.output.length > MAX_OUTPUT) append("\n[...truncated...]"); append("\n\n[exit code: ${result.exitCode}, duration: ${result.durationMs}ms]") }
        return ToolResult(toolCallId, output, isError = result.exitCode != 0)
    }

    private fun readFile(toolCallId: String, args: JSONObject, projectDir: String): ToolResult {
        val path = args.optString("path", "")
        if (path.isBlank()) return ToolResult(toolCallId, "Error: path is required", isError = true)
        val file = resolvePath(path, projectDir)
        if (!file.exists()) return ToolResult(toolCallId, "Error: file not found: ${file.absolutePath}", isError = true)
        if (!file.isFile) return ToolResult(toolCallId, "Error: not a file: ${file.absolutePath}", isError = true)
        val startLine = if (args.has("start_line")) args.optInt("start_line", 1) else 1
        val endLine = if (args.has("end_line")) args.optInt("end_line", Int.MAX_VALUE) else Int.MAX_VALUE
        val lines = file.readLines()
        val total = lines.size
        val selected = lines.subList((startLine - 1).coerceAtLeast(0).coerceAtMost(total), endLine.coerceAtMost(total))
        val numbered = selected.mapIndexed { i, line -> "${(startLine + i).toString().padStart(4)}: $line" }.joinToString("\n")
        return ToolResult(toolCallId, "File: ${file.absolutePath} ($total lines)\n\n$numbered")
    }

    private fun writeFile(toolCallId: String, args: JSONObject, projectDir: String): ToolResult {
        val path = args.optString("path", "")
        val content = args.optString("content", "")
        if (path.isBlank()) return ToolResult(toolCallId, "Error: path is required", isError = true)
        val file = resolvePath(path, projectDir)
        file.parentFile?.mkdirs()
        file.writeText(content)
        return ToolResult(toolCallId, "Written ${content.length} chars to ${file.absolutePath}")
    }

    private fun editFile(toolCallId: String, args: JSONObject, projectDir: String): ToolResult {
        val path = args.optString("path", "")
        val oldText = args.optString("old_text", "")
        val newText = args.optString("new_text", "")
        if (path.isBlank() || oldText.isBlank()) return ToolResult(toolCallId, "Error: path and old_text are required", isError = true)
        val file = resolvePath(path, projectDir)
        if (!file.exists()) return ToolResult(toolCallId, "Error: file not found: ${file.absolutePath}", isError = true)
        val content = file.readText()
        if (!content.contains(oldText)) return ToolResult(toolCallId, "Error: old_text not found in file", isError = true)
        val updated = content.replaceFirst(oldText, newText)
        file.writeText(updated)
        return ToolResult(toolCallId, "Edited ${file.absolutePath}: replaced ${oldText.length} chars with ${newText.length} chars")
    }

    private fun listDirectory(toolCallId: String, args: JSONObject, projectDir: String): ToolResult {
        val path = args.optString("path", "").ifBlank { projectDir }
        val dir = resolvePath(path, projectDir)
        if (!dir.exists()) return ToolResult(toolCallId, "Error: directory not found: ${dir.absolutePath}", isError = true)
        if (!dir.isDirectory) return ToolResult(toolCallId, "Error: not a directory: ${dir.absolutePath}", isError = true)
        val entries = dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) ?: emptyList()
        val listing = entries.joinToString("\n") { f ->
            val type = if (f.isDirectory) "📁" else "📄"
            val size = if (f.isFile) " (${formatSize(f.length())})" else ""
            "$type ${f.name}$size"
        }
        return ToolResult(toolCallId, "Directory: ${dir.absolutePath}\n\n$listing")
    }

    private suspend fun searchFiles(context: Context, toolCallId: String, args: JSONObject, projectDir: String): ToolResult {
        val pattern = args.optString("pattern", "")
        if (pattern.isBlank()) return ToolResult(toolCallId, "Error: pattern is required", isError = true)
        val path = args.optString("path", "").ifBlank { projectDir }
        val dir = resolvePath(path, projectDir)
        val escaped = pattern.replace("\"", "\\\"")
        val result = LocalEnvironmentManager.executeCommand(
            command = "grep -rn --include='*' \"$escaped\" . 2>/dev/null | head -50",
            context = context, workingDir = dir.absolutePath, timeoutSeconds = 30
        )
        return ToolResult(toolCallId, if (result.output.isNotBlank()) result.output else "No matches found for: $pattern")
    }

    private fun generateImage(toolCallId: String, args: JSONObject, projectDir: String): ToolResult {
        val prompt = args.optString("prompt", "")
        if (prompt.isBlank()) return ToolResult(toolCallId, "Error: prompt is required", isError = true)
        val filename = args.optString("filename", "generated_image.png").ifBlank { "generated_image.png" }
        val size = args.optString("size", "1024x1024").ifBlank { "1024x1024" }
        val provider = AgyCustomProvider.state.value
        val root = normalizeBaseUrl(provider.baseUrl)
        val url = "$root/v1/images/generations"
        return try {
            val body = JSONObject().apply { put("prompt", prompt); put("n", 1); put("size", size); put("response_format", "b64_json") }
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 60_000; conn.readTimeout = 120_000; conn.requestMethod = "POST"; conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            if (provider.apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${provider.apiKey}")
            conn.outputStream.use { it.write(body.toString().toByteArray()); it.flush() }
            if (conn.responseCode != 200) {
                val err = conn.errorStream?.bufferedReader()?.readText()?.take(300) ?: "HTTP ${conn.responseCode}"
                return ToolResult(toolCallId, "Image generation failed: $err", isError = true)
            }
            val resp = JSONObject(conn.inputStream.bufferedReader().readText())
            val data = resp.optJSONArray("data")
            if (data == null || data.length() == 0) return ToolResult(toolCallId, "Image generation returned no data", isError = true)
            val item = data.getJSONObject(0)
            val b64 = item.optString("b64_json", ""); val imageUrl = item.optString("url", "")
            val outFile = resolvePath(filename, projectDir); outFile.parentFile?.mkdirs()
            if (b64.isNotBlank()) outFile.writeBytes(Base64.decode(b64, Base64.DEFAULT))
            else if (imageUrl.isNotBlank()) {
                val imgConn = URL(imageUrl).openConnection() as HttpURLConnection
                imgConn.connectTimeout = 30_000; imgConn.readTimeout = 60_000
                imgConn.inputStream.use { input -> outFile.outputStream().use { output -> input.copyTo(output) } }
            } else return ToolResult(toolCallId, "Image generation returned no image data", isError = true)
            ToolResult(toolCallId, "Image saved to ${outFile.absolutePath} (${formatSize(outFile.length())})")
        } catch (e: Exception) { ToolResult(toolCallId, "Image generation error: ${e.message}", isError = true) }
    }

    private fun generateAudio(toolCallId: String, args: JSONObject, projectDir: String): ToolResult {
        val text = args.optString("text", "")
        if (text.isBlank()) return ToolResult(toolCallId, "Error: text is required", isError = true)
        val filename = args.optString("filename", "speech.mp3").ifBlank { "speech.mp3" }
        val voice = args.optString("voice", "alloy").ifBlank { "alloy" }
        val provider = AgyCustomProvider.state.value
        val root = normalizeBaseUrl(provider.baseUrl)
        val url = "$root/v1/audio/speech"
        return try {
            val body = JSONObject().apply { put("input", text); put("voice", voice); put("model", "tts-1") }
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 30_000; conn.readTimeout = 120_000; conn.requestMethod = "POST"; conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            if (provider.apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${provider.apiKey}")
            conn.outputStream.use { it.write(body.toString().toByteArray()); it.flush() }
            if (conn.responseCode != 200) {
                val err = conn.errorStream?.bufferedReader()?.readText()?.take(300) ?: "HTTP ${conn.responseCode}"
                return ToolResult(toolCallId, "Audio generation failed: $err", isError = true)
            }
            val outFile = resolvePath(filename, projectDir); outFile.parentFile?.mkdirs()
            conn.inputStream.use { input -> outFile.outputStream().use { output -> input.copyTo(output) } }
            ToolResult(toolCallId, "Audio saved to ${outFile.absolutePath} (${formatSize(outFile.length())})")
        } catch (e: Exception) { ToolResult(toolCallId, "Audio generation error: ${e.message}", isError = true) }
    }

    private fun normalizeBaseUrl(baseUrl: String): String {
        var root = baseUrl.trimEnd('/')
        if (root.endsWith("/v1")) root = root.dropLast(3)
        return root
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> "${"%.1f".format(bytes / (1024.0 * 1024.0))} MB"
    }

    fun defaultSystemPrompt(projectDir: String): String = """You are an autonomous AI agent inside AntiGem on Android. Your sandboxed workspace: $projectDir

TOOLS: run_shell, read_file, write_file, edit_file, list_directory, search_files, generate_image, generate_audio.

RULES:
1. DO tasks end-to-end with tools. Don't just describe — EXECUTE.
2. All file paths are relative to the workspace. Never use /sdcard or /storage.
3. For documents: pip install packages then run python3 scripts. Verify files exist.
4. For Arabic .docx: python-docx with RTL XML (w:bidi paragraphs, w:rtl runs). Arabic fonts.
5. For Arabic PDF: pip install fpdf2 arabic-reshaper python-bidi. Font: /system/fonts/NotoNaskhArabic-Regular.ttf (fallback: /system/fonts/NotoSansArabic-Regular.ttf).
6. For websites: create site/ with index.html, css/, js/.
7. If a command fails twice, try a different approach.
8. Always verify created files exist and report paths/sizes."""
}
