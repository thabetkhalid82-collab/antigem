package ai.antigem.ui.components

import ai.antigem.data.agent.agy.AgyCustomToolRunner
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Bottom sheet panel for managing workspace files in Antigravity Custom Provider chats.
 * Shows all files in the session workspace with Save/Share/ZIP actions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspacePanel(
    sessionId: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var files by remember { mutableStateOf<List<AgyCustomToolRunner.WorkspaceFile>>(emptyList()) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    // Load files
    LaunchedEffect(sessionId) {
        files = withContext(Dispatchers.IO) {
            AgyCustomToolRunner.listWorkspaceFiles(context, sessionId)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Workspace Files",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = "Close")
                }
            }

            Spacer(Modifier.height(8.dp))

            // Status message
            statusMessage?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            }

            if (files.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "No files in workspace yet.\nAsk the agent to create something!",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                // File list
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(max = 400.dp)
                ) {
                    items(files) { file ->
                        WorkspaceFileRow(
                            file = file,
                            onSave = {
                                scope.launch {
                                    val result = saveToDownloads(context, file)
                                    statusMessage = if (result) "Saved: ${file.name}" else "Failed to save ${file.name}"
                                }
                            },
                            onShare = {
                                shareFile(context, file)
                            }
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Action buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Download ZIP
                    Button(
                        onClick = {
                            scope.launch {
                                val result = exportWorkspaceZip(context, sessionId)
                                statusMessage = if (result != null) "ZIP saved: $result" else "ZIP export failed"
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Archive, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Download ZIP")
                    }

                    // Clear workspace
                    OutlinedButton(
                        onClick = { showClearConfirm = true },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Clear")
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }

    // Clear confirmation dialog
    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("Clear Workspace?") },
            text = { Text("This will delete all files in this session's workspace. This cannot be undone.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                AgyCustomToolRunner.clearAllWorkspaces(context)
                            }
                            files = emptyList()
                            statusMessage = "Workspace cleared"
                            showClearConfirm = false
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Clear All")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun WorkspaceFileRow(
    file: AgyCustomToolRunner.WorkspaceFile,
    onSave: () -> Unit,
    onShare: () -> Unit
) {
    val icon = iconForExtension(file.name)
    val sizeText = formatFileSize(file.size)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = file.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${file.relativePath} · $sizeText",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(onClick = onSave) {
                Icon(Icons.Default.Download, contentDescription = "Save to Downloads", modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = onShare) {
                Icon(Icons.Default.Share, contentDescription = "Share", modifier = Modifier.size(20.dp))
            }
        }
    }
}

private fun iconForExtension(filename: String): ImageVector {
    val ext = filename.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "pdf" -> Icons.Default.PictureAsPdf
        "docx", "doc" -> Icons.Default.Description
        "xlsx", "xls", "csv" -> Icons.Default.TableChart
        "pptx", "ppt" -> Icons.Default.Slideshow
        "png", "jpg", "jpeg", "gif", "svg", "webp" -> Icons.Default.Image
        "mp4", "mov", "avi" -> Icons.Default.VideoFile
        "mp3", "wav", "ogg", "aac" -> Icons.Default.AudioFile
        "zip", "tar", "gz" -> Icons.Default.FolderZip
        "html", "htm" -> Icons.Default.Language
        "py", "js", "ts", "java", "kt", "sh" -> Icons.Default.Code
        else -> Icons.Default.InsertDriveFile
    }
}

private fun formatFileSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "${"%.1f".format(bytes / (1024.0 * 1024.0))} MB"
}

private suspend fun saveToDownloads(context: Context, file: AgyCustomToolRunner.WorkspaceFile): Boolean = withContext(Dispatchers.IO) {
    try {
        val sourceFile = File(file.absolutePath)
        if (!sourceFile.exists()) return@withContext false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Use MediaStore for API 29+
            val contentValues = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, sanitizeFilename(file.name))
                put(MediaStore.Downloads.MIME_TYPE, getMimeType(file.name))
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/AntiGem")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), contentValues)
                ?: return@withContext false
            context.contentResolver.openOutputStream(uri)?.use { output ->
                sourceFile.inputStream().use { input -> input.copyTo(output) }
            } ?: return@withContext false
        } else {
            // Direct file write for older Android
            val downloadsDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "AntiGem")
            if (!downloadsDir.exists()) downloadsDir.mkdirs()
            val outFile = File(downloadsDir, sanitizeFilename(file.name))
            sourceFile.copyTo(outFile, overwrite = true)
        }
        true
    } catch (e: Exception) {
        false
    }
}

private fun shareFile(context: Context, file: AgyCustomToolRunner.WorkspaceFile) {
    try {
        val sourceFile = File(file.absolutePath)
        if (!sourceFile.exists()) return
        val authority = "${context.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, sourceFile)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = getMimeType(file.name)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Share ${file.name}"))
    } catch (_: Exception) {}
}

private suspend fun exportWorkspaceZip(context: Context, sessionId: String): String? = withContext(Dispatchers.IO) {
    try {
        val workspace = AgyCustomToolRunner.workspaceFor(context, sessionId)
        if (!workspace.exists()) return@withContext null

        val zipName = "workspace_${sessionId.take(8)}.zip"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val contentValues = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, zipName)
                put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/AntiGem")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), contentValues)
                ?: return@withContext null
            context.contentResolver.openOutputStream(uri)?.use { outputStream ->
                ZipOutputStream(outputStream).use { zipOut ->
                    workspace.walkTopDown().filter { it.isFile }.forEach { file ->
                        val entryName = file.relativeTo(workspace).path
                        zipOut.putNextEntry(ZipEntry(entryName))
                        val buffer = ByteArray(8192)
                        file.inputStream().use { input ->
                            var read: Int
                            while (input.read(buffer).also { read = it } != -1) {
                                zipOut.write(buffer, 0, read)
                            }
                        }
                        zipOut.closeEntry()
                    }
                }
            } ?: return@withContext null
        } else {
            val downloadsDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "AntiGem")
            if (!downloadsDir.exists()) downloadsDir.mkdirs()
            val zipFile = File(downloadsDir, zipName)
            FileOutputStream(zipFile).use { fileOut ->
                ZipOutputStream(fileOut).use { zipOut ->
                    workspace.walkTopDown().filter { it.isFile }.forEach { file ->
                        val entryName = file.relativeTo(workspace).path
                        zipOut.putNextEntry(ZipEntry(entryName))
                        val buffer = ByteArray(8192)
                        file.inputStream().use { input ->
                            var read: Int
                            while (input.read(buffer).also { read = it } != -1) {
                                zipOut.write(buffer, 0, read)
                            }
                        }
                        zipOut.closeEntry()
                    }
                }
            }
        }
        zipName
    } catch (e: Exception) {
        null
    }
}

private fun sanitizeFilename(name: String): String {
    return name.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(200)
}

private fun getMimeType(filename: String): String {
    val ext = filename.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "pdf" -> "application/pdf"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "html", "htm" -> "text/html"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "svg" -> "image/svg+xml"
        "mp4" -> "video/mp4"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "zip" -> "application/zip"
        "csv" -> "text/csv"
        "json" -> "application/json"
        "txt" -> "text/plain"
        else -> "application/octet-stream"
    }
}
