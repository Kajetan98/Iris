package pl.iris.core

import java.io.IOException
import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Silnik Claude API wywoływany z telefonu (docs/spec.md, sekcje 12 i 14). Port host/brain/claude.py bez SDK:
 * żądanie HTTP składa ta klasa, a wysyła je [HttpTransport] (w aplikacji OkHttp, w testach atrapa).
 * Klucz API i treść rozmowy nie trafiają do komunikatów błędów ani do logów.
 */

data class HttpResponse(val status: Int, val body: String)

/** Błąd sieci lub przekroczony czas: transport nie dostał odpowiedzi HTTP. */
class TransportException(message: String, cause: Throwable? = null) : IOException(message, cause)

interface HttpTransport {
    /** Rzuca [TransportException] przy braku połączenia lub przekroczeniu [timeoutMs]. */
    suspend fun post(url: String, headers: Map<String, String>, body: String, timeoutMs: Long): HttpResponse

    /**
     * Żądanie z odpowiedzią strumieniową (SSE): przy statusie 2xx [onLine] dostaje kolejne wiersze treści w trakcie,
     * a wynik ma pustą treść; przy innym statusie wynik ma całą treść. [timeoutMs] to też najdłuższa przerwa między
     * fragmentami. Domyślnie bez strumienia: wiersze trafiają do [onLine] po całej odpowiedzi.
     */
    suspend fun postStream(
        url: String,
        headers: Map<String, String>,
        body: String,
        timeoutMs: Long,
        onLine: suspend (String) -> Unit,
    ): HttpResponse {
        val response = post(url, headers, body, timeoutMs)
        if (response.status !in 200..299) return response
        for (line in response.body.split('\n')) onLine(line.removeSuffix("\r"))
        return HttpResponse(response.status, "")
    }
}

/** Treść wiersza `data: ...` strumienia SSE albo null dla innych wierszy (zdarzenie, komentarz, odstęp). */
internal fun sseData(line: String): String? = if (line.startsWith("data:")) line.substring(5).trim() else null

/** Modele z serwerowym zapasem na odmowę klasyfikatora; dla pozostałych parametr `fallbacks` nie istnieje. */
val FALLBACK_MODELS = setOf("claude-fable-5-1", "claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5")
const val FALLBACK_BETA = "server-side-fallback-2026-07-01"
const val ANTHROPIC_API_VERSION = "2026-10-21"
const val DEFAULT_BASE_URL = "https://api.anthropic.com"
private const val MAX_ERROR_TEXT = 200
private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "[::1]")

