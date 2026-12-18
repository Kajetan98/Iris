package pl.iris.core

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/** Informacje o aplikacji do raportu stanu, czytane przy każdym raporcie (głos i powiadomienia mogą się zmienić). */
data class AppInfo(val version: String = "?", val voice: Boolean = false, val notifications: Boolean = false)

/** Stałe procesu aplikacji do raportu stanu (spec, sekcja 14). */
data class StatusContext(
    val startedMono: Double = 0.0,
    val starts: Int = 1,
    /** np. "Claude, model claude-opus-5-5, zdalny"; "brak", gdy nie ma modelu. */
    val llm: String = "brak",
    val app: () -> AppInfo = { AppInfo() },
)

/**
 * Wiedza IRIS o sobie w aplikacji (docs/spec.md, sekcje 9 i 14; ADR-0003): rozmowy, przypomnienia, raport stanu
 * i wiersze bloku kontekstu. Port host/api/awareness.py bez zdarzeń i bez komunikatów o stanie urządzeń.
 * Wywołujący ([Chat]) dba o kolejność: metody nie są bezpieczne dla wielu wątków naraz.
 */
class AwarenessKeeper(
    private val config: CoreConfig,
    private val clock: Clock,
    private val zone: ZoneId,
    private val journal: JournalStore,
    private val store: MemoryStore,
    private val memory: MemoryKeeper,
    private val scheduler: ReminderScheduler?,
    private val status: StatusContext,
) {
    var current: EpisodeRow? = journal.episodes(1).firstOrNull()
        private set
    private var previous: EpisodeRow? = null
    private var reportPrevious = false

    fun now(): ZonedDateTime = clock.now().toMillisPrecision().atZone(zone)

    // ---- rozmowy (epizody) ----

    /** Wypowiedź użytkownika: przedłuża rozmowę albo zaczyna nową (spec, sekcja 9). */
    fun noteTurn() {
        val (episode, fresh) = journal.noteEpisodeTurn(now().toInstant(), config.memory.episodeGapS, config.memory.maxEpisodes)
        if (fresh) {
            previous = journal.episodes(2).getOrNull(1)
            reportPrevious = previous != null
        }
        current = episode
    }

    fun onLearned(keys: List<String>) {
        val episode = current ?: return
        if (keys.isNotEmpty()) journal.addEpisodeConcepts(episode.id, keys)
    }

    fun onCleared() {
        journal.clearEpisodes()
        current = null
        previous = null
        reportPrevious = false
    }

    /** Rozmowy od najnowszej z etykietami pojęć od najsilniejszych. */
    fun episodes(limit: Int, keys: Collection<String>? = null): List<Episode> = journal.episodes(limit, keys).map(::episode)

    private fun episode(row: EpisodeRow): Episode {
        val now = clock.now().toMillisPrecision()
        val concepts = store.concepts(row.keys).values
            .sortedWith(compareBy<Concept> { -conceptStrength(it, now, config.memory) }.thenBy { it.key })
        return Episode(row.id, row.startedAt, row.lastAt, row.turns, concepts.map { it.label })
    }

    fun history(query: String?): String {
        val keys = if (query.isNullOrBlank()) null else heuristic(query, config.memory).concepts.map { it.first }
        return historyText(episodes(MAX_HISTORY, keys), now())
    }

    /** Wiersze bloku kontekstu: bieżąca rozmowa, poprzednia (raz) i skrót stanu bez narzędzia stanu (spec, sekcja 14). */
    fun notes(offered: List<String>, remote: Boolean): List<String> {
        val now = now()
        val lines = mutableListOf<String>()
        current?.let { lines += conversationLine(episode(it), now) }
        val prev = previous
        if (reportPrevious && prev != null) {
            lines += previousLine(episode(prev), now, withConcepts = memory.allowedFor(remote))
            reportPrevious = false
        }
        if (STATUS_TOOL.name !in offered) lines += phoneStatusLine(status())
        return lines
    }

    // ---- przypomnienia ----

    /** Polecenie przypomnienia albo null (spec, sekcja 9, "Przypomnienia"). */
    fun command(text: String): String? {
        val now = now()
        val cmd = parseReminder(text, now) ?: return null
        return when (cmd.kind) {
            ReminderKind.LIST -> reminderListText(pending().map { it.dueAt }, now)
            ReminderKind.CANCEL -> reminderCancelText(cancelAll())
            ReminderKind.BAD -> cmd.reason
            ReminderKind.SET -> add(cmd.text, cmd.due!!.toInstant(), "command")
        }
    }

    fun add(text: String, due: Instant, by: String): String {
        if (pending().size >= config.reminders.maxReminders) return "Mam już za dużo przypomnień."
        val reminder = try {
            journal.addReminder(due, text, by, clock.now().toMillisPrecision())
        } catch (_: Exception) {
            return STORE_FAILED_TEXT // treść wyjątku może zawierać tekst przypomnienia
        }
        scheduler?.schedule(reminder)
        return reminderSetText(due, now())
    }

    /** Narzędzie `iris_remind`: (wynik, czy błąd). */
    fun remindTool(text: String?, whenText: String?): Pair<String, Boolean> {
        if (text == null || whenText == null || whenText.isBlank()) return "Argumenty text i when muszą być tekstem." to true
        val now = now()
        val found = findWhen(whenText, now)
            ?: return "Nie rozumiem czasu: ${cpTake(whenText, 60)}. Podaj np. 'za 10 minut' albo 'jutro o 9'." to true
        val cmd = reminderCommand(pyStrip(rstripChars(pyStrip(text), ".!?")), found.due, now)
        if (cmd.kind != ReminderKind.SET) return cmd.reason to true
        val reply = add(cmd.text, found.due.toInstant(), "tool")
        return reply.replace("Dobrze, przypomnę", "Przypomnę") to !reply.startsWith("Dobrze")
    }

    fun pending(): List<Reminder> = journal.reminders()

    fun cancel(id: Long): Boolean = journal.deleteReminder(id).also { if (it) scheduler?.cancel(id) }

    fun cancelAll(): Int {
        val ids = pending().map { it.id }
        val count = journal.clearReminders()
        ids.forEach { scheduler?.cancel(it) }
        return count
    }

    /**
     * Zaległe przypomnienia na początek odpowiedzi rozmowy (spec, sekcja 8); pusty tekst, gdy ich nie ma.
     * Starsze niż `keepDays` są usuwane bez odczytania.
     */
    fun latePrefix(): String {
        val now = now()
        val keepS = config.reminders.keepDays * 86400
        val parts = mutableListOf<String>()
        for (r in journal.reminders(dueBefore = now.toInstant())) {
            journal.deleteReminder(r.id) // tekst znika po dostarczeniu
            scheduler?.cancel(r.id)
            if (java.time.Duration.between(r.dueAt, now.toInstant()).seconds <= keepS) parts += reminderLateText(r.text, r.dueAt, now)
        }
        return parts.joinToString(" ")
    }

    // ---- raport stanu ----

    fun status(): PhoneStatus {
        val now = now()
        val latest = journal.episodes(2).map(::episode)
        var cur = latest.getOrNull(0)
        var prev = latest.getOrNull(1)
        if (cur != null && !continues(cur, now.toInstant(), config.memory.episodeGapS)) {
            prev = cur // ostatnia rozmowa już się skończyła
            cur = null
        }
        val app = status.app()
        return PhoneStatus(
            now = now,
            version = app.version,
            uptimeS = clock.monotonic() - status.startedMono,
            starts = status.starts,
            llm = status.llm,
            voice = app.voice,
            concepts = store.count(),
            links = store.allLinks().size,
            forgotten = store.forgotten(),
            episodes = journal.episodeCount(),
            current = cur,
            previous = prev,
            reminders = pending().map { it.dueAt },
            notifications = app.notifications,
        )
    }

    fun tools(memoryTools: TurnTools?, search: WebSearch? = null): TurnBox =
        TurnBox(this, memory, memoryTools, search, config.memory.sensitiveWords)

    companion object {
        const val MAX_HISTORY = 5
        const val MAX_HISTORY_QUERY = 200
    }
}

