package pl.iris.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Treść SSE z wierszy `data:`; każdy element to JSON albo `[DONE]`. */
fun sse(vararg data: String): String = data.joinToString("") { "data: $it\n\n" }

class OpenAiEngineTest {
    private val hello = listOf(Message(Role.USER, "Cześć"))

    private fun engine(
        transport: FakeTransport,
        config: LlmConfig = LlmConfig(model = "deepseek-chat"),
        key: String? = "sk-test-key",
        base: String = "https://api.deepseek.com",
    ) = OpenAiEngine({ key }, config, transport, base, "DeepSeek")

    private fun ok(content: String? = "Dzień dobry.", finish: String = "stop", extra: String = ""): HttpResponse {
        val c = if (content == null) "null" else JsonPrimitive(content).toString()
        return HttpResponse(
            200,
            """{"model":"deepseek-chat","choices":[{"index":0,"message":{"role":"assistant","content":$c$extra},"finish_reason":"$finish"}],
               "usage":{"prompt_tokens":11,"completion_tokens":4}}""",
        )
    }

    private fun body(t: FakeTransport, i: Int = 0) = Json.parseToJsonElement(t.requests[i].body).jsonObject

    @Test
    fun `request to chat completions with the system prompt first`() = runTest {
        val t = FakeTransport(listOf(ok()))
        val reply = engine(t).complete("SYS", hello, 300)
        val r = t.requests.single()
        assertEquals("https://api.deepseek.com/chat/completions", r.url)
        assertEquals("Bearer sk-test-key", r.headers["authorization"])
        assertEquals("application/json", r.headers["content-type"])
        assertEquals(30_000, r.timeoutMs)
        val b = body(t)
        assertEquals("deepseek-chat", b.getValue("model").jsonPrimitive.content)
        assertEquals(300, b.getValue("max_tokens").jsonPrimitive.content.toInt())
        val messages = b.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("system", "user"), messages.map { it.getValue("role").jsonPrimitive.content })
        assertEquals("SYS", messages[0].getValue("content").jsonPrimitive.content)
        for (absent in listOf("tools", "tool_choice", "stream", "temperature")) assertFalse(absent in b, absent)
        assertEquals("Dzień dobry.", reply.text)
        assertEquals(Finish.STOP, reply.finish)
        assertEquals(Usage(11, 4), reply.usage)
        assertNull(reply.raw)
    }

    @Test
    fun `thinking uses the reasoning model, a larger budget and a longer timeout`() = runTest {
        val t = FakeTransport(listOf(ok(), ok()))
        val cfg = LlmConfig(model = "deepseek-chat", thinkingModel = "deepseek-reasoner")
        engine(t, cfg).complete("S", hello, 300, emptyList(), true, true, null)
        assertEquals("deepseek-reasoner", body(t).getValue("model").jsonPrimitive.content)
        assertEquals(6300, body(t).getValue("max_tokens").jsonPrimitive.content.toInt())
        assertEquals(120_000, t.requests[0].timeoutMs)
        // Bez modelu do myślenia ten sam model, tylko większy budżet.
        engine(t, LlmConfig(model = "kimi-k2")).complete("S", hello, 300, emptyList(), true, true, null)
        assertEquals("kimi-k2", body(t, 1).getValue("model").jsonPrimitive.content)
    }

    @Test
    fun `tools are functions, calls come back and the reply is echoed with tool results`() = runTest {
        val call = ""","tool_calls":[{"id":"call_7","type":"function","function":{"name":"iris_recall","arguments":"{\"query\":\"pies\"}"}}]"""
        val t = FakeTransport(listOf(ok(null, "tool_calls", call), ok("Kojarzę psa.")))
        val e = engine(t)
        val first = e.complete("S", hello, 300, listOf(RECALL_TOOL), true)
        val tools = body(t).getValue("tools").jsonArray.single().jsonObject
        assertEquals("function", tools.getValue("type").jsonPrimitive.content)
        assertEquals("iris_recall", tools.getValue("function").jsonObject.getValue("name").jsonPrimitive.content)
        assertFalse("tool_choice" in body(t))
        assertEquals(Finish.TOOL_USE, first.finish)
        assertEquals(ToolCall("call_7", "iris_recall", JsonObject(mapOf("query" to JsonPrimitive("pies")))), first.toolCalls.single())
        val history = hello + Message(Role.ASSISTANT, "", first.toolCalls, raw = first.raw) +
            Message(Role.USER, "", toolResults = listOf(ToolResult("call_7", "iris_recall", "pies (0.8)")))
        e.complete("S", history, 300, listOf(RECALL_TOOL), false)
        val b = body(t, 1)
        assertEquals("none", b.getValue("tool_choice").jsonPrimitive.content)
        val messages = b.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("system", "user", "assistant", "tool"), messages.map { it.getValue("role").jsonPrimitive.content })
        assertEquals("call_7", messages[2].getValue("tool_calls").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content)
        assertEquals("call_7", messages[3].getValue("tool_call_id").jsonPrimitive.content)
        assertEquals("pies (0.8)", messages[3].getValue("content").jsonPrimitive.content)
    }

    @Test
    fun `finish reasons map like on the host`() = runTest {
        for ((reason, finish) in listOf("stop" to Finish.STOP, "length" to Finish.LENGTH, "content_filter" to Finish.REFUSAL, "x" to Finish.OTHER)) {
            assertEquals(finish, engine(FakeTransport(listOf(ok(finish = reason)))).complete("S", hello, 10).finish, reason)
        }
    }

    @Test
    fun `errors are classified and keep the key out`() = runTest {
        fun err(status: Int, text: String = "nope") = HttpResponse(status, """{"error":{"message":"$text"}}""")
        val config = assertFailsWith<LlmConfigError> { engine(FakeTransport(listOf(err(401)))).complete("S", hello, 10) }
        assertTrue("401" in config.message!! && "deepseek-chat" in config.message!!)
        assertFalse("sk-test-key" in config.message!!)
        assertFailsWith<LlmUnavailable> { engine(FakeTransport(listOf(err(429))), LlmConfig(model = "m", retries = 0)).complete("S", hello, 10) }
        assertFailsWith<LlmUnavailable> { engine(FakeTransport(listOf(err(503))), LlmConfig(model = "m", retries = 0)).complete("S", hello, 10) }
        assertFailsWith<LlmToolsUnsupported> {
            engine(FakeTransport(listOf(err(400, "this model does not support tools")))).complete("S", hello, 10, listOf(RECALL_TOOL), true)
        }
        val plain = assertFailsWith<LlmException> { engine(FakeTransport(listOf(HttpResponse(400, "zły format")))).complete("S", hello, 10) }
        assertEquals("API DeepSeek zwróciło 400: zły format", plain.message)
        assertFailsWith<LlmException> { engine(FakeTransport(listOf(HttpResponse(200, "{}")))).complete("S", hello, 10) }
        val down = assertFailsWith<LlmUnavailable> {
            engine(FakeTransport(listOf(TransportException("x"))), LlmConfig(model = "m", retries = 0)).complete("S", hello, 10)
        }
        assertEquals("brak połączenia z api.deepseek.com lub limit czasu 30 s", down.message)
    }

    @Test
    fun `a missing key stops a remote engine, a loopback server needs none`() = runTest {
        val t = FakeTransport(listOf(ok()))
        assertFailsWith<LlmConfigError> { engine(t, key = " ").complete("S", hello, 10) }
        assertTrue(t.requests.isEmpty())
        val local = engine(t, key = null, base = "http://127.0.0.1:8080/v1")
        assertFalse(local.remote)
        local.complete("S", hello, 10)
        assertFalse("authorization" in t.requests.single().headers)
        assertTrue(engine(t).remote)
    }

    @Test
    fun `a stream emits text pieces and assembles tool calls with the reasoning`() = runTest {
        val stream = sse(
            """{"model":"deepseek-reasoner","choices":[{"delta":{"role":"assistant","reasoning_content":"Myślę"}}]}""",
            """{"choices":[{"delta":{"content":"Sprawdzam."}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"iris_web","arguments":"{\"que"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"_search","arguments":"ry\":\"pogoda\"}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":5,"completion_tokens":9}}""",
            "[DONE]",
            """{"choices":[{"delta":{"content":"po końcu"}}]}""",
        )
        val t = FakeTransport(listOf(HttpResponse(200, stream)))
        val pieces = mutableListOf<String>()
        val reply = engine(t).complete("S", hello, 300, listOf(WEB_SEARCH_TOOL), true, false) { pieces += it }
        assertEquals(true, body(t).getValue("stream").jsonPrimitive.content.toBoolean())
        assertEquals(listOf("Sprawdzam."), pieces)
        assertEquals("Sprawdzam.", reply.text)
        assertEquals(Finish.TOOL_USE, reply.finish)
        assertEquals("deepseek-reasoner", reply.model)
        assertEquals(Usage(5, 9), reply.usage)
        assertEquals(ToolCall("call_1", "iris_web_search", JsonObject(mapOf("query" to JsonPrimitive("pogoda")))), reply.toolCalls.single())
        val raw = assertIs<JsonObject>(reply.raw)
        assertEquals("Myślę", raw.getValue("reasoning_content").jsonPrimitive.content)
        assertEquals("Sprawdzam.", raw.getValue("content").jsonPrimitive.content)
        val fn = raw.getValue("tool_calls").jsonArray.single().jsonObject.getValue("function").jsonObject
        assertEquals("{\"query\":\"pogoda\"}", fn.getValue("arguments").jsonPrimitive.content)
    }

    @Test
    fun `a stream that breaks after text is not retried`() = runTest {
        val broken = object : HttpTransport {
            var calls = 0

            override suspend fun post(url: String, headers: Map<String, String>, body: String, timeoutMs: Long) = error("bez strumienia")

            override suspend fun postStream(url: String, headers: Map<String, String>, body: String, timeoutMs: Long, onLine: suspend (String) -> Unit): HttpResponse {
                calls++
                onLine("""data: {"choices":[{"delta":{"content":"Pierwsze zdanie. "}}]}""")
                throw TransportException("przerwane")
            }
        }
        val e = OpenAiEngine({ "k" }, LlmConfig(model = "m", retries = 2), broken, "https://api.example", "zgodne z OpenAI")
        val error = assertFailsWith<LlmException> { e.complete("S", hello, 10, emptyList(), true, false) {} }
        assertFalse(error is LlmUnavailable)
        assertEquals(1, broken.calls)
    }

    @Test
    fun `a stream that fails before text is retried and status errors are classified`() = runTest {
        val t = FakeTransport(listOf(HttpResponse(503, "busy"), HttpResponse(200, sse("""{"choices":[{"delta":{"content":"Jest."},"finish_reason":"stop"}]}"""))))
        val reply = engine(t, LlmConfig(model = "m", retries = 1)).complete("S", hello, 10, emptyList(), true, false) {}
        assertEquals("Jest.", reply.text)
        assertEquals(2, t.requests.size)
        assertFailsWith<LlmConfigError> {
            engine(FakeTransport(listOf(HttpResponse(404, "{}")))).complete("S", hello, 10, emptyList(), true, false) {}
        }
    }
}
