@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.habitlair.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.habitlair.app.ai.AiConfig
import com.habitlair.app.ai.AiException
import com.habitlair.app.ai.AiParser
import com.habitlair.app.ai.describe
import com.habitlair.app.data.AppSettings
import com.habitlair.app.data.Attachment
import com.habitlair.app.data.ChatMessage
import com.habitlair.app.data.Provider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun copyToClipboard(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("HabitLair chat", text))
    Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
}

// ---- light markdown: **bold**, *italic*, `code`, # headings, - bullets, ``` fences ----

private fun AnnotatedString.Builder.appendInline(s: String, boldAll: Boolean, codeBg: Color) {
    fun body() {
        var i = 0
        while (i < s.length) {
            if (s.startsWith("**", i)) {
                val end = s.indexOf("**", i + 2)
                if (end > i + 2) { withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(s.substring(i + 2, end)) }; i = end + 2 } else { append("**"); i += 2 }
            } else if (s[i] == '`') {
                val end = s.indexOf('`', i + 1)
                if (end > i + 1) { withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg)) { append(s.substring(i + 1, end)) }; i = end + 1 } else { append('`'); i++ }
            } else if (s[i] == '*') {
                val end = s.indexOf('*', i + 1)
                if (end > i + 1) { withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(s.substring(i + 1, end)) }; i = end + 1 } else { append('*'); i++ }
            } else { append(s[i]); i++ }
        }
    }
    if (boldAll) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { body() } else body()
}

private fun markdown(text: String, codeBg: Color): AnnotatedString = buildAnnotatedString {
    var inFence = false
    val lines = text.split('\n')
    lines.forEachIndexed { li, raw ->
        val isFence = raw.trimStart().startsWith("```")
        if (isFence) {
            inFence = !inFence
        } else {
            if (inFence) {
                withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg)) { append(raw) }
            } else {
                var line = raw
                var bold = false
                val h = Regex("^#{1,6}\\s+").find(line)
                val b = Regex("^\\s*[-*]\\s+").find(line)
                if (h != null) { line = line.substring(h.range.last + 1); bold = true }
                else if (b != null) line = "• " + line.substring(b.range.last + 1)
                appendInline(line, bold, codeBg)
            }
            if (li < lines.lastIndex) append('\n')
        }
    }
}

