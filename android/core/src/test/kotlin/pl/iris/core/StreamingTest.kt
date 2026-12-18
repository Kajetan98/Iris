package pl.iris.core

import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Tryb myślenia, odpowiedź zdanie po zdaniu i wyszukiwanie (docs/spec.md, sekcje 12 i 14; ADR-0004). */
class StreamingTest {
    private val t0 = Instant.parse("2026-10-28T16:05:00Z")

    private class Search(private val results: List<SearchResult> = emptyList(), private val fail: String? = null) : WebSearch {
        val queries = mutableListOf<String>()

        override suspend fun search(query: String): List<SearchResult> {
            queries += query
            if (fail != null) throw SearchException(fail)
            return results
        }
    }

    private inner class Rig(scope: TestScope, val engine: ScriptedEngine, llm: LlmConfig, val search: Search?) {
        val clock = ManualClock(t0)
        val config = CoreConfig(memory = MemoryConfig(infer = InferPolicy.NEVER), llm = llm)
        val chat = Chat(config, clock, InMemoryMemoryStore(), Assistant(engine, config.llm), scope, ZoneOffset.ofHours(1), search = search)
        val sentences = mutableListOf<String>()

        suspend fun turn(text: String): ChatReply = chat.say(text) { sentences += it }.also { chat.idle() }

        fun toolResult(call: Int): ToolResult = engine.calls[call].second.last().toolResults.single()
    }

    private fun TestScope.rig(
        replies: List<Any>,
        stream: Boolean = true,
        thinks: Boolean = true,
        tools: Boolean = true,
        llm: LlmConfig = LlmConfig(),
        search: Search? = null,
    ) = Rig(this, ScriptedEngine(replies, remote = true, supportsTools = tools, supportsStream = stream, supportsThinking = thinks), llm, search)

    // ---- tryb myślenia ----

    @Test
    fun `thinking is asked by a phrase, always or never, and only from engines that have it`() = runTest {
        val r = rig(listOf("Dobrze."))
        r.turn("Zastanów się, co wybrać")
        r.turn("Co wybrać?")
        assertEquals(listOf(true, false), r.engine.thinking)
        val always = rig(listOf("Dobrze."), llm = LlmConfig(thinking = ThinkingMode.ALWAYS))
        always.turn("Co wybrać?")
        val off = rig(listOf("Dobrze."), llm = LlmConfig(thinking = ThinkingMode.OFF))
        off.turn("Zastanów się, co wybrać")
        val unable = rig(listOf("Dobrze."), thinks = false)
        unable.turn("Zastanów się, co wybrać")
        assertEquals(listOf(true, false, false), listOf(always, off, unable).map { it.engine.thinking.single() })
    }

    // ---- zdania ----

    @Test
    fun `sentences arrive while the engine streams and make up the answer`() = runTest {
        val r = rig(listOf("Jest wtorek. Godz. **czternasta**!\nA jutro środa"))
        val reply = r.turn("Jaki dziś dzień?")
        assertEquals(listOf("Jest wtorek.", "Godz. czternasta!", "A jutro środa"), r.sentences)
        assertEquals("Jest wtorek. Godz. czternasta! A jutro środa", reply.text)
        assertEquals(listOf(true), r.engine.streamed)
    }

    @Test
    fun `without streaming the sentences come after the whole answer`() = runTest {
        val r = rig(listOf("Raz. Dwa."), stream = false)
        r.turn("Policz")
        assertEquals(listOf("Raz.", "Dwa."), r.sentences)
        assertEquals(listOf(false), r.engine.streamed)
        val off = rig(listOf("Raz. Dwa."), llm = LlmConfig(stream = false))
        off.turn("Policz")
        assertEquals(listOf(false), off.engine.streamed)
        assertEquals(listOf("Raz.", "Dwa."), off.sentences)
    }

