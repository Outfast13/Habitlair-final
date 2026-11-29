package com.habitlair.app.ai

import android.os.SystemClock
import android.util.Base64
import com.habitlair.app.data.Provider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.IOException
import java.net.*

data class AiConfig(
    val provider: Provider,
    val baseUrl: String,
    val model: String,
    val apiKey: String,
    val temperature: Float
)

class AiException(val kind: Kind, val httpCode: Int?, message: String) : Exception(message) {
    enum class Kind(val label: String) {
        NO_KEY("No API key"), AUTH("Authentication failed"), QUOTA("Quota / rate limit"),
        NETWORK("Network error"), SERVER("Provider server error"), BAD_RESPONSE("Unusable response"),
        CLIENT("Request rejected")
    }

    /** Short technical line, for the small "details" text. */
    fun describe(): String = buildString {
        append(kind.label)
        httpCode?.let { append(" (HTTP $it)") }
        append(": ").append(message)
    }

    /** A plain-language reason a non-technical person can act on. */
    fun friendly(): String = when (kind) {
        Kind.NO_KEY -> "No AI is connected. Add your API key in Settings → AI Configuration."
        Kind.AUTH -> "Your AI provider didn't accept the API key. Check that the key is correct, still active, and belongs to the provider you picked."
        Kind.QUOTA -> "You've hit your AI allowance or are sending messages too fast. Wait a minute and retry, or switch to another model or key."
        Kind.NETWORK -> "Couldn't reach the AI. Check your internet connection and try again."
        Kind.SERVER -> "The AI provider is having problems right now. Try again in a moment."
        Kind.BAD_RESPONSE -> "The AI replied, but the answer couldn't be read. Retry, or try a different model."
        Kind.CLIENT -> when (httpCode) {
            404 -> "That model wasn't found. Pick another model in Settings → AI Configuration."
            413 -> "That message or attachment is too large for this model."
            else -> "The AI provider rejected the request. " + (message ?: "")
        }
    }
}

data class AiResult(val text: String, val model: String, val ms: Long)

/** Either raw bytes (images, PDFs, audio) or already-extracted text. */
class AiAttachment(val name: String, val mime: String, val bytes: ByteArray? = null, val text: String? = null)

data class ChatTurn(val role: String, val text: String, val attachments: List<AiAttachment> = emptyList())

data class ModelInfo(val id: String, val label: String, val note: String? = null)

/** Dependency-free HTTP client for Gemini and OpenAI-style chat endpoints. */
class AiClient {
    private val parser = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun chat(cfg: AiConfig, system: String, user: String, json: Boolean = false): AiResult =
        chatTurns(cfg, system, listOf(ChatTurn("user", user)), json)

    /** Merges consecutive same-role turns and makes sure the conversation starts with the user. */
    private fun normalize(turns: List<ChatTurn>): List<ChatTurn> {
        val out = mutableListOf<ChatTurn>()
        for (t in turns) {
            if (t.text.isBlank() && t.attachments.isEmpty()) continue
            if (out.isEmpty() && t.role != "user") continue
            if (out.isNotEmpty() && out.last().role == t.role) {
                val last = out.last()
                out[out.size - 1] = ChatTurn(t.role, last.text + "\n\n" + t.text, last.attachments + t.attachments)
            } else out += t
        }
        return out
    }

    private fun authHeaders(cfg: AiConfig): Map<String, String> = buildMap {
        if (cfg.provider == Provider.GEMINI) put("x-goog-api-key", cfg.apiKey)
        else if (cfg.provider == Provider.ANTHROPIC) { put("x-api-key", cfg.apiKey); put("anthropic-version", "2023-06-01") }
        else if (cfg.apiKey.isNotBlank()) put("Authorization", "Bearer ${cfg.apiKey}")
        if (cfg.provider == Provider.OPENROUTER) { put("HTTP-Referer", "https://habitlair.app"); put("X-Title", "HabitLair") }
    }

