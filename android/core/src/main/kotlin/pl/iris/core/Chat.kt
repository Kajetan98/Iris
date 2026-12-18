package pl.iris.core

import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Rozmowa widziana z interfejsu: tura, stan pamięci, usuwanie pojęcia, przypomnienia i rozmowy. */
interface Conversation {
    suspend fun say(text: String): ChatReply

    /**
     * Tura z odpowiedzią podawaną fragmentami w kolejności mówienia (spec, sekcje 12 i 14): zaległe przypomnienia,
     * potem zdania modelu w trakcie generowania; odpowiedź bez modelu w całości. Domyślnie cała odpowiedź naraz.
     */
    suspend fun say(text: String, onSentence: suspend (String) -> Unit): ChatReply =
        say(text).also { if (it.text.isNotBlank()) onSentence(it.text) }

    suspend fun memory(): MemoryView

    suspend fun forget(key: String): Boolean

    /** Oczekujące przypomnienia rosnąco po terminie (ekran pamięci). */
    suspend fun reminders(): List<Reminder> = emptyList()

    suspend fun cancelReminder(id: Long): Boolean = false

    /** Ostatnie rozmowy od najnowszej (ekran pamięci). */
    suspend fun episodes(limit: Int): List<Episode> = emptyList()
}

/** Odpowiedź tury rozmowy. `model` jest null dla odpowiedzi programu bez LLM (polecenia pamięci). */
data class ChatReply(val text: String, val truncated: Boolean, val model: String?, val usage: Usage)

/** Rozmowa wymaga silnika LLM, a go nie ma (brak klucza albo modelu w ustawieniach). */
class ChatDisabled : Exception("model językowy jest wyłączony")

enum class ChatErrorKind { REFUSED, UNAVAILABLE, CONFIG, FAILED }

/** Błąd tury rozmowy. Historia i pamięć zostają bez zmian. */
class ChatError(val kind: ChatErrorKind, message: String) : Exception(message)

/**
 * Jedna tura rozmowy (kolejność jak w HostService.chat, spec sekcje 9 i 14): rozmowa (epizod), odpowiedź na pytanie
 * z "zapomnij wszystko", polecenia pamięci, polecenia przypomnień, reakcje, LLM z narzędziami, nauka z wypowiedzi
 * w tle (tura na nią nie czeka). Zaległe przypomnienia idą na początek odpowiedzi. Tury są obsługiwane po kolei.
 */
class Chat(
    private val config: CoreConfig,
    private val clock: Clock,
    store: MemoryStore,
    private val assistant: Assistant?,
    private val scope: CoroutineScope,
    private val zone: ZoneId = ZoneId.systemDefault(),
    journal: JournalStore = InMemoryJournalStore(),
    scheduler: ReminderScheduler? = null,
    status: StatusContext = StatusContext(),
    private val search: WebSearch? = null,
) : Conversation {
    private val memory = MemoryKeeper(config.memory, config.llm, clock, store)
    private val awareness = AwarenessKeeper(config, clock, zone, journal, store, memory, scheduler, status)
    private val lock = Mutex()
    private val background = mutableListOf<Job>()

    init {
        memory.onLearned = awareness::onLearned
        memory.onCleared = awareness::onCleared
    }

    override suspend fun say(text: String): ChatReply = turn(text, null)

    override suspend fun say(text: String, onSentence: suspend (String) -> Unit): ChatReply = turn(text, onSentence)

    private suspend fun turn(text: String, onSentence: (suspend (String) -> Unit)?): ChatReply {
        val utterance = pyStrip(text)
        require(utterance.isNotEmpty()) { "pusta wypowiedź" }
        val local = lock.withLock {
            awareness.noteTurn()
            memory.maybePrune() // przy pierwszej turze i co memory.pruneEveryS
            val local = memory.answer(utterance) ?: memory.command(utterance, withFeedback = false)
                ?: awareness.command(utterance) ?: memory.feedback(utterance)
            local?.let { ChatReply(withLate(it), false, null, Usage(0, 0)) }
        }
        if (local != null) {
            onSentence?.invoke(local.text)
            return local
        }
        val engine = assistant ?: throw ChatDisabled() // przed zaległymi przypomnieniami: zostają na później
        val reply = lock.withLock {
            val tools = awareness.tools(if (memory.enabled) memory.tools() else null, search)
            // Przy odpowiedzi zdanie po zdaniu zaległe przypomnienia idą pierwsze (spec, sekcja 8).
            val late = if (onSentence != null) awareness.latePrefix() else ""
            if (late.isNotEmpty()) onSentence?.invoke(late)
            val answer = try {
                engine.ask(utterance, LocalDateTime.ofInstant(clock.now(), zone), tools, onSentence)
            } catch (e: LlmRefusal) {
                throw ChatError(ChatErrorKind.REFUSED, e.message.orEmpty())
            } catch (e: LlmUnavailable) {
                throw ChatError(ChatErrorKind.UNAVAILABLE, e.message.orEmpty())
            } catch (e: LlmConfigError) {
                throw ChatError(ChatErrorKind.CONFIG, e.message.orEmpty())
            } catch (e: LlmException) {
                throw ChatError(ChatErrorKind.FAILED, e.message.orEmpty())
            }
            // Pochwała lub krytyka dotyczy pojęć przypomnianych do tej odpowiedzi (spec, sekcja 9).
            memory.noteRecalled(tools.recalled)
            val full = if (onSentence == null) withLate(answer.text) else if (late.isEmpty()) answer.text else "$late ${answer.text}"
            ChatReply(full, answer.truncated, answer.model, answer.usage)
        }
        if (memory.learnable(utterance)) {
            val job = scope.launch { learnFrom(engine.engine, utterance) }
            synchronized(background) { background += job }
        }
        return reply
    }

    /** Usunięcie pojęcia z ekranu pamięci. */
    override suspend fun forget(key: String): Boolean = lock.withLock { memory.forget(listOf(key)).isNotEmpty() }

    /** Stan pamięci dla ekranu "Pamięć IRIS" i eksportu. */
    override suspend fun memory(): MemoryView = lock.withLock { memory.view() }

    override suspend fun reminders(): List<Reminder> = lock.withLock { awareness.pending() }

    override suspend fun cancelReminder(id: Long): Boolean = lock.withLock { awareness.cancel(id) }

    override suspend fun episodes(limit: Int): List<Episode> = lock.withLock { awareness.episodes(limit) }

    /** Zaległe przypomnienia na początku odpowiedzi (spec, sekcja 8). */
    private fun withLate(text: String): String {
        val late = awareness.latePrefix()
        return if (late.isEmpty()) text else "$late $text"
    }

    /** Czeka na naukę z rozmowy liczoną w tle (testy, zamykanie aplikacji). */
    suspend fun idle() {
        val jobs = synchronized(background) { background.toList().also { background.clear() } }
        jobs.joinAll()
    }

    private suspend fun learnFrom(engine: LlmEngine, utterance: String) {
        val ext = memory.extract(engine, utterance) // zapytanie poza blokadą: tura się nie wstrzymuje
        lock.withLock { memory.learnConversation(ext) }
    }
}