@Composable
fun AiChatScreen(nav: NavController) {
    val vm = appViewModel { ChatViewModel(it) }
    val container = LocalContainer.current
    val ctx = LocalContext.current
    val media = container.media
    val messages by vm.messages.collectAsStateWithLifecycle()
    val sending by vm.sending.collectAsStateWithLifecycle()
    val status by vm.status.collectAsStateWithLifecycle()
    val configured by vm.configured.collectAsStateWithLifecycle()
    val habitNames by vm.habitNames.collectAsStateWithLifecycle()
    val taskNames by vm.taskNames.collectAsStateWithLifecycle()
    val appSettings: AppSettings? by container.settings.flow.collectAsStateWithLifecycle(initialValue = null)
    val handoff by container.chatPrompt.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var input by rememberSaveable { mutableStateOf("") }
    var original by remember { mutableStateOf<String?>(null) }
    var rewriting by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var showSetup by remember { mutableStateOf(false) }
    var showCamera by remember { mutableStateOf(false) }
    var attachMenu by remember { mutableStateOf(false) }
    var replyTo by remember { mutableStateOf<ChatMessage?>(null) }
    val pending = remember { mutableStateListOf<Attachment>() }

    LaunchedEffect(handoff) { handoff?.let { input = it; container.chatPrompt.value = null } }
    LaunchedEffect(Unit) { vm.toasts.collect { snack.showSnackbar(it) } }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refreshStatus() }
    // First time in the AI tab without a connected AI: ask the person to set one up
    LaunchedEffect(configured, appSettings?.aiSetupSeen) { if (configured == false && appSettings?.aiSetupSeen == false) showSetup = true }
    LaunchedEffect(messages.size, sending) {
        val n = messages.size + if (sending) 1 else 0
        if (n > 0) listState.animateScrollToItem(n - 1)
    }

    fun importUri(uri: Uri) {
        scope.launch {
            try { pending.add(withContext(Dispatchers.IO) { media.copyIn(uri, kindOf(ctx.contentResolver.getType(uri))) }) }
            catch (e: Exception) { snack.showSnackbar("Couldn't attach that file: ${e.message}") }
        }
    }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(8)) { uris -> uris.forEach { importUri(it) } }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> uris.forEach { importUri(it) } }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snack) },
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Column { Text("AI"); Text(status, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1) } },
                actions = {
                    IconButton({ nav.navigate("aihistory") }) { Icon(Icons.Filled.History, "AI change history") }
                    IconButton({ confirmClear = true }, enabled = messages.isNotEmpty()) { Icon(Icons.Filled.DeleteSweep, "Clear conversation") }
                }
            )
        },
        bottomBar = {
            if (configured == true) Surface(tonalElevation = 3.dp) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    replyTo?.let { r ->
                        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(12.dp)).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.AutoMirrored.Filled.Reply, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(if (r.role == "user") "Replying to you" else "Replying to AI", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                Text(r.text.replace('\n', ' '), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                            }
                            IconButton({ replyTo = null }, Modifier.size(32.dp)) { Icon(Icons.Filled.Close, "Cancel reply", Modifier.size(18.dp)) }
                        }
                    }
                    if (pending.isNotEmpty()) AttachmentGrid(pending, onRemove = { a -> pending.remove(a); File(a.path).delete() })
                    if (original != null) TextButton({ input = original ?: input; original = null }) {
                        Icon(Icons.Filled.Undo, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Undo rewrite")
                    }
                    Row(verticalAlignment = Alignment.Bottom) {
                        Box {
                            IconButton({ attachMenu = true }) { Icon(Icons.Filled.AddCircleOutline, "Attach") }
                            DropdownMenu(attachMenu, { attachMenu = false }) {
                                DropdownMenuItem({ Text("Photos") }, { attachMenu = false; photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }, leadingIcon = { Icon(Icons.Filled.PhotoLibrary, null) })
                                DropdownMenuItem({ Text("Camera") }, { attachMenu = false; showCamera = true }, leadingIcon = { Icon(Icons.Filled.CameraAlt, null) })
                                DropdownMenuItem({ Text("Files") }, { attachMenu = false; filePicker.launch(arrayOf("*/*")) }, leadingIcon = { Icon(Icons.Filled.AttachFile, null) })
                            }
                        }
                        OutlinedTextField(
                            value = input, onValueChange = { input = it; original = null }, modifier = Modifier.weight(1f),
                            placeholder = { Text("Message the AI") }, maxLines = 6,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                            trailingIcon = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    DictateButton { input = appendSpoken(input, it); original = null }
                                    if (rewriting) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                    else IconButton({
                                        if (input.isBlank()) return@IconButton
                                        scope.launch {
                                            rewriting = true
                                            try {
                                                val before = input
                                                val r = vm.rewrite(before)
                                                if (r.isNotBlank()) { original = before; input = r }
                                            } catch (e: AiException) { snack.showSnackbar(e.friendly()) }
                                            catch (e: Exception) { snack.showSnackbar("Rewrite failed: ${e.message}") }
                                            finally { rewriting = false }
                                        }
                                    }, enabled = input.isNotBlank(), modifier = Modifier.size(36.dp)) { Icon(Icons.Filled.AutoFixHigh, "Improve my prompt with AI", Modifier.size(20.dp)) }
                                }
                            }
                        )
                        Spacer(Modifier.width(6.dp))
                        FilledIconButton(
                            { vm.send(input, pending.toList(), replyTo); input = ""; pending.clear(); replyTo = null; original = null },
                            enabled = (input.isNotBlank() || pending.isNotEmpty()) && !sending && !rewriting
                        ) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
                    }
                }
            }
        }
    ) { pv ->
        when (configured) {
            null -> Box(Modifier.padding(pv).fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            false -> Column(
                Modifier.padding(pv).fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center
            ) {
                Icon(Icons.Filled.CloudOff, null, Modifier.size(56.dp), MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(16.dp))
                Text("Connect your AI", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(8.dp))
                Text("The AI chat works only with your own AI account (an API key). Until one is connected, the chat stays off.", color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Spacer(Modifier.height(20.dp))
                Button({ showSetup = true }) { Text("Set up AI") }
            }
            else -> LazyColumn(Modifier.padding(pv).fillMaxSize(), state = listState, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (messages.isEmpty()) item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("How can I help?", style = MaterialTheme.typography.titleLarge)
                        Text("Ask anything, attach photos or files, or describe your routine. I only create or change things in HabitLair after you confirm, and every change can be undone.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("Here's my daily routine: ", "Help me build a study routine for ", "Break down this task: ", "Review my progress and streaks").forEach { s ->
                                SuggestionChip({ input = s }, { Text(s.trim().removeSuffix(":")) })
                            }
                        }
                    }
                }
                val lastId = messages.lastOrNull()?.id
                items(messages, key = { it.id }) { m ->
                    MessageBubble(
                        m = m, all = messages, isLast = m.id == lastId, vm = vm, habitNames = habitNames, taskNames = taskNames,
                        onCopy = { copyToClipboard(ctx, if (m.role == "error") m.text.substringBefore(ERROR_SEP) else m.text) },
                        onReply = { replyTo = m },
                        onRetry = { vm.retry(m.id) }
                    )
                }
                if (sending) item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp))
                        Text("Thinking…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
    if (showSetup) AiSetupSheet { saved ->
        showSetup = false
        scope.launch { container.settings.update { it.copy(aiSetupSeen = true) } }
        if (saved) vm.refreshStatus()
    }
    if (showCamera) CameraCaptureDialog(
        onCaptured = { f, kind -> pending.add(media.attachmentFor(f, kind)); showCamera = false },
        onDismiss = { showCamera = false }
    )
    if (confirmClear) ConfirmDialog("Clear conversation?", "Messages are removed. Changes the AI already applied stay, and can still be undone from AI change history.", "Clear",
        { vm.clearChat(); confirmClear = false }, { confirmClear = false })
}