class ClaudeEngine(
    private val apiKey: () -> String?,
    private val config: LlmConfig,
    private val transport: HttpTransport,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val workspaceId: String = "",
) : LlmEngine {
    private val useFallbacks = config.fallbacks && config.model in FALLBACK_MODELS

    override val remote: Boolean
        get() = (runCatching { URI(baseUrl).host }.getOrNull() ?: "") !in LOOPBACK_HOSTS

    override val supportsTools: Boolean = true
    override val supportsStream: Boolean = true
    override val supportsThinking: Boolean = true

    override suspend fun complete(system: String, messages: List<Message>, maxTokens: Int): LlmReply =
        complete(system, messages, maxTokens, emptyList(), true, false, null)

    override suspend fun complete(
        system: String,
        messages: List<Message>,
        maxTokens: Int,
        tools: List<ToolSpec>,
        allowCalls: Boolean,
    ): LlmReply = complete(system, messages, maxTokens, tools, allowCalls, false, null)

    override suspend fun complete(
        system: String,
        messages: List<Message>,
        maxTokens: Int,
        tools: List<ToolSpec>,
        allowCalls: Boolean,
        thinking: Boolean,
        onText: (suspend (String) -> Unit)?,
    ): LlmReply {
        val key = apiKey()?.trim().orEmpty()
        if (key.isEmpty()) throw LlmConfigError("brak klucza Claude API (wpisz go w ustawieniach)")
        val url = baseUrl.trimEnd('/') + if (useFallbacks) "/v1/messages?beta=true" else "/v1/messages"
        val headers = buildMap {
            put("x-api-key", key)
            put("anthropic-version", ANTHROPIC_API_VERSION)
            put("content-type", "application/json")
            if (useFallbacks) put("anthropic-beta", FALLBACK_BETA)
            // Klucz niepowiązany z workspace wymaga jego identyfikatora w każdym żądaniu.
            if (workspaceId.isNotBlank()) put("anthropic-workspace-id", workspaceId.trim())
        }
        val body = requestBody(system, messages, maxTokens, tools, allowCalls, thinking, stream = onText != null).toString()
        val timeoutS = if (thinking) config.thinkingTimeoutS else config.timeoutS
        if (onText == null) return withRetries(config.retries) { attempt(url, headers, body, timeoutS) }
        // Po wypowiedzianym tekście błąd nie jest już chwilową niedostępnością: ponowienie powtórzyłoby zdania.
        var emitted = false
        val forward: suspend (String) -> Unit = { emitted = true; onText(it) }
        return withRetries(config.retries) { attemptStream(url, headers, body, timeoutS, forward) { emitted } }
    }

    /**
     * Treść żądania. Tokeny myślenia liczą się do max_tokens, więc odpowiedź dostaje zapas ponad swój limit;
     * tryb myślenia (spec, sekcja 12) dostaje wyższy `effort` i jeszcze większy zapas.
     */
    internal fun requestBody(
        system: String,
        messages: List<Message>,
        maxTokens: Int,
        tools: List<ToolSpec> = emptyList(),
        allowCalls: Boolean = true,
        thinking: Boolean = false,
        stream: Boolean = false,
    ): JsonObject = buildJsonObject {
        put("model", config.model)
        put("max_tokens", maxTokens + config.thinkingHeadroomTokens + if (thinking) config.thinkingExtraTokens else 0)
        put("system", system)
        putJsonArray("messages") {
            for (m in messages) add(messageParam(m))
        }
        if (tools.isNotEmpty()) {
            // tool_choice zostaje domyślne (auto): wymuszanie narzędzia daje 400 na nowszych modelach. Po ostatniej
            // rundzie definicje zostają (API wymaga ich przy blokach narzędzi w historii), ale z zakazem wywołań.
            putJsonArray("tools") {
                for (t in tools) addJsonObject {
                    put("name", t.name)
                    put("description", t.description)
                    put("input_schema", t.parameters)
                }
            }
            if (!allowCalls) putJsonObject("tool_choice") { put("type", "none") }
        }
        val effort = if (thinking) config.thinkingEffort else config.effort
        if (effort != "off") putJsonObject("output_config") { put("effort", effort) }
        if (useFallbacks) put("fallbacks", "default")
        if (stream) put("stream", true)
    }

    /** Odpowiedź z narzędziami wraca bez zmian (`raw`), wyniki narzędzi jako bloki `tool_result`. */
    private fun messageParam(m: Message): JsonObject = buildJsonObject {
        when {
            m.role == Role.ASSISTANT && m.raw != null -> {
                put("role", "assistant")
                put("content", m.raw)
            }
            m.toolResults.isNotEmpty() -> {
                put("role", "user")
                putJsonArray("content") {
                    for (r in m.toolResults) addJsonObject {
                        put("type", "tool_result")
                        put("tool_use_id", r.callId)
                        put("content", r.content)
                        put("is_error", r.isError)
                    }
                }
            }
            else -> {
                put("role", m.role.wire)
                put("content", m.content)
            }
        }
    }

    private suspend fun attempt(url: String, headers: Map<String, String>, body: String, timeoutS: Double): LlmReply {
        val response = try {
            transport.post(url, headers, body, (timeoutS * 1000).toLong())
        } catch (_: TransportException) {
            throw LlmUnavailable("brak połączenia z Claude API lub limit czasu ${formatSeconds(timeoutS)} s")
        }
        if (response.status !in 200..299) throw statusError(response)
        val root = try {
            Json.parseToJsonElement(response.body) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: throw LlmException("niepoprawna odpowiedź Claude API")
        return parse(root)
    }

    private fun statusError(response: HttpResponse): LlmException {
        val status = response.status
        val text = "Claude API zwróciło $status: ${errorText(response.body)}"
        return when {
            status == 401 || status == 403 || status == 404 || (status == 400 && mentionsWorkspace(response.body)) -> LlmConfigError(text)
            status == 408 || status == 409 || status == 429 || status >= 500 -> LlmUnavailable(text)
            else -> LlmException(text)
        }
    }

    /** Strumień SSE: tekst trafia do [onText] w trakcie, wynik składany z bloków jak odpowiedź bez strumienia. */
    private suspend fun attemptStream(
        url: String,
        headers: Map<String, String>,
        body: String,
        timeoutS: Double,
        onText: suspend (String) -> Unit,
        emitted: () -> Boolean,
    ): LlmReply {
        val message = ClaudeStream()
        val response = try {
            transport.postStream(url, headers, body, (timeoutS * 1000).toLong()) { line ->
                val data = sseData(line) ?: return@postStream
                val event = runCatching { Json.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: return@postStream
                message.add(event)?.let { onText(it) }
            }
        } catch (_: TransportException) {
            throw unavailableOrFailed(emitted(), "przerwane połączenie z Claude API lub limit czasu ${formatSeconds(timeoutS)} s")
        }
        if (response.status !in 200..299) throw statusError(response)
        message.error?.let { (type, text) ->
            val detail = "Claude API zwróciło błąd $type: ${cpTake(text, MAX_ERROR_TEXT)}"
            throw if (type == "overloaded_error" || type == "api_error") unavailableOrFailed(emitted(), detail) else LlmException(detail)
        }
        return parse(message.final(config.model))
    }

    private fun parse(root: JsonObject): LlmReply {
        val finish = when (root.str("stop_reason")) {
            "end_turn", "stop_sequence" -> Finish.STOP
            "max_tokens" -> Finish.LENGTH
            "refusal" -> Finish.REFUSAL
            "tool_use" -> Finish.TOOL_USE
            else -> Finish.OTHER
        }
        val content = (root["content"] as? JsonArray) ?: JsonArray(emptyList())
        val blocks = content.filterIsInstance<JsonObject>()
        val text = blocks.filter { it.str("type") == "text" }.joinToString("") { it.str("text").orEmpty() }
        val calls = blocks.filter { it.str("type") == "tool_use" }.mapNotNull { b ->
            val id = b.str("id") ?: return@mapNotNull null
            val name = b.str("name") ?: return@mapNotNull null
            ToolCall(id, name, b["input"] as? JsonObject ?: JsonObject(emptyMap()))
        }
        val usage = root["usage"] as? JsonObject
        val input = listOf("input_tokens", "cache_creation_input_tokens", "cache_read_input_tokens")
            .sumOf { (usage?.get(it) as? JsonPrimitive)?.intOrNull ?: 0 }
        val output = (usage?.get("output_tokens") as? JsonPrimitive)?.intOrNull
        // Cała treść (także bloki myślenia) wraca w następnym zapytaniu tej tury bez zmian.
        return LlmReply(text, finish, root.str("model") ?: config.model, Usage(input, output), calls, if (calls.isEmpty()) null else content)
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    /** 400 z komunikatem o `anthropic-workspace-id`: klucz bez workspace i brak jego identyfikatora w ustawieniach. */
    private fun mentionsWorkspace(raw: String): Boolean = "anthropic-workspace-id" in errorText(raw)

    private fun errorText(raw: String): String {
        val message = runCatching { ((Json.parseToJsonElement(raw) as JsonObject)["error"] as JsonObject).str("message") }.getOrNull()
        return cpTake(message ?: "brak opisu", MAX_ERROR_TEXT)
    }

    private fun formatSeconds(s: Double): String = if (s == Math.floor(s)) s.toLong().toString() else s.toString()
}

/**
 * Składanie odpowiedzi ze zdarzeń strumienia Messages API: `message_start`, `content_block_start`,
 * `content_block_delta` (`text_delta`, `input_json_delta`, `thinking_delta`, `signature_delta`), `message_delta`, `error`.
 */
internal class ClaudeStream {
    private var start: JsonObject? = null
    private val blocks = sortedMapOf<Int, JsonObject>()
    private val text = mutableMapOf<Int, StringBuilder>()
    private val thinking = mutableMapOf<Int, StringBuilder>()
    private val json = mutableMapOf<Int, StringBuilder>()
    private val signature = mutableMapOf<Int, StringBuilder>()
    private var stopReason: JsonElement? = null
    private val usage = mutableMapOf<String, JsonElement>()
    var error: Pair<String, String>? = null
        private set

    /** Dodaje zdarzenie; zwraca nowy fragment tekstu odpowiedzi albo null. */
    fun add(event: JsonObject): String? {
        val index = (event["index"] as? JsonPrimitive)?.intOrNull
        when (event.str("type")) {
            "message_start" -> {
                val message = event["message"] as? JsonObject ?: return null
                start = message
                (message["usage"] as? JsonObject)?.let { usage.putAll(it) }
            }
            "content_block_start" -> {
                val block = event["content_block"] as? JsonObject ?: return null
                if (index != null) blocks[index] = block
            }
            "content_block_delta" -> {
                val delta = event["delta"] as? JsonObject ?: return null
                if (index == null) return null
                when (delta.str("type")) {
                    "text_delta" -> delta.str("text")?.takeIf { it.isNotEmpty() }?.let {
                        text.getOrPut(index, ::StringBuilder).append(it)
                        return if (blocks[index]?.str("type") == "text") it else null
                    }
                    "input_json_delta" -> delta.str("partial_json")?.let { json.getOrPut(index, ::StringBuilder).append(it) }
                    "thinking_delta" -> delta.str("thinking")?.let { thinking.getOrPut(index, ::StringBuilder).append(it) }
                    "signature_delta" -> delta.str("signature")?.let { signature.getOrPut(index, ::StringBuilder).append(it) }
                }
            }
            "message_delta" -> {
                (event["delta"] as? JsonObject)?.get("stop_reason")?.let { stopReason = it }
                (event["usage"] as? JsonObject)?.let { u -> u.forEach { (k, v) -> if (v !is JsonNull) usage[k] = v } }
            }
            "error" -> {
                val e = event["error"] as? JsonObject
                error = (e?.str("type") ?: "error") to (e?.str("message") ?: "brak opisu")
            }
        }
        return null
    }

    /** Odpowiedź w postaci jak bez strumienia (model, stop_reason, content, usage). */
    fun final(model: String): JsonObject = buildJsonObject {
        put("model", start?.str("model") ?: model)
        put("stop_reason", stopReason ?: JsonNull)
        putJsonArray("content") {
            for ((i, block) in blocks) add(block(i, block))
        }
        put("usage", JsonObject(usage))
    }

    private fun block(i: Int, block: JsonObject): JsonObject {
        val out = block.toMutableMap()
        when (block.str("type")) {
            "text" -> out["text"] = JsonPrimitive(text[i]?.toString() ?: block.str("text").orEmpty())
            "thinking" -> {
                thinking[i]?.let { out["thinking"] = JsonPrimitive(it.toString()) }
                signature[i]?.let { out["signature"] = JsonPrimitive(it.toString()) }
            }
            else -> json[i]?.toString()?.takeIf { it.isNotBlank() }?.let { raw ->
                out["input"] = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
            }
        }
        return JsonObject(out)
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
