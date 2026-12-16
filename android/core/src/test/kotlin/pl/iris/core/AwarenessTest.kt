package pl.iris.core

import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** Wiedza o sobie w aplikacji (docs/spec.md, sekcje 9 i 14; ADR-0003): rozmowy, przypomnienia, raport stanu. */
class AwarenessTest {
    private val t0 = Instant.parse("2026-12-16T16:05:00Z") // 17:05 w strefie +01:00

    private class FakeScheduler : ReminderScheduler {
        val scheduled = mutableListOf<Long>()
        val cancelled = mutableListOf<Long>()

        override fun schedule(reminder: Reminder) {
            scheduled += reminder.id
        }

        override fun cancel(id: Long) {
            cancelled += id
        }
    }

    private inner class Rig(scope: TestScope, replies: List<Any>, tools: Boolean, remote: Boolean, withEngine: Boolean, useMemory: Boolean) {
        val clock = ManualClock(t0)
        val store = InMemoryMemoryStore()
        val journal = InMemoryJournalStore()
        val scheduler = FakeScheduler()
        val engine = ScriptedEngine(replies, remote, tools)
        val config = CoreConfig(
            memory = MemoryConfig(infer = InferPolicy.NEVER),
            llm = LlmConfig(sendMemory = if (useMemory) SendMemory.ALWAYS else SendMemory.NEVER),
        )
        val chat = Chat(
            config, clock, store, if (withEngine) Assistant(engine, config.llm) else null, scope, ZoneOffset.ofHours(1),
            journal, scheduler, StatusContext(0.0, 3, "Claude, model claude-opus-5-5, zdalny") { AppInfo("0.1.21", voice = true, notifications = false) },
        )

        suspend fun turn(text: String): ChatReply = chat.say(text).also { chat.idle() }

        fun context(i: Int = -1): String = engine.chatCalls[if (i < 0) engine.chatCalls.size + i else i].second.last().content

        fun toolResult(call: Int): ToolResult = engine.calls[call].second.last().toolResults.single()
    }

    private fun TestScope.rig(
        replies: List<Any> = listOf("Dobrze."),
        tools: Boolean = false,
        remote: Boolean = false,
        withEngine: Boolean = true,
        useMemory: Boolean = true,
    ) = Rig(this, replies, tools, remote, withEngine, useMemory)

    // ---- przypomnienia ----

    @Test
    fun `reminder commands work without a model and schedule alarms`() = runTest {
        val r = rig(withEngine = false)
        val set = r.turn("Przypomnij mi za 10 minut, że wyjąć pranie.")
        assertEquals(ChatReply("Dobrze, przypomnę dziś o 17:15.", false, null, Usage(0, 0)), set)
        r.turn("przypomnij mi jutro o 9 o fryzjerze")
        assertEquals("Masz 2 przypomnienia: dziś o 17:15, jutro o 9:00.", r.turn("jakie mam przypomnienia?").text)
        assertEquals(listOf(1L, 2L), r.scheduler.scheduled)
        assertEquals(listOf("wyjąć pranie", "o fryzjerze"), r.chat.reminders().map { it.text })
        assertTrue(r.turn("przypomnij mi za 5 sekund test").text.startsWith("Mogę przypomnieć najwcześniej"))
        assertTrue(r.chat.cancelReminder(2))
        assertFalse(r.chat.cancelReminder(2))
        assertEquals("Usunięte przypomnienia: 1.", r.turn("usuń przypomnienia").text)
        assertEquals(listOf(2L, 1L), r.scheduler.cancelled)
        // Bez określenia czasu "przypomnij mi" to pytanie do modelu, a go nie ma.
        assertFailsWith<ChatDisabled> { r.turn("Przypomnij mi, jak się nazywa stolica Francji") }
    }

    @Test
    fun `a due reminder that was not delivered opens the next reply and expires after the keep time`() = runTest {
        val r = rig(listOf("Dzień dobry."))
        r.turn("Przypomnij mi za 10 minut, że wyjąć pranie")
        r.clock.advance(3600.0)
        assertEquals("Zaległe przypomnienie z 17:15: wyjąć pranie. Dzień dobry.", r.turn("Dzień dobry").text)
        assertTrue(r.chat.reminders().isEmpty())
        r.turn("przypomnij mi za 10 minut o czymś")
        r.clock.advance(8 * 86400.0)
        assertEquals("Dzień dobry.", r.turn("Cześć").text) // starsze niż keepDays znika bez odczytania
        assertTrue(r.chat.reminders().isEmpty())
    }

