@file:OptIn(ExperimentalMaterial3Api::class)

package com.habitlair.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.habitlair.app.ai.AiConfig
import com.habitlair.app.ai.AiException
import com.habitlair.app.ai.ModelInfo
import com.habitlair.app.data.Provider
import kotlinx.coroutines.delay

/**
 * Model field that asks the provider which models this key can use as soon as a key is entered,
 * says how many it found, and lets you pick from the full list (not just a few suggestions).
 */
@Composable
fun ModelPicker(provider: Provider, baseUrl: String, apiKey: String, model: String, onModel: (String) -> Unit) {
    val c = LocalContainer.current
    var open by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var models by remember { mutableStateOf<List<ModelInfo>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }
    val needsKey = provider == Provider.GEMINI || provider == Provider.OPENAI || provider == Provider.ANTHROPIC

    LaunchedEffect(provider, baseUrl, apiKey, reload) {
        models = emptyList()
        error = null
        if (needsKey && apiKey.isBlank()) { loading = false; return@LaunchedEffect }
        loading = true
        delay(600)   // wait while the key is still being typed or pasted
        try {
            models = c.ai.listModels(AiConfig(provider, baseUrl, model, apiKey.trim(), 0.7f))
        } catch (e: AiException) {
            error = e.friendly() + (e.httpCode?.let { " (HTTP $it)" } ?: "")
        } catch (e: Exception) {
            error = "Couldn't load the model list: ${e.message}"
        }
        loading = false
    }

    val chatModels = models.count { it.note != "not a chat model" }
    OutlinedTextField(
        model, { onModel(it) }, label = { Text("Model") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        trailingIcon = {
            if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else IconButton({ open = true }) { Icon(Icons.Filled.ArrowDropDown, "Show all available models") }
        },
        supportingText = {
            Text(
                when {
                    needsKey && apiKey.isBlank() -> "Enter your API key and the full model list loads here."
                    loading -> "Loading the models your key can use…"
                    error != null -> error ?: ""
                    models.isNotEmpty() -> "$chatModels chat models available (${models.size} in total). Tap the arrow to choose."
                    else -> "Tap the arrow to choose a model."
                },
                color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    )
    if (open) ModelListDialog(provider, models, loading, error, model, { reload++ }, { onModel(it); open = false }, { open = false })
}

@Composable
private fun ModelListDialog(
    provider: Provider, models: List<ModelInfo>, loading: Boolean, error: String?, current: String,
    onReload: () -> Unit, onPick: (String) -> Unit, onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    var chatOnly by remember { mutableStateOf(true) }
    val shown = models.filter { (!chatOnly || it.note != "not a chat model") && (query.isBlank() || it.id.contains(query, true) || it.label.contains(query, true)) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().padding(12.dp), shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("All available models", style = MaterialTheme.typography.titleLarge)
                        Text(provider.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onDismiss) { Icon(Icons.Filled.Close, "Close") }
                }
                OutlinedTextField(query, { query = it }, singleLine = true, label = { Text("Search models") }, leadingIcon = { Icon(Icons.Filled.Search, null) }, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Hide models that can't chat (embeddings, speech, images)", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(chatOnly, { chatOnly = it })
                }
                when {
                    loading -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    models.isEmpty() -> Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(error ?: "Enter your API key first, then the list loads.", color = MaterialTheme.colorScheme.error)
                        Button(onReload) { Text("Try again") }
                        if (provider.models.isNotEmpty()) {
                            Text("Common models you can still pick:", style = MaterialTheme.typography.labelLarge)
                            provider.models.forEach { m -> TextButton({ onPick(m) }) { Text(m) } }
                        }
                    }
                    else -> {
                        Text("${shown.size} of ${models.size} models", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        LazyColumn(Modifier.weight(1f)) {
                            items(shown, key = { it.id }) { m ->
                                ListItem(
                                    modifier = Modifier.clickable { onPick(m.id) },
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    headlineContent = { Text(m.id) },
                                    supportingContent = { Text(listOfNotNull(m.label.takeIf { it != m.id }, m.note).joinToString(" · ")) },
                                    trailingContent = { if (m.id == current) Icon(Icons.Filled.Check, "Selected") }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