@Composable
private fun MessageBubble(
    m: ChatMessage, all: List<ChatMessage>, isLast: Boolean, vm: ChatViewModel,
    habitNames: Map<Long, String>, taskNames: Map<Long, String>,
    onCopy: () -> Unit, onReply: () -> Unit, onRetry: () -> Unit
) {
    val user = m.role == "user"
    val error = m.role == "error"
    val codeBg = MaterialTheme.colorScheme.surfaceContainerHighest
    val files = remember(m.attachments) { decodeAtts(m.attachments) }
    val quoted = m.replyToId?.let { id -> all.firstOrNull { it.id == id } }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (user) Alignment.End else Alignment.Start, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Surface(
            shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = if (user) 18.dp else 4.dp, bottomEnd = if (user) 4.dp else 18.dp),
            color = when { error -> MaterialTheme.colorScheme.errorContainer; user -> MaterialTheme.colorScheme.primaryContainer; else -> MaterialTheme.colorScheme.surfaceContainerHigh },
            modifier = Modifier.widthIn(max = 330.dp)
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (quoted != null) Row(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.12f), RoundedCornerShape(8.dp)).padding(8.dp)) {
                    Text(quoted.text.substringBefore(ERROR_SEP).replace('\n', ' '), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                }
                if (files.isNotEmpty()) AttachmentGrid(files)
                if (error) {
                    Text(m.text.substringBefore(ERROR_SEP), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onErrorContainer)
                    val detail = m.text.substringAfter(ERROR_SEP, "")
                    if (detail.isNotBlank()) Text("Details: $detail", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f))
                    FilledTonalButton(onRetry) { Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Try again") }
                } else if (m.text.isNotBlank()) {
                    SelectionContainer { Text(if (user) AnnotatedString(m.text) else markdown(m.text, codeBg), style = MaterialTheme.typography.bodyLarge) }
                }
            }
        }
        if (!error) Row(horizontalArrangement = Arrangement.spacedBy(0.dp)) {
            IconButton(onCopy, Modifier.size(32.dp)) { Icon(Icons.Filled.ContentCopy, "Copy message", Modifier.size(16.dp), MaterialTheme.colorScheme.onSurfaceVariant) }
            IconButton(onReply, Modifier.size(32.dp)) { Icon(Icons.AutoMirrored.Filled.Reply, "Reply to this message", Modifier.size(16.dp), MaterialTheme.colorScheme.onSurfaceVariant) }
            if (isLast) IconButton(onRetry, Modifier.size(32.dp)) { Icon(Icons.Filled.Refresh, if (user) "Send again" else "Regenerate answer", Modifier.size(16.dp), MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        if (!user && !error && m.proposalJson != null) ProposalCard(m, vm, habitNames, taskNames)
    }
}

@Composable
private fun ProposalCard(m: ChatMessage, vm: ChatViewModel, habitNames: Map<Long, String>, taskNames: Map<Long, String>) {
    val proposal = remember(m.proposalJson) { m.proposalJson?.let { AiParser.proposalFromJson(it) } } ?: return
    val checks = remember(m.id) { mutableStateListOf<Boolean>().apply { repeat(proposal.actions.size) { add(true) } } }
    val pending = m.proposalStatus == "pending"
    val count = checks.count { it }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(proposal.summary, style = MaterialTheme.typography.titleSmall)
            Text(
                when (m.proposalStatus) { "pending" -> "Proposal: nothing has changed yet"; "applied" -> "Applied"; "undone" -> "Applied, then undone"; else -> "Not applied" },
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary
            )
            proposal.actions.forEachIndexed { i, a ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (pending) Checkbox(checks[i], { checks[i] = it })
                    Text((if (pending) "" else "• ") + a.describe(habitNames, taskNames), style = MaterialTheme.typography.bodyMedium)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                if (pending) {
                    TextButton({ vm.dismiss(m.id) }) { Text("Not now") }
                    Button({ vm.apply(m.id, checks.indices.filter { checks[it] }.toSet()) }, enabled = count > 0) { Text("Apply ($count)") }
                } else if (m.proposalStatus == "applied" && m.changeId != null) {
                    OutlinedButton({ vm.undo(m.changeId) }) { Icon(Icons.Filled.Undo, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Undo") }
                }
            }
        }
    }
}

@Composable
fun AiHistoryScreen(nav: NavController) {
    val vm = appViewModel { ChatViewModel(it) }
    val changes by vm.changes.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    var confirm by remember { mutableStateOf<Long?>(null) }
    val fmt = remember { SimpleDateFormat("EEE d MMM, HH:mm", Locale.getDefault()) }
    LaunchedEffect(Unit) { vm.toasts.collect { snack.showSnackbar(it) } }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snack) },
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0), title = { Text("AI change history") },
                navigationIcon = { IconButton({ nav.popBackStack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } }
            )
        }
    ) { pv ->
        LazyColumn(Modifier.padding(pv)) {
            if (changes.isEmpty()) item { EmptyState(Icons.Filled.History, "No AI changes yet. When you apply a proposal from the chat it is saved here so you can undo it.") }
            items(changes, key = { it.id }) { c ->
                ListItem(
                    headlineContent = { Text(c.summary) },
                    supportingContent = { Text(fmt.format(Date(c.createdAt)) + if (c.undone) " · undone" else "") },
                    trailingContent = { if (!c.undone) OutlinedButton({ confirm = c.id }) { Text("Undo") } }
                )
                HorizontalDivider()
            }
        }
    }
    confirm?.let { id ->
        ConfirmDialog("Undo this change?", "Everything this change created is removed, and anything it edited or deleted is restored to how it was.", "Undo",
            { vm.undo(id); confirm = null }, { confirm = null })
    }
}