    suspend fun chatTurns(cfg: AiConfig, system: String, rawTurns: List<ChatTurn>, json: Boolean = false): AiResult =
        withContext(Dispatchers.IO) {
            val turns = normalize(rawTurns)
            if (cfg.apiKey.isBlank() && cfg.provider != Provider.CUSTOM)
                throw AiException(AiException.Kind.NO_KEY, null, "Add an API key in Settings → AI Configuration.")
            if (cfg.model.isBlank())
                throw AiException(AiException.Kind.CLIENT, null, "Model ID is empty.")
            val base = cfg.baseUrl.trim().trimEnd('/')
            if (base.isBlank()) throw AiException(AiException.Kind.CLIENT, null, "Base URL is empty.")

            val url = when (cfg.provider) {
                Provider.GEMINI -> "$base/models/${cfg.model.removePrefix("models/")}:generateContent"
                Provider.ANTHROPIC -> "$base/messages"
                else -> "$base/chat/completions"
            }
            val headers = authHeaders(cfg)

            val start = SystemClock.elapsedRealtime()
            var withTemp = true
            var (code, text) = send(url, headers, body(cfg, system, turns, json, withTemp))
            if (code == 400 && text.contains("temperature", ignoreCase = true)) {
                withTemp = false
                val r = send(url, headers, body(cfg, system, turns, json, withTemp)); code = r.first; text = r.second
            }
            val ms = SystemClock.elapsedRealtime() - start
            if (code !in 200..299) throw httpError(code, text)
            parse(cfg, text, ms)
        }

    private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun body(cfg: AiConfig, system: String, turns: List<ChatTurn>, json: Boolean, withTemp: Boolean): String =
        if (cfg.provider == Provider.ANTHROPIC) anthropicBody(cfg, system, turns) else standardBody(cfg, system, turns, json, withTemp)

    private fun anthropicBody(cfg: AiConfig, system: String, turns: List<ChatTurn>): String = buildJsonObject {
        put("model", cfg.model)
        put("max_tokens", 4096)
        put("system", system)
        put("temperature", cfg.temperature.coerceIn(0f, 1f))
        put("messages", buildJsonArray {
            turns.forEach { t ->
                add(buildJsonObject {
                    put("role", if (t.role == "user") "user" else "assistant")
                    put("content", buildJsonArray {
                        add(buildJsonObject { put("type", "text"); put("text", t.text.ifBlank { "(see the attachment)" }) })
                        t.attachments.forEach { a ->
                            val bytes = a.bytes
                            val txt = a.text
                            if (bytes != null && a.mime.startsWith("image/")) add(buildJsonObject {
                                put("type", "image")
                                put("source", buildJsonObject { put("type", "base64"); put("media_type", a.mime); put("data", b64(bytes)) })
                            }) else if (bytes != null && a.mime == "application/pdf") add(buildJsonObject {
                                put("type", "document")
                                put("source", buildJsonObject { put("type", "base64"); put("media_type", "application/pdf"); put("data", b64(bytes)) })
                            }) else if (txt != null) add(buildJsonObject { put("type", "text"); put("text", "Attached file \"${a.name}\":\n$txt") })
                        }
                    })
                })
            }
        })
    }.toString()