    @Test
    fun `the sentence before a tool call is spoken and stays in the answer`() = runTest {
        val call = toolCall("iris_web_search", "query" to "pogoda Kraków").copy(text = "Sprawdzam.")
        val search = Search(listOf(SearchResult("Pogoda Kraków", "Jutro słońce.", "https://www.pogoda.example/krakow")))
        val r = rig(listOf(call, "Według pogoda.example jutro będzie słońce."), search = search)
        val reply = r.turn("Jaka jutro pogoda w Krakowie?")
        assertEquals(listOf("Sprawdzam.", "Według pogoda.example jutro będzie słońce."), r.sentences)
        assertEquals("Sprawdzam. Według pogoda.example jutro będzie słońce.", reply.text)
        assertEquals(listOf("pogoda Kraków"), search.queries)
        assertEquals("$SEARCH_HEADER\n1. Pogoda Kraków: Jutro słońce. (pogoda.example)", r.toolResult(1).content)
        assertTrue("iris_web_search" in r.engine.offered.first())
    }

    @Test
    fun `a late reminder is the first piece and a local answer is one piece`() = runTest {
        val r = rig(listOf("Dzień dobry."))
        r.turn("Przypomnij mi za 10 minut, że wyjąć pranie")
        assertEquals(1, r.sentences.size) // odpowiedź programu w całości
        r.sentences.clear()
        r.clock.advance(3600.0)
        val reply = r.turn("Dzień dobry")
        assertEquals(listOf("Zaległe przypomnienie z 17:15: wyjąć pranie.", "Dzień dobry."), r.sentences)
        assertEquals("Zaległe przypomnienie z 17:15: wyjąć pranie. Dzień dobry.", reply.text)
    }

    @Test
    fun `a model that rejects tools gets memory in the context for the rest of the session`() = runTest {
        val r = rig(listOf(LlmToolsUnsupported("bez narzędzi"), "Dobrze.", "Też dobrze."))
        assertEquals("Dobrze.", r.turn("Cześć").text)
        r.turn("Hej")
        assertEquals(3, r.engine.offered.size)
        assertTrue(r.engine.offered[0].isNotEmpty())
        assertTrue(r.engine.offered.drop(1).all { it.isEmpty() }) // ponowienie i następna tura bez narzędzi
    }

    // ---- wyszukiwanie ----

    @Test
    fun `the search tool is offered only with a search engine and checks the query`() = runTest {
        val none = rig(listOf("Dobrze."))
        none.turn("Cześć")
        assertFalse("iris_web_search" in none.engine.offered.first())
        val search = Search()
        val r = rig(
            listOf(
                toolCall("iris_web_search", "query" to "objawy cukrzycy u mamy"), "Nie szukam tego.",
                toolCall("iris_web_search", "query" to "x".repeat(MAX_SEARCH_QUERY + 1)), "Za długie.",
                toolCall("iris_web_search", "query" to "kino Kraków"), "Nic nie ma.",
            ),
            search = search,
        )
        r.turn("Sprawdź coś")
        assertEquals(ToolResult("t1", "iris_web_search", SEARCH_SENSITIVE, isError = true), r.toolResult(1))
        r.turn("Sprawdź coś innego")
        assertTrue(r.toolResult(3).isError && "do 200 znaków" in r.toolResult(3).content)
        r.turn("Co grają w kinie?")
        assertEquals(SEARCH_NO_RESULTS, r.toolResult(5).content)
        assertEquals(listOf("kino Kraków"), search.queries) // dane wrażliwe i za długie zapytanie nie wychodzą
        val broken = rig(listOf(toolCall("iris_web_search", "query" to "kino"), "Nie działa."), search = Search(fail = "odpowiedź 429"))
        broken.turn("Co grają?")
        assertEquals(ToolResult("t1", "iris_web_search", "Wyszukiwanie nie działa (odpowiedź 429).", isError = true), broken.toolResult(1))
    }