/** First-run setup: pick a provider, paste a key, choose from every available model, test and save. */
@Composable
private fun AiSetupSheet(onClose: (saved: Boolean) -> Unit) {
    val c = LocalContainer.current
    val scope = rememberCoroutineScope()
    var provider by remember { mutableStateOf(Provider.GEMINI) }
    var key by remember { mutableStateOf("") }
    var model by remember { mutableStateOf(Provider.GEMINI.defaultModel) }
    var base by remember { mutableStateOf(Provider.CUSTOM.defaultBase) }
    var show by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    val baseUrl = if (provider == Provider.CUSTOM) base.trim() else provider.defaultBase

    suspend fun save() {
        withContext(Dispatchers.IO) { c.secure.set(provider, key.trim()) }
        c.settings.update { it.copy(provider = provider, models = it.models + (provider to model.trim()), customBaseUrl = if (provider == Provider.CUSTOM) base.trim() else it.customBaseUrl, aiSetupSeen = true) }
    }

    LairSheet({ onClose(false) }) {
        Text("Connect your AI", style = MaterialTheme.typography.titleLarge)
        Text("HabitLair uses your own AI account (bring your own key). The key is stored encrypted on this phone only.", style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Provider.entries.forEach { p -> FilterChip(provider == p, { provider = p; model = p.defaultModel; message = null; failed = false }, { Text(p.label) }) }
        }
        if (provider == Provider.CUSTOM) OutlinedTextField(base, { base = it }, label = { Text("Base URL (OpenAI-compatible)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            key, { key = it.trim() }, label = { Text("API key" + if (provider == Provider.CUSTOM || provider == Provider.OPENROUTER) " (optional)" else "") }, singleLine = true,
            visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
            trailingIcon = { IconButton({ show = !show }) { Icon(if (show) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, if (show) "Hide key" else "Show key") } }
        )
        ModelPicker(provider, baseUrl, key, model) { model = it }
        message?.let {
            Text(it, color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
        }
        Button(
            enabled = !busy && (key.isNotBlank() || provider == Provider.CUSTOM) && model.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                busy = true; message = null; failed = false
                scope.launch {
                    try {
                        val r = c.ai.test(AiConfig(provider, baseUrl, model.trim(), key.trim(), 0.7f))
                        save()
                        message = "Connected · ${r.model} · ${r.ms} ms"
                        busy = false
                        onClose(true)
                    } catch (e: AiException) {
                        failed = true; message = e.friendly(); busy = false
                    } catch (e: Exception) {
                        failed = true; message = "Something went wrong: ${e.message}"; busy = false
                    }
                }
            }
        ) {
            if (busy) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary); Spacer(Modifier.width(8.dp)) }
            Text(if (busy) "Testing…" else "Test and save")
        }
        if (failed) OutlinedButton({ scope.launch { save(); onClose(true) } }, Modifier.fillMaxWidth()) { Text("Save anyway") }
        TextButton({ onClose(false) }, Modifier.fillMaxWidth()) { Text("Skip for now") }
    }
}
