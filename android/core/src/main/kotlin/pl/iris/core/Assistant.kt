package pl.iris.core

import java.time.LocalDateTime
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class Answer(val text: String, val truncated: Boolean, val model: String, val usage: Usage, val toolRounds: Int = 0)

// Tryb myślenia na żądanie (spec, sekcja 12): wypowiedź zaczyna się od jednej z fraz. `\b` Pythona to brak znaku słowa po frazie.
private val THINK = Regex(
    "(?iu)^$PY_WS_CLASS*(?:iris[$PY_WS_INNER,:]+)?" +
        "(?:zastanów$PY_WS_CLASS+się|pomyśl$PY_WS_CLASS+dobrze|pomyśl$PY_WS_CLASS+dokładnie|przemyśl|rozważ)(?![\\p{L}\\p{N}_])",
)

/** Skróty, po których kropka nie kończy zdania (jak `_ABBREVIATIONS` w host/brain/assistant.py). */
private val ABBREVIATIONS = setOf("np", "m.in", "itd", "itp", "tzw", "dr", "ok", "godz", "ul", "tj", "por", "wg", "nr", "zob", "ds")

/** Czy wypowiedź prosi o tryb myślenia ("zastanów się ...", "pomyśl dobrze ..."). */
fun wantsThinking(text: String): Boolean = THINK.containsMatchIn(text)

/**
 * Dzieli tekst przychodzący kawałkami na zdania (spec, sekcja 12, "Strumieniowanie"): zdanie kończy znak `.!?…` z odstępem
 * po nim albo koniec wiersza; kropka po skrócie albo po liczbie nie kończy zdania.
 */
class SentenceSplitter {
    private var buf = ""

    fun feed(piece: String): List<String> {
        buf += piece
        val out = mutableListOf<String>()
        var start = 0
        for (i in buf.indices) {
            val ch = buf[i]
            var end = -1
            if (ch == '\n') {
                end = i + 1
            } else if (ch in ".!?…" && i + 1 < buf.length && isPySpace(buf[i + 1].code)) {
                val words = buf.substring(start, i).split(PY_WS_REGEX).filter { it.isNotEmpty() }
                val word = pyLower(words.lastOrNull().orEmpty())
                if (!(ch == '.' && (word in ABBREVIATIONS || isAllDigits(word)))) end = i + 1
            }
            if (end >= 0) {
                val sentence = pyStrip(buf.substring(start, end))
                if (sentence.isNotEmpty()) out += sentence
                start = end
            }
        }
        buf = buf.substring(start)
        return out
    }

    fun flush(): List<String> {
        val rest = pyStrip(buf)
        buf = ""
        return if (rest.isEmpty()) emptyList() else listOf(rest)
    }
}

/**
 * Fasada rozmowy: historia, kontekst, polityka pamięci, narzędzia i wywołanie silnika
 * (port host/brain/assistant.py, spec sekcja 12).
 */
class Assistant(val engine: LlmEngine, private val cfg: LlmConfig) {
    private var history: List<Message> = emptyList()
    private val lock = Mutex()

    // Model, który odrzucił narzędzia, do końca sesji dostaje pamięć w bloku kontekstu.
    private var toolsOk = engine.supportsTools

    fun history(): List<Message> = history

    fun reset() {
        history = emptyList()
    }

