package ai.antigem.ui.settings.agents

import ai.antigem.data.agent.agy.AgyChatBackend
import ai.antigem.data.agent.agy.AgyCustomProvider
import ai.antigem.data.agent.agy.AgyProvider
import ai.antigem.i18n.L
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.components.*
import ai.antigem.ui.settings.homeValue
import ai.antigem.ui.settings.search.SearchableSetting
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

private enum class ProviderAction { ENABLE, ACCOUNT, REPLACE, DELETE, RETRY }

@Composable
internal fun AgyProviderPage(backend: AgyChatBackend) {
    val state = AgyProvider.state.homeValue()
    val customState = AgyCustomProvider.state.homeValue()
    val uri = LocalUriHandler.current
    val supported = AgyProvider.supported()
    var input by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<ProviderAction?>(null) }
    val editable = supported && !state.busy
    AgentEditGuard(input.isNotEmpty()) { input = ""; confirm = null }
    fun save() {
        AgyProvider.save(input)
        input = ""
    }

    AgentColumn {
        // --- Existing Gemini BYOK / Google Account section ---
        if (!supported) {
            AgentCard { Text(L.agyProvider.local) }
        } else {
            SettingsCardRow {
                Column(Modifier.fillMaxWidth().selectableGroup()) {
                    SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyProvider.account) {
                        CheckedSetting(L.agyProvider.account, !state.enabled && !customState.enabled, enabled = editable) {
                            if (state.enabled) confirm = ProviderAction.ACCOUNT
                            if (customState.enabled) AgyCustomProvider.setEnabled(false)
                        }
                    }
                    SettingsRule()
                    SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyProvider.gemini, keywords = "google ai studio byok") {
                        CheckedSetting(L.agyProvider.gemini, state.enabled, enabled = editable && state.saved) {
                            if (!state.enabled) confirm = ProviderAction.ENABLE
                            if (customState.enabled) AgyCustomProvider.setEnabled(false)
                        }
                    }
                    Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(L.agyProvider.billing, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        state.problem?.let {
                            Text(when (it) {
                                AgyProvider.Problem.STORAGE -> L.agyProvider.storage
                                AgyProvider.Problem.RESTART -> L.agyProvider.failed
                                AgyProvider.Problem.RUNNING -> L.agyProvider.running
                            }, color = MaterialTheme.colorScheme.error)
                        }
                        if (state.pending && !state.busy) {
                            SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyProvider.restart) {
                                TextButton(onClick = { confirm = ProviderAction.RETRY }) { Text(L.agyProvider.restart) }
                            }
                        }
                    }
                }
            }
            AgentCard {
                if (state.saved) SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyProvider.saved) {
                    Text(L.agyProvider.saved, style = MaterialTheme.typography.titleMedium)
                }
                if (!state.enabled) Text(L.agyProvider.inactive, style = MaterialTheme.typography.bodySmall)
                SearchableSetting(SettingsSection.AGY_PROVIDER, L.common.apiKey, keywords = "google ai studio gemini") {
                    OutlinedTextField(
                        value = input, onValueChange = { input = it }, enabled = editable,
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(L.common.apiKey) },
                        placeholder = { if (state.saved) Text("••••••••") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
                    )
                }
                val valid = input.trim().let { it.isNotEmpty() && it.length <= 512 && it.all { c -> c.code in 33..126 } }
                if (state.saved) {
                    SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyProvider.replace) {
                        Button(enabled = editable && valid, onClick = { confirm = ProviderAction.REPLACE }) { Text(L.agyProvider.replace) }
                    }
                    SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyProvider.remove) {
                        TextButton(enabled = editable, onClick = { confirm = ProviderAction.DELETE }) {
                            Text(L.agyProvider.remove, color = MaterialTheme.colorScheme.error)
                        }
                    }
                } else {
                    SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyProvider.save) {
                        Button(enabled = editable && valid, onClick = { save() }) { Text(L.agyProvider.save) }
                    }
                }
                SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyProvider.create) {
                    TextButton(onClick = { uri.openUri("https://aistudio.google.com/apikey") }) { Text(L.agyProvider.create) }
                }
            }
            if (state.enabled && !state.pending) {
                val models = backend.availableModels.homeValue()
                val fetching = backend.isRefreshingModels.homeValue()
                AgentCard {
                    SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyProvider.models) {
                        Text(L.agyProvider.models, style = MaterialTheme.typography.titleMedium)
                    }
                    if (fetching) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else if (models.isEmpty()) Text(L.agyProvider.empty)
                    models.map { it.displayName }.distinct().forEach { Text(it) }
                    SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyProvider.refresh) {
                        TextButton(enabled = !fetching && editable, onClick = { backend.refreshQuotas(force = true) }) {
                            Text(L.agyProvider.refresh)
                        }
                    }
                }
            }
        }

        // --- Custom Provider section (OpenAI / Anthropic compatible endpoints) ---
        CustomProviderSection(customState)
    }
    confirm?.let { action ->
        val deleting = action == ProviderAction.DELETE
        val replace = action == ProviderAction.REPLACE
        val restart = state.enabled || (!deleting && !replace)
        val title = when (action) {
            ProviderAction.ENABLE -> L.agyProvider.gemini
            ProviderAction.ACCOUNT -> L.agyProvider.account
            ProviderAction.DELETE -> L.agyProvider.remove
            ProviderAction.REPLACE -> L.agyProvider.replace
            ProviderAction.RETRY -> L.agyProvider.restart
        }
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text(title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (deleting) Text(L.agyProvider.deleteWarning)
                    if (replace) Text(L.agyProvider.replaceWarning)
                    if (deleting && state.enabled) Text(L.agyProvider.deleteActive)
                    if (action == ProviderAction.ENABLE) Text(L.agyProvider.billing)
                    if (restart) Text(L.agyProvider.restartWarning)
                }
            },
            confirmButton = {
                Button(enabled = editable, onClick = {
                    confirm = null
                    when (action) {
                        ProviderAction.ENABLE -> AgyProvider.select(true)
                        ProviderAction.ACCOUNT -> AgyProvider.select(false)
                        ProviderAction.REPLACE -> save()
                        ProviderAction.DELETE -> { input = ""; AgyProvider.delete() }
                        ProviderAction.RETRY -> AgyProvider.retry()
                    }
                }) { Text(if (restart) L.agyProvider.restart else title) }
            }, dismissButton = { TextButton(onClick = { confirm = null }) { Text(L.common.cancel) } })
    }
}

