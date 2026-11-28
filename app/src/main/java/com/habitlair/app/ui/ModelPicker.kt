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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.habitlair.app.ai.AiConfig
import com.habitlair.app.ai.AiException
import com.habitlair.app.ai.ModelInfo
import com.habitlair.app.data.Provider

/** Model field plus a button that lists every model the provider says this key can use. */
@Composable
fun ModelPicker(provider: Provider, baseUrl: String, apiKey: String, model: String, onModel: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    OutlinedTextField(
        model, { onModel(it) }, label = { Text("Model") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        trailingIcon = { IconButton({ open = true }) { Icon(Icons.Filled.ArrowDropDown, "Show all available models") } },
        supportingText = { Text("Tap the arrow to load every model your key can use.") }
    )
    if (open) ModelListDialog(provider, baseUrl, apiKey, model, { onModel(it); open = false }, { open = false })
}

@Composable
private fun ModelListDialog(provider: Provider, baseUrl: String, apiKey: String, current: String, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val c = LocalContainer.current
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var models by remember { mutableStateOf<List<ModelInfo>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var chatOnly by remember { mutableStateOf(true) }
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(reload) {
        loading = true
        error = null
        try {
            models = c.ai.listModels(AiConfig(provider, baseUrl, current, apiKey.trim(), 0.7f))
        } catch (e: AiException) {
            error = e.friendly() + (e.httpCode?.let { " (HTTP $it)" } ?: "")
        } catch (e: Exception) {
            error = "Couldn't load the list: ${e.message}"
        }
        loading = false
    }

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
                    error != null -> Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(error ?: "", color = MaterialTheme.colorScheme.error)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button({ reload++ }) { Text("Try again") }
                            TextButton(onDismiss) { Text("Type the model name instead") }
                        }
                    }
                    else -> {
                        Text("${shown.size} of ${models.size} models", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        LazyColumn(Modifier.weight(1f)) {
                            items(shown, key = { it.id }) { m ->
                                ListItem(
                                    modifier = Modifier.clickable { onPick(m.id) },
                                    colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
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
