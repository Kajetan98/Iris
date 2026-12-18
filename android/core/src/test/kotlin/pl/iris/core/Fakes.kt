package pl.iris.core

/**
 * Silnik z gotowymi odpowiedziami; zapisuje wywołania, oferowane narzędzia i tryb myślenia. Z [supportsStream] oddaje tekst
 * odpowiedzi przez `onText` kawałkami po [piece] znaków.
 */
class ScriptedEngine(
    replies: List<Any> = listOf("Dobrze."),
    override val remote: Boolean = false,
    override val supportsTools: Boolean = false,
    override val supportsStream: Boolean = false,
    override val supportsThinking: Boolean = false,
    private val piece: Int = 7,
) : LlmEngine {
    private val replies = replies.toMutableList()
    val calls = mutableListOf<Triple<String, List<Message>, Int>>()
    val offered = mutableListOf<List<String>>() // nazwy narzędzi przy każdym zapytaniu (puste przy zakazie wywołań)
    val thinking = mutableListOf<Boolean>()
    val streamed = mutableListOf<Boolean>()

    override suspend fun complete(system: String, messages: List<Message>, maxTokens: Int, tools: List<ToolSpec>, allowCalls: Boolean): LlmReply =
        complete(system, messages, maxTokens, tools, allowCalls, false, null)

    override suspend fun complete(system: String, messages: List<Message>, maxTokens: Int): LlmReply =
        complete(system, messages, maxTokens, emptyList(), true, false, null)

    override suspend fun complete(
        system: String,
        messages: List<Message>,
        maxTokens: Int,
        tools: List<ToolSpec>,
        allowCalls: Boolean,
        thinking: Boolean,
        onText: (suspend (String) -> Unit)?,
    ): LlmReply {
        offered += if (allowCalls) tools.map { it.name } else emptyList()
        this.thinking += thinking
        streamed += onText != null
        val reply = next(system, messages, maxTokens)
        if (onText != null) reply.text.chunked(piece).forEach { onText(it) }
        return reply
    }

    private fun next(system: String, messages: List<Message>, maxTokens: Int): LlmReply {
        calls += Triple(system, messages.toList(), maxTokens)
        val item = if (replies.size > 1) replies.removeAt(0) else replies[0]
        return when (item) {
            is Exception -> throw item
            is LlmReply -> item
            else -> LlmReply(item.toString(), Finish.STOP, "scripted", Usage(10, 5))
        }
    }

    /** Tylko zapytania rozmowy, bez zapytań o pojęcia z wypowiedzi. */
    val chatCalls get() = calls.filter { it.first != CONCEPTS_PROMPT }
}

/** Transport z gotowymi odpowiedziami HTTP; zapisuje żądania. */
class FakeTransport(private val responses: List<Any>) : HttpTransport {
    class Request(val url: String, val headers: Map<String, String>, val body: String, val timeoutMs: Long)

    val requests = mutableListOf<Request>()
    private var next = 0

    override suspend fun post(url: String, headers: Map<String, String>, body: String, timeoutMs: Long): HttpResponse {
        requests += Request(url, headers, body, timeoutMs)
        val item = responses[minOf(next++, responses.size - 1)]
        if (item is Exception) throw item
        return item as HttpResponse
    }
}

fun okBody(text: String = "Cześć.", stop: String = "end_turn", model: String = "claude-opus-5-5"): String =
    """{"id":"msg_1","type":"message","role":"assistant","model":"$model","stop_reason":"$stop",
       "content":[{"type":"thinking","thinking":"..."},{"type":"text","text":${kotlinx.serialization.json.JsonPrimitive(text)}}],
       "usage":{"input_tokens":12,"cache_creation_input_tokens":3,"cache_read_input_tokens":5,"output_tokens":7}}"""

/** Odpowiedź silnika z jednym wywołaniem narzędzia. */
fun toolCall(name: String, vararg args: Pair<String, String>, id: String = "t1"): LlmReply = LlmReply(
    "", Finish.TOOL_USE, "scripted", Usage(1, 1),
    listOf(ToolCall(id, name, kotlinx.serialization.json.JsonObject(args.associate { it.first to kotlinx.serialization.json.JsonPrimitive(it.second) }))),
)