    /**
     * Odpowiedź na wypowiedź. [tools] to narzędzia pamięci tej tury (bez nich model nie dostaje pamięci).
     * Rzuca [LlmException] (w tym [LlmUnavailable], [LlmRefusal]); historia zmienia się tylko po sukcesie i dostaje
     * tylko wypowiedź i końcową odpowiedź, bez wywołań i wyników narzędzi.
     *
     * [onSentence] dostaje odpowiedź zdanie po zdaniu (oczyszczone do mowy): w trakcie generowania, gdy silnik
     * strumieniuje (`LlmConfig.stream`), inaczej po całej odpowiedzi. Odpowiedź to wtedy wszystkie zdania, także te
     * z rund zakończonych wywołaniem narzędzia (spec, sekcja 12).
     */
    suspend fun ask(
        text: String,
        now: LocalDateTime? = null,
        tools: ToolBox? = null,
        onSentence: (suspend (String) -> Unit)? = null,
    ): Answer {
        val utterance = text.trim()
        require(utterance.isNotEmpty()) { "pusta wypowiedź" }
        val remote = engine.remote
        val thinking = engine.supportsThinking &&
            (cfg.thinking == ThinkingMode.ALWAYS || (cfg.thinking == ThinkingMode.ON_REQUEST && wantsThinking(utterance)))
        val stream = onSentence != null && cfg.stream && engine.supportsStream
        val spoken = mutableListOf<String>()
        val splitter = SentenceSplitter()
        suspend fun emit(sentences: List<String>) {
            for (sentence in sentences) {
                val cleaned = cleanForSpeech(sentence)
                if (cleaned.isNotEmpty() && onSentence != null) {
                    spoken += cleaned
                    onSentence(cleaned)
                }
            }
        }
        val onText: (suspend (String) -> Unit)? = if (stream) { piece -> emit(splitter.feed(piece)) } else null
        return lock.withLock {
            var specs = specs(tools, remote)
            var messages = history + Message(Role.USER, userTurn(utterance, now, tools, specs, remote))
            var rounds = 0
            var reply: LlmReply
            while (true) {
                val offer = if (rounds < cfg.maxToolRounds) specs else emptyList()
                // Po ostatniej rundzie definicje zostają (API wymaga ich przy blokach narzędzi w historii) z zakazem wywołań.
                val send = if (offer.isNotEmpty()) offer else if (rounds > 0) specs else emptyList()
                val next = try {
                    engine.complete(SYSTEM_PROMPT, messages, cfg.maxTokens, send, offer.isNotEmpty(), thinking, onText)
                } catch (_: LlmToolsUnsupported) {
                    null
                }
                if (next == null) {
                    // Model bez narzędzi: do końca sesji pamięć trafia do bloku kontekstu (spec, sekcja 12).
                    toolsOk = false
                    specs = emptyList()
                    messages = history + Message(Role.USER, userTurn(utterance, now, tools, specs, remote))
                    continue
                }
                reply = next
                if (stream) emit(splitter.flush()) // reszta rundy, także przed wywołaniem narzędzia
                if (reply.finish == Finish.TOOL_USE && reply.toolCalls.isNotEmpty() && offer.isNotEmpty() && tools != null) {
                    val names = offer.map { it.name }.toSet()
                    val results = reply.toolCalls.map { call -> run(tools, call, names) }
                    messages = messages + Message(Role.ASSISTANT, reply.text, toolCalls = reply.toolCalls, raw = reply.raw) +
                        Message(Role.USER, "", toolResults = results)
                    rounds++
                    continue
                }
                break
            }
            if (reply.finish == Finish.REFUSAL) throw LlmRefusal("silnik odmówił odpowiedzi")
            if (onSentence != null && !stream) emit(splitter.feed(reply.text) + splitter.flush())
            val answer = if (onSentence != null) spoken.joinToString(" ") else cleanForSpeech(reply.text)
            if (answer.isEmpty()) throw LlmException("silnik zwrócił pustą odpowiedź")
            remember(utterance, answer)
            Answer(answer, reply.finish == Finish.LENGTH, reply.model, reply.usage, rounds)
        }
    }

    private fun specs(tools: ToolBox?, remote: Boolean): List<ToolSpec> =
        if (tools == null || !cfg.tools || !toolsOk || cfg.maxToolRounds == 0) emptyList() else tools.specs(remote)

    /** Wypowiedź z blokiem kontekstu; pojęcia w bloku tylko wtedy, gdy model nie dostaje `iris_recall`. */
    private suspend fun userTurn(utterance: String, now: LocalDateTime?, tools: ToolBox?, specs: List<ToolSpec>, remote: Boolean): String {
        val memory = if (tools == null || specs.any { it.name == RECALL_TOOL.name }) emptyList() else tools.context(utterance, remote)
        val notes = tools?.notes(specs.map { it.name }, remote).orEmpty()
        return renderUserTurn(utterance, now, memory, notes)
    }

    /** Wywołanie narzędzia; nieoferowane narzędzie i wyjątek dają wynik z błędem, tura trwa dalej. */
    private suspend fun run(tools: ToolBox, call: ToolCall, offered: Set<String>): ToolResult {
        if (call.name !in offered) return ToolResult(call.id, call.name, "Nieznane narzędzie: ${call.name}.", isError = true)
        return try {
            tools.call(call)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            ToolResult(call.id, call.name, "Błąd narzędzia.", isError = true)
        }
    }

    // W historii tylko czysta wypowiedź: kontekst dotyczy jednej tury i szybko się starzeje.
    private fun remember(userText: String, answer: String) {
        val keep = cfg.historyTurns * 2
        history = if (keep == 0) emptyList() else (history + Message(Role.USER, userText) + Message(Role.ASSISTANT, answer)).takeLast(keep)
    }
}