    @Test
    fun `the remind tool sets a reminder and reports a bad time`() = runTest {
        val r = rig(
            listOf(
                toolCall("iris_remind", "text" to "wyjąć pranie", "when" to "za 20 minut"), "Dobrze.",
                toolCall("iris_remind", "text" to "coś", "when" to "kiedyś"), "Nie wiem kiedy.",
            ),
            tools = true,
        )
        r.turn("Daj mi znać za 20 minut, że trzeba wyjąć pranie")
        assertEquals(ToolResult("t1", "iris_remind", "Przypomnę dziś o 17:25."), r.toolResult(1))
        assertEquals(listOf("tool"), r.chat.reminders().map { it.by })
        r.turn("Daj znać kiedyś")
        val bad = r.toolResult(3)
        assertTrue(bad.isError && bad.content.startsWith("Nie rozumiem czasu: kiedyś."))
    }

    // ---- rozmowy ----

    @Test
    fun `turns make episodes and the next conversation sees the previous one`() = runTest {
        val r = rig(listOf("Dobrze."))
        r.turn("zapamiętaj, że lampa stoi w salonie")
        r.turn("Jak się masz?")
        assertTrue("Rozmowa: od 17:05, wypowiedź nr 2" in r.context(), r.context())
        r.clock.advance(3600.0)
        r.turn("Co słychać?")
        assertTrue("Poprzednia rozmowa: dziś o 17:05, 2 wypowiedzi, pojęcia: lampa, salonie, stoi" in r.context(), r.context())
        r.turn("A teraz?")
        assertFalse("Poprzednia rozmowa" in r.context())
        assertEquals(listOf(2, 2), r.chat.episodes(10).map { it.turns })
        r.turn("zapomnij wszystko")
        r.turn("tak")
        assertTrue(r.chat.episodes(10).isEmpty()) // "zapomnij wszystko" usuwa też rozmowy, łącznie z bieżącą
    }

    @Test
    fun `previous conversation concepts follow the memory switch`() = runTest {
        val r = rig(listOf("Dobrze."), useMemory = false)
        r.turn("zapamiętaj, że lampa stoi w salonie")
        r.clock.advance(3600.0)
        r.turn("Co słychać?")
        assertTrue("Poprzednia rozmowa: dziś o 17:05, 1 wypowiedź" in r.context())
        assertFalse("lampa" in r.context())
    }

    @Test
    fun `the history tool finds conversations by topic`() = runTest {
        val r = rig(listOf(toolCall("iris_history", "query" to "basen"), "Wczoraj."), tools = true)
        r.turn("zapamiętaj, że w piątki chodzę na basen")
        r.clock.advance(86400.0)
        r.turn("Kiedy mówiłem o basenie?")
        assertEquals("wczoraj o 17:05, 1 wypowiedź, pojęcia: basen, chodzę, piątki", r.toolResult(1).content)
    }

    // ---- raport stanu ----

    @Test
    fun `the status tool reports app data and the context has a status line without it`() = runTest {
        val r = rig(listOf(toolCall("iris_status"), "Działam od chwili."), tools = true)
        r.turn("zapamiętaj, że lampa stoi w salonie")
        r.clock.advance(125.0)
        r.turn("Jak długo działasz?")
        assertEquals(
            listOf(
                "Aplikacja IRIS na telefonie, wersja 0.1.21.",
                "Czas działania: 2 min (uruchomienie aplikacji nr 3).",
                "Model językowy: Claude, model claude-opus-5-5, zdalny. Głos: dostępny.",
                "Pamięć: 3 pojęcia, 3 połączenia, zapomniane z czasem: 0.",
                "Rozmowy: 1 zapamiętana; bieżąca od 17:05, 2 wypowiedzi.",
                "Przypomnienia: brak.",
                "Powiadomienia: wyłączone.",
            ),
            r.toolResult(1).content.split("\n"),
        )
        assertFalse("IRIS:" in r.context(0))
        val plain = rig(listOf("Dobrze."))
        plain.turn("Kim jesteś?")
        assertTrue("IRIS: działa mniej niż minuta, uruchomienie nr 3, pamięta 0 pojęć i 1 rozmowę, przypomnienia: 0" in plain.context())
    }

    @Test
    fun `the phone prompt describes the new abilities without device state`() {
        for (phrase in listOf("iris_status", "iris_history", "iris_remind", "Nie twierdzisz, że coś czujesz", "Jesteś programem")) {
            assertTrue(phrase in SYSTEM_PROMPT, phrase)
        }
        assertNull(Regex("bateri|łącza|ciał|czujnik").find(SYSTEM_PROMPT))
    }

    @Test
    fun `the conversation host counts app starts`() = runTest {
        val journal = InMemoryJournalStore()
        journal.noteStart()
        val host = ConversationHost(InMemoryMemoryStore(), ManualClock(t0), FakeTransport(emptyList()), this, ZoneOffset.UTC, journal = journal)
        assertEquals("Nie masz przypomnień.", host.say("jakie mam przypomnienia").text)
        assertEquals(2, journal.noteStart() - 1)
    }
}
