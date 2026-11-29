package com.habitlair.app.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.habitlair.app.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

data class AiOutcome<T>(val value: T, val source: String, val note: String?)

/** The AI is only used when an API is connected: there is no built-in fallback. */
class AiService(
    private val db: AppDatabase,
    private val settings: SettingsStore,
    private val secure: SecureKeyStore,
    private val client: AiClient
) {
    fun configFrom(s: AppSettings): AiConfig =
        AiConfig(s.provider, s.baseUrl, s.modelFor(s.provider), secure.get(s.provider), s.temperature)

    /** Null config means no API is connected. */
    private suspend fun activeConfig(): Pair<AppSettings, AiConfig?> = withContext(Dispatchers.IO) {
        val s = settings.current()
        val c = configFrom(s)   // reads the encrypted key store, so keep it off the main thread
        s to if (c.apiKey.isBlank() && c.provider != Provider.CUSTOM) null else c
    }

    private val stopWords = setOf(
        "the", "and", "for", "are", "was", "were", "did", "does", "have", "has", "had", "when", "where", "what", "which", "who", "why", "how",
        "that", "this", "with", "from", "about", "went", "going", "gone", "tell", "show", "find", "search", "look", "remember", "write", "wrote",
        "journal", "entry", "entries", "diary", "note", "notes", "please", "can", "could", "you", "your", "mine", "my", "me", "any", "all", "last",
        "time", "day", "days", "ago", "into", "there", "then", "them", "they", "their", "been", "was", "also", "just", "some", "many", "much", "more"
    )

    /**
     * Finds journal entries that match the words of the question, so "when did I go to Karachi?" can be answered
     * from the whole journal and not only the latest entries. Matching entries are listed with full dates.
     */
    private suspend fun journalSearch(question: String): String {
        val words = Regex("[\\p{L}\\p{N}]{3,}").findAll(question.lowercase()).map { it.value }.filter { it !in stopWords }.distinct().toList()
        val all = db.journal().all()
        if (all.isEmpty()) return "Journal search: the journal is empty."
        if (words.isEmpty()) return "Journal search: no search words in the question (${all.size} entries exist in total)."
        val hits = all.map { e ->
            val hay = (e.title + " " + e.body + " " + e.tags).lowercase()
            var score = 0
            for (w in words) {
                var i = hay.indexOf(w)
                while (i >= 0) { score++; i = hay.indexOf(w, i + w.length) }
            }
            e to score
        }.filter { it.second > 0 }.sortedWith(compareBy({ -it.second }, { -it.first.epochDay })).take(8)
        if (hits.isEmpty()) return "Journal search for [" + words.joinToString(", ") + "]: no entries mention these words (searched all ${all.size} entries)."
        return buildString {
            appendLine("Journal search for [" + words.joinToString(", ") + "], best matches from all ${all.size} entries:")
            hits.forEach { (e, _) -> appendLine("- ${Dates.fmtDate(e.epochDay)} mood=${e.mood}/5 \"${e.title}\": ${e.body.replace('\n', ' ').take(600)}") }
        }
    }

    private suspend fun requireConfig(): Pair<AppSettings, AiConfig> {
        val (s, c) = activeConfig()
        if (c == null) throw AiException(AiException.Kind.NO_KEY, null, "No API key set.")
        return s to c
    }

    suspend fun isConfigured(): Boolean = activeConfig().second != null

    suspend fun status(): String {
        val (s, c) = activeConfig()
        return if (c == null) "No AI connected" else "${s.provider.label} · ${c.model}"
    }

    suspend fun test(cfg: AiConfig): AiResult =
        client.chat(cfg, "You are a connectivity probe.", "Reply with the single word: OK")

    suspend fun listModels(cfg: AiConfig): List<ModelInfo> = client.listModels(cfg)

    /** Tiny prompt improver used by the sparkle button in the chat box. */
    suspend fun rewritePrompt(text: String): String {
        val (_, cfg) = requireConfig()
        val r = client.chat(cfg.copy(temperature = 0.4f), REWRITE_SYSTEM, text.trim())
        return r.text.trim().removeSurrounding("\"").trim()
    }

    /** Throws [AiException] or [AiParseException] when the AI can't help. */
    suspend fun breakDown(title: String, notes: String): AiOutcome<List<SubtaskPlan>> {
        val (s, cfg) = requireConfig()
        val sys = s.systemPrompt.ifBlank { DEFAULT_PROMPT } + "\n\nRespond with ONLY one JSON object, no prose, no fences: " +
            """{"subtasks":[{"title":"string","estimateMinutes":15}]}"""
        val r = client.chat(cfg, sys, "Break this task into 3-10 ordered sub-tasks with minute estimates.\nTask: $title\nNotes: $notes", json = true)
        return AiOutcome(AiParser.breakdown(r.text), "${s.provider.label} · ${r.model}", null)
    }

    private suspend fun contextBlock(question: String): String {
        val today = Dates.today()
        val habits = db.habits().all().filter { !it.archived }
        val done = db.habits().allCompletions().groupBy { it.habitId }.mapValues { m -> m.value.map { it.epochDay }.toSet() }
        val tasks = db.tasks().all().filter { !it.done && it.parentId == null }.take(25)
        val journal = db.journal().all().take(5)
        return buildString {
            appendLine("USER DATA (today is ${Dates.fmtDate(today)}). Use the ids when you propose update/delete actions.")
            appendLine("Habits:")
            if (habits.isEmpty()) appendLine("- (none)")
            habits.forEach {
                val d = done[it.id] ?: emptySet()
                val st = Streaks.compute(it, d, today)
                appendLine("- id=${it.id} \"${it.name}\" ${Dates.daysLabel(it.daysMask)}${it.timeMinutes?.let { t -> " at " + Dates.fmtTime(t) } ?: ""} streak=${st.current} best=${st.best} rate30=${st.rate30}% doneToday=${today in d}")
            }
            appendLine("Open tasks:")
            if (tasks.isEmpty()) appendLine("- (none)")
            tasks.forEach { appendLine("- id=${it.id} \"${it.title}\" priority=${it.priority}${it.dueEpochDay?.let { d -> " due " + Dates.fmtDate(d) } ?: ""}") }
            appendLine("Recent journal:")
            if (journal.isEmpty()) appendLine("- (none)")
            journal.forEach { appendLine("- ${Dates.fmtDate(it.epochDay)} mood=${it.mood}/5: ${(it.title + " " + it.body).trim().take(160).replace('\n', ' ')}") }
            appendLine(journalSearch(question))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Attachments
    // ---------------------------------------------------------------------------------------------

    private val textExt = setOf("txt", "md", "csv", "json", "xml", "html", "htm", "log", "kt", "java", "py", "js", "ts", "c", "cpp", "h", "yaml", "yml", "ini", "toml", "sql", "sh", "gradle")

    private fun mimeFor(a: Attachment): String {
        val ext = File(a.path).extension.lowercase()
        return when (a.kind) {
            MediaKind.PHOTO -> if (ext == "png") "image/png" else if (ext == "webp") "image/webp" else "image/jpeg"
            MediaKind.VIDEO -> "video/mp4"
            MediaKind.AUDIO -> when (ext) { "mp3" -> "audio/mpeg"; "wav" -> "audio/wav"; "ogg" -> "audio/ogg"; "flac" -> "audio/flac"; else -> "audio/mp4" }
            else -> when (ext) { "pdf" -> "application/pdf"; in textExt -> "text/plain"; else -> "application/octet-stream" }
        }
    }

    private fun shrinkImage(path: String): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 2000 || bounds.outHeight / sample > 2000) sample *= 2
        val bmp = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        bmp.recycle()
        return out.toByteArray()
    }

    /** Converts picked files into what the chosen provider can read; anything it can't read is reported in [notes]. */
    private fun prepare(list: List<Attachment>, provider: Provider, notes: MutableList<String>): List<AiAttachment> {
        val out = mutableListOf<AiAttachment>()
        for (a in list) {
            val f = File(a.path)
            if (!f.exists()) { notes += "${a.name} is missing and was skipped."; continue }
            val mime = mimeFor(a)
            when {
                mime.startsWith("image/") -> {
                    val bytes = shrinkImage(a.path)
                    if (bytes == null) notes += "${a.name} couldn't be opened as an image." else out += AiAttachment(a.name, "image/jpeg", bytes = bytes)
                }
                mime == "text/plain" -> out += AiAttachment(a.name, mime, text = f.readText().take(40_000))
                ((provider == Provider.GEMINI && (mime == "application/pdf" || mime.startsWith("audio/") || mime.startsWith("video/"))) ||
                    (provider == Provider.ANTHROPIC && mime == "application/pdf")) && f.length() <= 18L * 1024 * 1024 ->
                    out += AiAttachment(a.name, mime, bytes = f.readBytes())
                else -> notes += "${a.name} was not sent: ${provider.label} can't read this kind of file."
            }
        }
        return out
    }

    /**
     * One conversational turn. [history] must NOT include the new [userText].
     * Throws [AiException] when no API is connected or the provider fails.
     */
    suspend fun chat(history: List<ChatMessage>, userText: String, files: List<Attachment>, pending: String?): AiOutcome<ChatReply> {
        val (s, cfg) = requireConfig()
        val sys = buildString {
            append(s.systemPrompt.ifBlank { DEFAULT_PROMPT })
            append("\n\n").append(CHAT_RULES)
            if (s.shareContext) append("\n\n").append(contextBlock(userText))
            else append("\n\nThe user has turned context sharing off, so you cannot see their habits or tasks. Only propose create_* actions and say so if they ask about their data.")
            if (pending != null) append("\n\nPENDING PROPOSAL (shown to the user, not yet applied):\n").append(pending)
        }
        val notes = mutableListOf<String>()
        val prepared = withContext(Dispatchers.IO) { prepare(files, s.provider, notes) }
        val turns = history.takeLast(14).filter { it.role == "user" || it.role == "assistant" }.map { ChatTurn(it.role, it.text) } +
            ChatTurn("user", userText, prepared)
        val r = client.chatTurns(cfg, sys, turns, json = true)
        return AiOutcome(AiParser.chat(r.text), "${s.provider.label} · ${r.model}", notes.takeIf { it.isNotEmpty() }?.joinToString(" "))
    }

    private companion object {
        const val REWRITE_SYSTEM =
            "You improve a user's message to an AI habit and productivity coach. Rewrite it so it is clearer, more specific and better organised " +
                "while keeping the user's meaning, voice and every fact they gave. Do not invent details. Keep it under 120 words. " +
                "Output ONLY the rewritten message: no preface, no quotes, no explanation."

        const val HABIT_SHAPE = """{"name":"string","time":"HH:mm 24h or omit","days":["MON","TUE","WED","THU","FRI","SAT","SUN"],"icon":"one of check,health,study,rest,chat,fitness,book,water,sleep,code,run,music,heart,food,work,star","notes":"string"}"""

        val CHAT_RULES = """
HOW TO BEHAVE
You are in a chat with the user inside the HabitLair app. Behave like a normal, helpful AI assistant: answer questions on any topic, read attachments the user sends, and hold a real conversation.
- You may use light markdown in "reply": **bold**, bullet lists with "- ", and `code`.
- When the user describes a routine, goal or problem, respond like a coach: give honest feedback, point out what may not work, suggest better alternatives, and ask at most one short clarifying question when you genuinely need it.
- NEVER create or change anything in the app on your own. Only when you have a concrete plan the user seems happy with, include a "proposal". The app shows it to the user with an Apply button; nothing changes until they confirm.
- If the user clearly confirms the PENDING PROPOSAL in their message (e.g. "yes", "do it", "go ahead"), set "apply_pending": true and write a short reply. If they ask for changes, send a new full proposal instead.
- A message may start with [Replying to ...]: that quotes the earlier message the user is replying to.
- "Journal search" in USER DATA lists real journal entries found by searching the user's whole journal for the words in their question. When they ask about past events (for example "when did I go to Karachi?"), answer from those entries with the exact dates and a short quote, and say plainly if nothing matched. Never invent entries.
- When no data change is needed, set "proposal" to null.

OUTPUT FORMAT: respond with ONLY one JSON object, no prose outside it, no markdown fences:
{"reply":"string","proposal":null,"apply_pending":false}
where proposal, when present, is:
{"summary":"short title","actions":[ ...up to 20 actions... ]}
and each action is one of:
{"op":"create_habit","name":"string","time":"HH:mm","days":["MON","TUE"],"icon":"check","notes":"string"}
{"op":"update_habit","id":123,"name":"optional","time":"HH:mm or none","days":["MON"],"icon":"optional","notes":"optional"}
{"op":"delete_habit","id":123}
{"op":"create_task","title":"string","priority":"LOW|MEDIUM|HIGH","dueInDays":0,"estimateMinutes":30,"subtasks":[{"title":"string","estimateMinutes":15}]}
{"op":"update_task","id":123,"title":"optional","priority":"optional","dueInDays":3,"clearDue":false,"done":false,"notes":"optional"}
{"op":"delete_task","id":123}
{"op":"create_pomodoro","label":"string","focusMinutes":25,"breakMinutes":5,"cycles":4}
Habit shape reference: $HABIT_SHAPE
Only use ids that appear in USER DATA. Prefer small realistic routines.
""".trimIndent()
    }
}
