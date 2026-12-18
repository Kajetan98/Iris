package pl.iris.core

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
 * Silnik dla API zgodnych z OpenAI: DeepSeek, Kimi (Moonshot) i inne (docs/spec.md, sekcje 12 i 14; ADR-0004).
 * Port host/brain/openai_compat.py: `POST <baseUrl>/chat/completions` z narzędziami, trybem myślenia (osobny model)
 * i strumieniem SSE. Klucz API i treść rozmowy nie trafiają do komunikatów błędów ani do logów.
 */

/** Adresy API dostawców; ten sam słownik co `OPENAI_BASE_URLS` na hoście (pilnuje VectorsTest). */
val OPENAI_BASE_URLS: Map<String, String> = linkedMapOf(
    "deepseek" to "https://api.deepseek.com",
    "kimi" to "https://api.moonshot.ai/v1",
)

private const val MAX_OPENAI_ERROR_TEXT = 200
private val OPENAI_LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "[::1]")

class OpenAiEngine(
    private val apiKey: () -> String?,
    private val config: LlmConfig,
    private val transport: HttpTransport,
    baseUrl: String,
    /** Nazwa dostawcy w komunikatach: "DeepSeek", "Kimi", "zgodne z OpenAI". */
    private val label: String,
) : LlmEngine {
    private val url = baseUrl.trimEnd('/') + "/chat/completions"
    private val host = runCatching { URI(baseUrl).host }.getOrNull().orEmpty()

    override val remote: Boolean get() = host !in OPENAI_LOOPBACK_HOSTS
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
        if (remote && key.isEmpty()) throw LlmConfigError("brak klucza API w ustawieniach ($label)")
        val headers = buildMap {
            put("content-type", "application/json")
            if (key.isNotEmpty()) put("authorization", "Bearer $key")
        }
        val payload = requestBody(system, messages, maxTokens, tools, allowCalls, thinking, stream = onText != null)
        val body = payload.toString()
        val model = (payload["model"] as JsonPrimitive).content
        val timeoutS = if (thinking) config.thinkingTimeoutS else config.timeoutS
        if (onText == null) return withRetries(config.retries) { post(headers, body, model, tools.isNotEmpty(), timeoutS) }
        // Ponowienie po wypowiedzianym fragmencie powtórzyłoby go użytkownikowi, więc wtedy bez ponowień.
        var emitted = false
        val forward: suspend (String) -> Unit = { emitted = true; onText(it) }
        return withRetries(config.retries) { stream(headers, body, model, tools.isNotEmpty(), timeoutS, forward) { emitted } }
    }

    internal fun requestBody(
        system: String,
        messages: List<Message>,
        maxTokens: Int,
        tools: List<ToolSpec> = emptyList(),
        allowCalls: Boolean = true,
        thinking: Boolean = false,
        stream: Boolean = false,
    ): JsonObject = buildJsonObject {
        put("model", if (thinking && config.thinkingModel.isNotBlank()) config.thinkingModel.trim() else config.model)
        putJsonArray("messages") {
            addJsonObject {
                put("role", "system")
                put("content", system)
            }
            for (m in messages) for (item in chatMessages(m)) add(item)
        }
        put("max_tokens", maxTokens + if (thinking) config.thinkingExtraTokens else 0)
        if (tools.isNotEmpty()) {
            // Definicje zostają także po ostatniej rundzie: historia tury zawiera wywołania narzędzi.
            putJsonArray("tools") {
                for (t in tools) addJsonObject {
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", t.name)
                        put("description", t.description)
                        put("parameters", t.parameters)
                    }
                }
            }
            if (!allowCalls) put("tool_choice", "none")
        }
        if (stream) put("stream", true)
    }

    // --- bez strumienia ---

    private suspend fun post(headers: Map<String, String>, body: String, model: String, withTools: Boolean, timeoutS: Double): LlmReply {
        val response = try {
            transport.post(url, headers, body, (timeoutS * 1000).toLong())
        } catch (_: TransportException) {
            throw LlmUnavailable("brak połączenia z $host lub limit czasu ${formatSeconds(timeoutS)} s")
        }
        check(response, model, withTools)
        val root = runCatching { Json.parseToJsonElement(response.body) as? JsonObject }.getOrNull() ?: throw invalid()
        val choice = ((root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject) ?: throw invalid()
        val message = choice["message"] as? JsonObject ?: throw invalid()
        val content = message["content"]
        val text = when {
            content == null || content is JsonNull -> ""
            content is JsonPrimitive && content.isString -> content.content
            else -> throw invalid()
        }
        val calls = toolCalls(message["tool_calls"])
        return reply(text, choice.str("finish_reason"), calls, root.str("model") ?: model, root["usage"] as? JsonObject, if (calls.isEmpty()) null else message)
    }

    private fun check(response: HttpResponse, model: String, withTools: Boolean) {
        val status = response.status
        if (status == 200) return
        val error = errorText(response.body)
        throw when {
            status == 401 || status == 403 || status == 404 ->
                LlmConfigError("API $label zwróciło $status (klucz, model '$model' albo adres): $error")
            status == 429 || status >= 500 -> LlmUnavailable("API $label zwróciło $status: $error")
            status == 400 && withTools && "tool" in error.lowercase() -> LlmToolsUnsupported("model '$model' nie obsługuje narzędzi")
            else -> LlmException("API $label zwróciło $status: $error")
        }
    }

    private fun invalid() = LlmException("niepoprawna odpowiedź API $label")

    private fun reply(text: String, reason: String?, calls: List<ToolCall>, model: String, usage: JsonObject?, raw: JsonElement?): LlmReply {
        val finish = if (calls.isNotEmpty()) Finish.TOOL_USE else when (reason) {
            "stop" -> Finish.STOP
            "length" -> Finish.LENGTH
            "tool_calls", "function_call" -> Finish.TOOL_USE
            "content_filter" -> Finish.REFUSAL
            else -> Finish.OTHER
        }
        return LlmReply(text, finish, model, Usage(usage.count("prompt_tokens"), usage.count("completion_tokens")), calls, raw)
    }

    // --- strumień SSE ---

    private suspend fun stream(
        headers: Map<String, String>,
        body: String,
        model: String,
        withTools: Boolean,
        timeoutS: Double,
        onText: suspend (String) -> Unit,
        emitted: () -> Boolean,
    ): LlmReply {
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val parts = sortedMapOf<Int, CallPart>() // wywołania narzędzi składane z fragmentów po `index`
        var reason: String? = null
        var replyModel = model
        var usage: JsonObject? = null
        var done = false
        val response = try {
            transport.postStream(url, headers, body, (timeoutS * 1000).toLong()) { line ->
                if (done) return@postStream
                val data = sseData(line) ?: return@postStream
                if (data == "[DONE]") {
                    done = true
                    return@postStream
                }
                val chunk = runCatching { Json.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: return@postStream
                chunk.str("model")?.takeIf { it.isNotEmpty() }?.let { replyModel = it }
                (chunk["usage"] as? JsonObject)?.let { usage = it }
                val choice = (chunk["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return@postStream
                choice.str("finish_reason")?.let { reason = it }
                val delta = choice["delta"] as? JsonObject ?: return@postStream
                delta.str("reasoning_content")?.let { reasoning.append(it) }
                (delta["tool_calls"] as? JsonArray)?.forEach { item -> (item as? JsonObject)?.let { mergeCall(parts, it) } }
                val piece = delta.str("content")
                if (!piece.isNullOrEmpty()) {
                    text.append(piece)
                    onText(piece)
                }
            }
        } catch (_: TransportException) {
            throw unavailableOrFailed(emitted(), "przerwane połączenie z $host lub limit czasu ${formatSeconds(timeoutS)} s")
        }
        check(response, model, withTools)
        val named = parts.filterValues { it.name != null }
        val calls = named.map { (i, p) -> ToolCall(p.id ?: "call_$i", p.name!!, arguments(p.arguments.toString())) }
        val full = text.toString()
        val raw = if (calls.isEmpty()) null else buildJsonObject {
            put("role", "assistant")
            put("content", if (full.isEmpty()) JsonNull else JsonPrimitive(full))
            putJsonArray("tool_calls") {
                for ((call, part) in calls.zip(named.values)) addJsonObject {
                    put("id", call.id)
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", call.name)
                        put("arguments", part.arguments.toString())
                    }
                }
            }
            if (reasoning.isNotEmpty()) put("reasoning_content", reasoning.toString())
        }
        return reply(full, reason, calls, replyModel, usage, raw)
    }

    private class CallPart {
        var id: String? = null
        var name: String? = null
        val arguments = StringBuilder()
    }

    private fun mergeCall(parts: MutableMap<Int, CallPart>, item: JsonObject) {
        val index = (item["index"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: parts.size
        val part = parts.getOrPut(index, ::CallPart)
        item.str("id")?.let { part.id = it }
        val fn = item["function"] as? JsonObject ?: return
        fn.str("name")?.let { part.name = (part.name ?: "") + it }
        fn.str("arguments")?.let { part.arguments.append(it) }
    }

    private fun formatSeconds(s: Double): String = if (s == Math.floor(s)) s.toLong().toString() else s.toString()
}

/** Wiadomość w formacie chat/completions: wyniki narzędzi jako role `tool`, odpowiedź z wywołaniami bez zmian (`raw`). */
private fun chatMessages(m: Message): List<JsonObject> {
    if (m.toolResults.isNotEmpty()) {
        return m.toolResults.map { r ->
            buildJsonObject {
                put("role", "tool")
                put("tool_call_id", r.callId)
                put("content", r.content)
            }
        }
    }
    if (m.role == Role.ASSISTANT && m.raw is JsonObject) return listOf(m.raw)
    return listOf(
        buildJsonObject {
            put("role", m.role.wire)
            put("content", m.content)
            if (m.toolCalls.isNotEmpty()) {
                putJsonArray("tool_calls") {
                    for (c in m.toolCalls) addJsonObject {
                        put("id", c.id)
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", c.name)
                            put("arguments", c.arguments.toString())
                        }
                    }
                }
            }
        },
    )
}

private fun toolCalls(raw: JsonElement?): List<ToolCall> {
    val items = raw as? JsonArray ?: return emptyList()
    return items.mapIndexedNotNull { i, item ->
        val obj = item as? JsonObject ?: return@mapIndexedNotNull null
        val fn = obj["function"] as? JsonObject ?: return@mapIndexedNotNull null
        val name = fn.str("name") ?: return@mapIndexedNotNull null
        val args = fn["arguments"]
        ToolCall(obj.str("id") ?: "call_$i", name, if (args is JsonObject) args else arguments((args as? JsonPrimitive)?.contentOrNull))
    }
}

/** Argumenty wywołania: tekst JSON z obiektem; inne wartości dają pusty obiekt. */
private fun arguments(raw: String?): JsonObject {
    if (raw.isNullOrBlank()) return JsonObject(emptyMap())
    return runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
}

private fun JsonObject?.count(key: String): Int? =
    (this?.get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** Opis błędu z odpowiedzi: `error.message`, `error` jako tekst albo surowa treść, najwyżej 200 znaków. */
private fun errorText(raw: String): String {
    val root = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
    val error = root?.get("error")
    val text = when (error) {
        is JsonObject -> error.str("message")
        is JsonPrimitive -> error.takeIf { it.isString }?.content
        else -> null
    } ?: raw
    return cpTake(text, MAX_OPENAI_ERROR_TEXT).ifEmpty { "brak opisu" }
}