    @Test
    fun `brave gets the query, the key header and the language`() = runTest {
        class Get(val response: Any) : HttpGet {
            val urls = mutableListOf<String>()
            val headers = mutableListOf<Map<String, String>>()

            override suspend fun get(url: String, timeoutMs: Long): HttpResponse = error("bez nagłówków")

            override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Long): HttpResponse {
                urls += url
                this.headers += headers
                if (response is Exception) throw response
                return response as HttpResponse
            }
        }
        val body = """{"web":{"results":[{"title":"Kino <b>Pod Baranami</b>","url":"https://kino.example/","description":"Repertuar &amp; bilety"}]}}"""
        val ok = Get(HttpResponse(200, body))
        val results = BraveSearch({ " brave-key " }, SearchConfig(maxResults = 3), ok).search("kino Kraków")
        assertEquals("$BRAVE_URL?q=kino+Krak%C3%B3w&count=3&search_lang=pl", ok.urls.single())
        assertEquals(mapOf("Accept" to "application/json", "X-Subscription-Token" to "brave-key"), ok.headers.single())
        assertEquals(listOf(SearchResult("Kino Pod Baranami", "Repertuar & bilety", "https://kino.example/")), results)
        suspend fun failure(response: Any, key: String = "k"): String? =
            runCatching { BraveSearch({ key }, SearchConfig(), Get(response)).search("x") }.exceptionOrNull()?.message
        assertEquals("odpowiedź 401", failure(HttpResponse(401, "")))
        assertEquals("odpowiedź nie jest JSON-em", failure(HttpResponse(200, "<html>")))
        assertEquals("brak połączenia albo limit czasu 10 s", failure(TransportException("x")))
        assertEquals("brak klucza Brave Search", failure(HttpResponse(200, "{}"), key = " "))
    }

    @Test
    fun `domains and entities follow the python rules`() {
        assertEquals("example.com", domain("https://WWW.Example.com:8080/a?b"))
        assertEquals("example.com", domain("https://user:pw@example.com/"))
        assertEquals("::1", domain("http://[::1]:80/"))
        assertEquals("bez-hosta", domain("bez-hosta"))
        assertEquals("& < > \" ' \u00a0 – € ę \ufffd", htmlUnescape("&amp; &lt; &gt; &quot; &#39; &nbsp; &ndash; &#x20AC; &#281 &#0;"))
        assertEquals("€", htmlUnescape("&#128;"))
        assertEquals("&nieznana;", htmlUnescape("&nieznana;"))
    }

    // ---- Claude: strumień SSE ----

    private fun claudeSse(vararg blocks: JsonObject, stop: String = "end_turn", piece: Int = 5): String {
        val events = mutableListOf<String>()
        events += """{"type":"message_start","message":{"id":"m","type":"message","role":"assistant","model":"claude-opus-5-5","content":[],"stop_reason":null,"usage":{"input_tokens":10,"cache_read_input_tokens":2,"output_tokens":1}}}"""
        blocks.forEachIndexed { i, block ->
            when (block.getValue("type").jsonPrimitive.content) {
                "text" -> {
                    events += """{"type":"content_block_start","index":$i,"content_block":{"type":"text","text":""}}"""
                    block.getValue("text").jsonPrimitive.content.chunked(piece).forEach {
                        events += """{"type":"content_block_delta","index":$i,"delta":{"type":"text_delta","text":${JsonPrimitive(it)}}}"""
                    }
                }
                "thinking" -> {
                    events += """{"type":"content_block_start","index":$i,"content_block":{"type":"thinking","thinking":"","signature":""}}"""
                    events += """{"type":"content_block_delta","index":$i,"delta":{"type":"thinking_delta","thinking":"Rozważam."}}"""
                    events += """{"type":"content_block_delta","index":$i,"delta":{"type":"signature_delta","signature":"sig"}}"""
                }
                else -> {
                    val start = JsonObject(block + ("input" to JsonObject(emptyMap())))
                    events += """{"type":"content_block_start","index":$i,"content_block":$start}"""
                    val json = block.getValue("input").toString()
                    json.chunked(4).forEach {
                        events += """{"type":"content_block_delta","index":$i,"delta":{"type":"input_json_delta","partial_json":${JsonPrimitive(it)}}}"""
                    }
                }
            }
            events += """{"type":"content_block_stop","index":$i}"""
        }
        events += """{"type":"message_delta","delta":{"stop_reason":"$stop","stop_sequence":null},"usage":{"output_tokens":17}}"""
        events += """{"type":"message_stop"}"""
        return events.joinToString("") { "event: x\ndata: $it\n\n" }
    }

    private fun text(t: String) = buildJsonObject {
        put("type", "text")
        put("text", t)
    }

    @Test
    fun `claude streams text and returns the same reply as without a stream`() = runTest {
        val transport = FakeTransport(listOf(HttpResponse(200, claudeSse(text("Dzień dobry. Co słychać?")))))
        val pieces = mutableListOf<String>()
        val reply = ClaudeEngine({ "k" }, LlmConfig(), transport).complete("S", listOf(Message(Role.USER, "Hej")), 300, emptyList(), true, false) { pieces += it }
        assertEquals("Dzień dobry. Co słychać?", pieces.joinToString(""))
        assertTrue(pieces.size > 1)
        assertEquals("Dzień dobry. Co słychać?", reply.text)
        assertEquals(Finish.STOP, reply.finish)
        assertEquals(Usage(12, 17), reply.usage)
        val body = Json.parseToJsonElement(transport.requests.single().body).jsonObject
        assertEquals("true", body.getValue("stream").jsonPrimitive.content)
    }

    @Test
    fun `claude assembles tool calls and keeps thinking blocks for the next request`() = runTest {
        val thinking = buildJsonObject { put("type", "thinking") }
        val call = buildJsonObject {
            put("type", "tool_use")
            put("id", "tu_1")
            put("name", "iris_web_search")
            put("input", buildJsonObject { put("query", "kino Kraków") })
        }
        val transport = FakeTransport(listOf(HttpResponse(200, claudeSse(thinking, text("Sprawdzam."), call, stop = "tool_use"))))
        val pieces = mutableListOf<String>()
        val reply = ClaudeEngine({ "k" }, LlmConfig(), transport).complete("S", listOf(Message(Role.USER, "Hej")), 300, listOf(WEB_SEARCH_TOOL), true, false) { pieces += it }
        assertEquals("Sprawdzam.", pieces.joinToString(""))
        assertEquals(Finish.TOOL_USE, reply.finish)
        assertEquals(ToolCall("tu_1", "iris_web_search", JsonObject(mapOf("query" to JsonPrimitive("kino Kraków")))), reply.toolCalls.single())
        val raw = reply.raw!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("thinking", "text", "tool_use"), raw.map { it.getValue("type").jsonPrimitive.content })
        assertEquals("Rozważam.", raw[0].getValue("thinking").jsonPrimitive.content)
        assertEquals("sig", raw[0].getValue("signature").jsonPrimitive.content)
    }

    @Test
    fun `claude thinking raises effort, budget and timeout`() = runTest {
        val transport = FakeTransport(listOf(HttpResponse(200, okBody())))
        ClaudeEngine({ "k" }, LlmConfig(), transport).complete("S", listOf(Message(Role.USER, "Hej")), 300, emptyList(), true, true, null)
        val r = transport.requests.single()
        val body = Json.parseToJsonElement(r.body).jsonObject
        assertEquals("high", body.getValue("output_config").jsonObject.getValue("effort").jsonPrimitive.content)
        assertEquals(300 + 2000 + 6000, body.getValue("max_tokens").jsonPrimitive.content.toInt())
        assertEquals(120_000, r.timeoutMs)
        assertFalse("stream" in body)
    }

    @Test
    fun `a claude stream error event is classified and not retried after text`() = runTest {
        val overloaded = "data: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}\n\n"
        val transport = FakeTransport(listOf(HttpResponse(200, overloaded), HttpResponse(200, claudeSse(text("Jest.")))))
        val reply = ClaudeEngine({ "k" }, LlmConfig(retries = 1), transport).complete("S", listOf(Message(Role.USER, "Hej")), 10, emptyList(), true, false) {}
        assertEquals("Jest.", reply.text)
        assertEquals(2, transport.requests.size)
        val afterText = claudeSse(text("Pierwsze zdanie. ")).substringBefore("event: x\ndata: {\"type\":\"content_block_stop\"") + overloaded
        val once = FakeTransport(listOf(HttpResponse(200, afterText)))
        val error = runCatching {
            ClaudeEngine({ "k" }, LlmConfig(retries = 2), once).complete("S", listOf(Message(Role.USER, "Hej")), 10, emptyList(), true, false) {}
        }.exceptionOrNull()
        assertTrue(error is LlmException && error !is LlmUnavailable, error.toString())
        assertEquals(1, once.requests.size)
    }
}