@Composable
private fun CustomProviderSection(state: AgyCustomProvider.State) {
    var baseUrl by remember(state.baseUrl) { mutableStateOf(state.baseUrl) }
    var apiKey by remember(state.apiKey) { mutableStateOf(state.apiKey) }
    var modelInput by remember { mutableStateOf("") }

    AgentCard {
        SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyCustomProvider.title,
            hint = L.agyCustomProvider.hint,
            keywords = "custom openai anthropic ollama freellmapi localhost") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(L.agyCustomProvider.title, style = MaterialTheme.typography.titleMedium)
                    Text(L.agyCustomProvider.hint, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(
                    checked = state.enabled,
                    onCheckedChange = { enabled ->
                        AgyCustomProvider.setEnabled(enabled)
                    }
                )
            }
        }

        if (state.enabled) {
            Spacer(Modifier.height(16.dp))

            // Protocol selector
            SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyCustomProvider.protocol,
                keywords = "openai anthropic api format") {
                Text(L.agyCustomProvider.protocol, style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AgyCustomProvider.Protocol.entries.filter { it != AgyCustomProvider.Protocol.GEMINI }.forEach { proto ->
                        FilterChip(
                            selected = state.protocol == proto,
                            onClick = { AgyCustomProvider.setProtocol(proto) },
                            label = { Text(when (proto) {
                                AgyCustomProvider.Protocol.OPENAI -> "OpenAI-compatible"
                                AgyCustomProvider.Protocol.ANTHROPIC -> "Anthropic-compatible"
                                else -> proto.label
                            }) }
                        )
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            // Base URL
            SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyCustomProvider.baseUrl,
                keywords = "url endpoint localhost server") {
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(L.agyCustomProvider.baseUrl) },
                    placeholder = { Text(when (state.protocol) {
                        AgyCustomProvider.Protocol.OPENAI -> "http://localhost:3001/v1"
                        AgyCustomProvider.Protocol.ANTHROPIC -> "http://localhost:3001"
                        else -> "http://localhost:3001"
                    }) },
                    supportingText = { Text(L.agyCustomProvider.baseUrlHint, style = MaterialTheme.typography.bodySmall) }
                )
                Spacer(Modifier.height(4.dp))
                Button(
                    onClick = { AgyCustomProvider.setBaseUrl(baseUrl) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = baseUrl.isNotBlank()
                ) { Text(L.common.save) }
            }

            Spacer(Modifier.height(8.dp))

            // API Key
            SearchableSetting(SettingsSection.AGY_PROVIDER, L.common.apiKey,
                keywords = "custom api key freellmapi") {
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(L.common.apiKey) },
                    placeholder = { Text("freellmapi-...") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
                )
                Spacer(Modifier.height(4.dp))
                Button(
                    onClick = { AgyCustomProvider.setApiKey(apiKey) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(L.common.save) }
            }

            Spacer(Modifier.height(16.dp))

            // Models management
            SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyCustomProvider.models,
                keywords = "model id add custom") {
                Text(L.agyCustomProvider.models, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))

                // Model input with add button
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = modelInput,
                        onValueChange = { modelInput = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text(L.agyCustomProvider.modelId) },
                        placeholder = { Text("auto, qwen3.6-27b, ...") }
                    )
                    Spacer(Modifier.width(8.dp))
                    IconButton(
                        onClick = {
                            if (modelInput.isNotBlank()) {
                                AgyCustomProvider.addModel(modelInput)
                                modelInput = ""
                            }
                        },
                        enabled = modelInput.isNotBlank()
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Add model")
                    }
                }
            }

            // Fetch models button
            SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyCustomProvider.fetchModels) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = { AgyCustomProvider.fetchModels() },
                        enabled = !state.fetchingModels && baseUrl.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) { Text(L.agyCustomProvider.fetchModels) }
                }
                if (state.fetchingModels) {
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                state.fetchError?.let { err ->
                    Spacer(Modifier.height(4.dp))
                    Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }

            // Saved models list
            if (state.models.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                state.models.forEach { model ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = state.selectedModelId == model.id,
                                onClick = { AgyCustomProvider.selectModel(model.id) }
                            )
                            Column {
                                Text(model.id, style = MaterialTheme.typography.bodyLarge)
                                if (model.name != model.id) {
                                    Text(model.name, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        IconButton(onClick = { AgyCustomProvider.removeModel(model.id) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Remove",
                                tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }

            // Active indicator
            if (state.enabled && state.hasModels) {
                Spacer(Modifier.height(12.dp))
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                ) {
                    Text(
                        L.agyCustomProvider.active,
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }

            // Workspace cleanup
            Spacer(Modifier.height(16.dp))
            WorkspaceCleanupSection()
        }
    }
}

@Composable
private fun WorkspaceCleanupSection() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var sizeText by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val bytes = ai.antigem.data.agent.agy.AgyCustomToolRunner.totalWorkspaceSize(ctx)
        sizeText = when {
            bytes <= 0 -> "0 B"
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "${bytes / 1024} KB"
            else -> "${"%.1f".format(bytes / (1024.0 * 1024.0))} MB"
        }
    }
    SearchableSetting(SettingsSection.AGY_PROVIDER, L.agyCustomProvider.clearWorkspaces,
        hint = L.agyCustomProvider.clearWorkspacesHint,
        keywords = "workspace cleanup storage temporary files") {
        Column {
            Text("${L.agyCustomProvider.workspaceSize}: $sizeText", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(4.dp))
            TextButton(onClick = {
                ai.antigem.data.agent.agy.AgyCustomToolRunner.clearAllWorkspaces(ctx)
                sizeText = "0 B"
            }) {
                Text(L.agyCustomProvider.clearWorkspaces, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