/** Narzędzia jednej tury: pamięć ([TurnTools]), stan, rozmowy, przypomnienia i wyszukiwanie ([ToolBox]). */
class TurnBox(
    private val awareness: AwarenessKeeper,
    private val memory: MemoryKeeper,
    private val memoryTools: TurnTools?,
    private val search: WebSearch? = null,
    private val sensitiveWords: List<String> = SENSITIVE_STEMS,
) : ToolBox {
    val recalled: List<String> get() = memoryTools?.recalled.orEmpty()

    override fun specs(remote: Boolean): List<ToolSpec> {
        val out = memoryTools?.specs(remote).orEmpty().toMutableList()
        if (memoryTools != null && memory.allowedFor(remote)) out += HISTORY_TOOL // zawiera pojęcia, jak iris_recall
        out += STATUS_TOOL
        out += REMIND_TOOL
        if (search != null) out += WEB_SEARCH_TOOL
        return out
    }

    override suspend fun call(call: ToolCall): ToolResult = when (call.name) {
        STATUS_TOOL.name -> ToolResult(call.id, call.name, phoneStatusText(awareness.status()))
        HISTORY_TOOL.name -> {
            val raw = call.arguments["query"]
            val query = call.arguments.stringArg("query")
            if (raw != null && (query == null || cpLength(query) > AwarenessKeeper.MAX_HISTORY_QUERY)) {
                ToolResult(call.id, call.name, "Argument query musi być tekstem (do 200 znaków).", isError = true)
            } else {
                ToolResult(call.id, call.name, awareness.history(query))
            }
        }
        REMIND_TOOL.name -> {
            val (text, error) = awareness.remindTool(call.arguments.stringArg("text"), call.arguments.stringArg("when"))
            ToolResult(call.id, call.name, text, isError = error)
        }
        WEB_SEARCH_TOOL.name -> {
            val (text, error) = webSearch(call.arguments.stringArg("query"))
            ToolResult(call.id, call.name, text, isError = error)
        }
        else -> memoryTools?.call(call) ?: ToolResult(call.id, call.name, "Nieznane narzędzie: ${call.name}.", isError = true)
    }

    /** Wyszukiwanie dla modelu (spec, sekcja 12): bez danych wrażliwych w zapytaniu; zapytanie i wyniki nie trafiają do logów. */
    private suspend fun webSearch(query: String?): Pair<String, Boolean> {
        val engine = search ?: return "Wyszukiwanie jest wyłączone." to true
        if (query == null || pyStrip(query).isEmpty() || cpLength(query) > MAX_SEARCH_QUERY) {
            return "Argument query musi być niepustym tekstem (do $MAX_SEARCH_QUERY znaków)." to true
        }
        if (isSensitiveText(query, sensitiveWords)) return SEARCH_SENSITIVE to true
        return try {
            formatResults(engine.search(pyStrip(query))) to false
        } catch (e: SearchException) {
            "Wyszukiwanie nie działa (${e.message})." to true
        }
    }

    override suspend fun context(text: String, remote: Boolean): List<String> = memoryTools?.context(text, remote).orEmpty()

    override fun notes(offered: List<String>, remote: Boolean): List<String> = awareness.notes(offered, remote)
}
