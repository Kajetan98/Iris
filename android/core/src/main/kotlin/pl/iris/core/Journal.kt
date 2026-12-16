package pl.iris.core

import java.time.Duration
import java.time.Instant

/** Rozmowa w bazie: czas, liczba wypowiedzi i klucze pojęć (spec, sekcja 9, "Rozmowy"). */
data class EpisodeRow(val id: Long, val startedAt: Instant, val lastAt: Instant, val turns: Int, val keys: List<String> = emptyList())

/** Przypomnienie (spec, sekcja 9, "Przypomnienia"). Tekst żyje tylko do dostarczenia. */
data class Reminder(val id: Long, val createdAt: Instant, val dueAt: Instant, val text: String, val by: String)

/**
 * Zapis rozmów, przypomnień i licznika uruchomień aplikacji (docs/spec.md, sekcje 9 i 14). Na telefonie
 * te same tabele SQLite co pamięć, w testach [InMemoryJournalStore]. Tekst przypomnień nie trafia do logów.
 */
interface JournalStore {
    /** Wypowiedź: przedłuża ostatnią rozmowę albo zaczyna nową; zwraca rozmowę i czy jest nowa. */
    fun noteEpisodeTurn(at: Instant, gapS: Double, keep: Int): Pair<EpisodeRow, Boolean>

    /** Pojęcia, które padły w rozmowie (klucze spoza grafu są pomijane). */
    fun addEpisodeConcepts(episodeId: Long, keys: Collection<String>)

    /** Rozmowy od najnowszej; z [keys] tylko te, w których padło któreś z pojęć. */
    fun episodes(limit: Int, keys: Collection<String>? = null): List<EpisodeRow>

    fun episodeCount(): Int

    fun clearEpisodes()

    fun addReminder(due: Instant, text: String, by: String, created: Instant): Reminder

    /** Przypomnienia rosnąco po terminie; z [dueBefore] tylko te, których termin minął. */
    fun reminders(dueBefore: Instant? = null): List<Reminder>

    fun reminder(id: Long): Reminder?

    fun deleteReminder(id: Long): Boolean

    fun clearReminders(): Int

    /** Licznik uruchomień aplikacji (raport stanu): zwiększa i zwraca nową wartość. */
    fun noteStart(): Int
}

/** Rozmowy i przypomnienia w pamięci procesu (testy). */
class InMemoryJournalStore : JournalStore {
    private val episodes = mutableListOf<EpisodeRow>()
    private val reminders = mutableListOf<Reminder>()
    private var nextEpisode = 1L
    private var nextReminder = 1L
    private var starts = 0

    @Synchronized
    override fun noteEpisodeTurn(at: Instant, gapS: Double, keep: Int): Pair<EpisodeRow, Boolean> {
        val last = episodes.lastOrNull()
        if (last != null && Duration.between(last.lastAt, at).toMillis() / 1000.0 <= gapS) {
            val updated = last.copy(lastAt = at, turns = last.turns + 1)
            episodes[episodes.size - 1] = updated
            return updated to false
        }
        val fresh = EpisodeRow(nextEpisode++, at, at, 1)
        episodes += fresh
        while (episodes.size > keep) episodes.removeAt(0)
        return fresh to true
    }

    @Synchronized
    override fun addEpisodeConcepts(episodeId: Long, keys: Collection<String>) {
        val i = episodes.indexOfFirst { it.id == episodeId }
        if (i >= 0) episodes[i] = episodes[i].copy(keys = (episodes[i].keys + keys).distinct())
    }

    @Synchronized
    override fun episodes(limit: Int, keys: Collection<String>?): List<EpisodeRow> {
        val all = episodes.asReversed().filter { keys == null || it.keys.any { k -> k in keys } }
        return all.take(limit)
    }

    @Synchronized
    override fun episodeCount(): Int = episodes.size

    @Synchronized
    override fun clearEpisodes() = episodes.clear()

    @Synchronized
    override fun addReminder(due: Instant, text: String, by: String, created: Instant): Reminder =
        Reminder(nextReminder++, created, due, text, by).also { reminders += it }

    @Synchronized
    override fun reminders(dueBefore: Instant?): List<Reminder> =
        reminders.filter { dueBefore == null || !it.dueAt.isAfter(dueBefore) }.sortedWith(compareBy<Reminder> { it.dueAt }.thenBy { it.id })

    @Synchronized
    override fun reminder(id: Long): Reminder? = reminders.firstOrNull { it.id == id }

    @Synchronized
    override fun deleteReminder(id: Long): Boolean = reminders.removeIf { it.id == id }

    @Synchronized
    override fun clearReminders(): Int = reminders.size.also { reminders.clear() }

    @Synchronized
    override fun noteStart(): Int = ++starts
}

/** Alarm systemu dla przypomnienia (na telefonie `AlarmManager`). */
interface ReminderScheduler {
    fun schedule(reminder: Reminder)

    fun cancel(id: Long)
}