    private fun standardBody(cfg: AiConfig, system: String, turns: List<ChatTurn>, json: Boolean, withTemp: Boolean): String =
        if (cfg.provider == Provider.GEMINI) buildJsonObject {
            put("systemInstruction", buildJsonObject { put("parts", buildJsonArray { add(buildJsonObject { put("text", system) }) }) })
            put("contents", buildJsonArray {
                turns.forEach { t ->
                    add(buildJsonObject {
                        put("role", if (t.role == "user") "user" else "model")
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", t.text.ifBlank { "(see the attachment)" }) })
                            t.attachments.forEach { a ->
                                val bytes = a.bytes
                                val txt = a.text
                                if (bytes != null) add(buildJsonObject {
                                    put("inlineData", buildJsonObject { put("mimeType", a.mime); put("data", b64(bytes)) })
                                }) else if (txt != null) add(buildJsonObject { put("text", "Attached file \"${a.name}\":\n$txt") })
                            }
                        })
                    })
                }
            })
            put("generationConfig", buildJsonObject {
                if (withTemp) put("temperature", cfg.temperature)
                if (json) put("responseMimeType", "application/json")
            })
        }.toString()
        else buildJsonObject {
            put("model", cfg.model)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", system) })
                turns.forEach { t ->
                    val files = t.attachments.mapNotNull { a -> a.text?.let { "\n\nAttached file \"${a.name}\":\n$it" } }.joinToString("")
                    val images = t.attachments.filter { it.bytes != null && it.mime.startsWith("image/") }
                    val full = t.text.ifBlank { if (images.isEmpty()) "(see the attachment)" else "What is in this image?" } + files
                    add(buildJsonObject {
                        put("role", if (t.role == "user") "user" else "assistant")
                        if (images.isEmpty() || t.role != "user") put("content", full)
                        else put("content", buildJsonArray {
                            add(buildJsonObject { put("type", "text"); put("text", full) })
                            images.forEach { a ->
                                add(buildJsonObject {
                                    put("type", "image_url")
                                    put("image_url", buildJsonObject { put("url", "data:${a.mime};base64,${b64(a.bytes ?: ByteArray(0))}") })
                                })
                            }
                        })
                    })
                }
            })
            if (withTemp) put("temperature", cfg.temperature)
            if (json && cfg.provider == Provider.OPENAI) put("response_format", buildJsonObject { put("type", "json_object") })
        }.toString()

    /** GET when [body] is null, otherwise POST with a JSON body. */
    private fun send(url: String, headers: Map<String, String>, body: String?): Pair<Int, String> {
        try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = if (body == null) "GET" else "POST"
                connectTimeout = 15_000
                readTimeout = 120_000
                doOutput = body != null
                if (body != null) setRequestProperty("Content-Type", "application/json")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            if (body != null) conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            conn.disconnect()
            return code to text
        } catch (e: MalformedURLException) {
            throw AiException(AiException.Kind.CLIENT, null, "Invalid base URL: ${e.message}")
        } catch (e: UnknownHostException) {
            throw AiException(AiException.Kind.NETWORK, null, "Can't resolve host. Check your connection and base URL.")
        } catch (e: SocketTimeoutException) {
            throw AiException(AiException.Kind.NETWORK, null, "Timed out waiting for the provider.")
        } catch (e: ConnectException) {
            throw AiException(AiException.Kind.NETWORK, null, "Connection refused: ${e.message}")
        } catch (e: IOException) {
            throw AiException(AiException.Kind.NETWORK, null, e.message ?: "I/O error")
        }
    }

    private fun httpError(code: Int, body: String): AiException {
        val msg = runCatching {
            val e = parser.parseToJsonElement(body).jsonObject["error"]
            when (e) {
                is JsonObject -> e["message"]?.jsonPrimitive?.contentOrNull
                is JsonPrimitive -> e.contentOrNull
                else -> null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: body.trim().take(300).ifBlank { "Empty response body" }
        val low = msg.lowercase()
        val kind = when {
            code == 401 || code == 403 -> AiException.Kind.AUTH
            code == 429 || code == 402 -> AiException.Kind.QUOTA
            code == 400 && ("api key" in low || "api_key" in low) -> AiException.Kind.AUTH
            code in 500..599 -> AiException.Kind.SERVER
            else -> AiException.Kind.CLIENT
        }
        return AiException(kind, code, msg)
    }

    private fun parse(cfg: AiConfig, raw: String, ms: Long): AiResult {
        try {
            val root = parser.parseToJsonElement(raw).jsonObject
            if (cfg.provider == Provider.ANTHROPIC) {
                val text = root["content"]?.jsonArray?.mapNotNull { b ->
                    val o = b as? JsonObject
                    if (o?.get("type")?.jsonPrimitive?.contentOrNull == "text") o["text"]?.jsonPrimitive?.contentOrNull else null
                }?.joinToString("") ?: ""
                if (text.isBlank()) throw AiException(AiException.Kind.BAD_RESPONSE, null, "Claude returned no text (${root["stop_reason"]?.jsonPrimitive?.contentOrNull ?: "unknown reason"}).")
                return AiResult(text, root["model"]?.jsonPrimitive?.contentOrNull ?: cfg.model, ms)
            }
            if (cfg.provider == Provider.GEMINI) {
                val cand = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                val text = cand?.get("content")?.jsonObject?.get("parts")?.jsonArray
                    ?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }?.joinToString("") ?: ""
                if (text.isBlank()) {
                    val why = root["promptFeedback"]?.jsonObject?.get("blockReason")?.jsonPrimitive?.contentOrNull
                        ?: cand?.get("finishReason")?.jsonPrimitive?.contentOrNull ?: "no text returned"
                    throw AiException(AiException.Kind.BAD_RESPONSE, null, "Gemini returned no content ($why).")
                }
                return AiResult(text, root["modelVersion"]?.jsonPrimitive?.contentOrNull ?: cfg.model, ms)
            }
            val content = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject?.get("content")
            val text = when (content) {
                is JsonPrimitive -> content.contentOrNull ?: ""
                is JsonArray -> content.mapNotNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull }.joinToString("")
                else -> ""
            }
            if (text.isBlank()) throw AiException(AiException.Kind.BAD_RESPONSE, null, "The model returned an empty message.")
            return AiResult(text, root["model"]?.jsonPrimitive?.contentOrNull ?: cfg.model, ms)
        } catch (e: AiException) {
            throw e
        } catch (e: Exception) {
            throw AiException(AiException.Kind.BAD_RESPONSE, null, "Couldn't read the provider response: ${e.message?.take(120)}")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Model catalogue: everything the provider says is available to this key
    // ---------------------------------------------------------------------------------------------

    private val nonChatWords = listOf("embed", "whisper", "tts", "dall-e", "moderation", "davinci", "babbage", "transcribe", "imagen", "veo", "aqa", "speech", "image-generation")

    suspend fun listModels(cfg: AiConfig): List<ModelInfo> = withContext(Dispatchers.IO) {
        if (cfg.apiKey.isBlank() && (cfg.provider == Provider.GEMINI || cfg.provider == Provider.OPENAI || cfg.provider == Provider.ANTHROPIC))
            throw AiException(AiException.Kind.NO_KEY, null, "Enter your API key first, then load the model list.")
        val base = cfg.baseUrl.trim().trimEnd('/')
        if (base.isBlank()) throw AiException(AiException.Kind.CLIENT, null, "Base URL is empty.")
        val headers = authHeaders(cfg)
        val out = mutableListOf<ModelInfo>()
        try {
            if (cfg.provider == Provider.GEMINI) {
                var token: String? = null
                var pages = 0
                do {
                    val url = "$base/models?pageSize=1000" + (token?.let { "&pageToken=" + URLEncoder.encode(it, "UTF-8") } ?: "")
                    val (code, text) = send(url, headers, null)
                    if (code !in 200..299) throw httpError(code, text)
                    val root = parser.parseToJsonElement(text).jsonObject
                    root["models"]?.jsonArray?.forEach { m ->
                        val o = m.jsonObject
                        val id = o["name"]?.jsonPrimitive?.contentOrNull?.removePrefix("models/") ?: return@forEach
                        val methods = o["supportedGenerationMethods"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                        out += ModelInfo(id, o["displayName"]?.jsonPrimitive?.contentOrNull ?: id, if ("generateContent" in methods) null else "not a chat model")
                    }
                    token = root["nextPageToken"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    pages++
                } while (token != null && pages < 10)
            } else if (cfg.provider == Provider.ANTHROPIC) {
                var after: String? = null
                var pages = 0
                do {
                    val url = "$base/models?limit=1000" + (after?.let { "&after_id=" + URLEncoder.encode(it, "UTF-8") } ?: "")
                    val (code, text) = send(url, headers, null)
                    if (code !in 200..299) throw httpError(code, text)
                    val root = parser.parseToJsonElement(text).jsonObject
                    root["data"]?.jsonArray?.forEach { m ->
                        val o = m.jsonObject
                        val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                        out += ModelInfo(id, o["display_name"]?.jsonPrimitive?.contentOrNull ?: id, null)
                    }
                    val more = root["has_more"]?.jsonPrimitive?.booleanOrNull == true
                    after = if (more) root["last_id"]?.jsonPrimitive?.contentOrNull else null
                    pages++
                } while (after != null && pages < 10)
            } else {
                val (code, text) = send("$base/models", headers, null)
                if (code !in 200..299) throw httpError(code, text)
                val root = parser.parseToJsonElement(text).jsonObject
                val arr = root["data"]?.jsonArray ?: root["models"]?.jsonArray ?: JsonArray(emptyList())
                arr.forEach { m ->
                    val o = m.jsonObject
                    val id = o["id"]?.jsonPrimitive?.contentOrNull ?: o["name"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    val label = o["name"]?.jsonPrimitive?.contentOrNull ?: id
                    val pricing = o["pricing"] as? JsonObject
                    val free = pricing != null && pricing["prompt"]?.jsonPrimitive?.contentOrNull == "0" && pricing["completion"]?.jsonPrimitive?.contentOrNull == "0"
                    val notChat = nonChatWords.any { id.lowercase().contains(it) }
                    out += ModelInfo(id, label, if (notChat) "not a chat model" else if (free) "free" else null)
                }
            }
        } catch (e: AiException) {
            throw e
        } catch (e: Exception) {
            throw AiException(AiException.Kind.BAD_RESPONSE, null, "Couldn't read the model list: ${e.message?.take(120)}")
        }
        if (out.isEmpty()) throw AiException(AiException.Kind.BAD_RESPONSE, null, "The provider returned an empty model list.")
        out.distinctBy { it.id }.sortedBy { it.id.lowercase() }
    }
}
