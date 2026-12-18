package pl.iris.core

import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * Wiedza IRIS o sobie: czas w przypomnieniach, rozmowy (epizody), teksty przypomnień i raport stanu
 * (docs/spec.md, sekcje 8, 9 i 14; ADR-0003). Port host/core/awareness.py; zgodność pilnuje VectorsTest.
 */

private val MONTHS = listOf(
    "stycznia", "lutego", "marca", "kwietnia", "maja", "czerwca",
    "lipca", "sierpnia", "września", "października", "listopada", "grudnia",
)

const val MIN_REMINDER_S = 10L
const val MAX_REMINDER_DAYS = 30L
const val MIN_REMINDER_CHARS = 2
const val MAX_REMINDER_CHARS = 200

// ---- liczby i godziny słowami ----

private val NUMBER_WORDS = mapOf(
    "jeden" to 1, "jedna" to 1, "jedną" to 1, "jednego" to 1, "dwa" to 2, "dwie" to 2, "trzy" to 3, "cztery" to 4,
    "pięć" to 5, "sześć" to 6, "siedem" to 7, "osiem" to 8, "dziewięć" to 9, "dziesięć" to 10, "piętnaście" to 15,
    "dwadzieścia" to 20, "trzydzieści" to 30, "czterdzieści" to 40, "czterdzieści pięć" to 45, "pięćdziesiąt" to 50,
)
private val HOUR_WORDS = mapOf(
    "pierwszej" to 1, "drugiej" to 2, "trzeciej" to 3, "czwartej" to 4, "piątej" to 5, "szóstej" to 6, "siódmej" to 7,
    "ósmej" to 8, "dziewiątej" to 9, "dziesiątej" to 10, "jedenastej" to 11, "dwunastej" to 12, "trzynastej" to 13,
    "czternastej" to 14, "piętnastej" to 15, "szesnastej" to 16, "siedemnastej" to 17, "osiemnastej" to 18,
    "dziewiętnastej" to 19, "dwudziestej" to 20, "dwudziestej pierwszej" to 21, "dwudziestej drugiej" to 22,
    "dwudziestej trzeciej" to 23,
)

/** Alternatywa regex, dłuższe frazy najpierw ("czterdzieści pięć" przed "czterdzieści"). */
private fun alternatives(words: Collection<String>): String =
    words.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }

// \s, \w, \d i \b jak w Pythonie dla tekstu Unicode, zapisane jawnymi klasami (PyText.kt). Flaga (?U) daje to samo
// w Javie, ale Android (ICU) jej nie zna i wyrażenie rzuca wyjątek; bez niej JVM rozumie \s, \w, \d i \b tylko w ASCII.
// Każde \b tutaj stoi przy literze, więc wystarcza jednostronny warunek: START przed słowem, END po słowie.
private const val WS = PY_WS_CLASS
private const val START = "(?<!$PY_WORD_CLASS)"
private const val END = "(?!$PY_WORD_CLASS)"
private val NUM = "(?:$PY_DIGIT{1,3}|${alternatives(NUMBER_WORDS.keys)})"
private const val UNIT = "(?<unit>sekund[ęy]?|minut[ęy]?|godzin[ęy]?|dni|dzień|tygodni[e]?|tydzień)"
private const val DAY = "(?:dziś|dzisiaj|jutro|pojutrze)"
private val HOUR = "(?:$PY_DIGIT{1,2}|${alternatives(HOUR_WORDS.keys)})"
private val MINUTE = "(?:$PY_DIGIT{2}|${alternatives(NUMBER_WORDS.keys)})"

private val RELATIVE = Regex(
    "${START}za$WS+(?:(?<half>pół$WS+godziny)|(?<quarter>kwadrans)|(?<oneandhalf>półtorej$WS+godziny)|" +
        "(?:(?<n>$NUM)$WS+)?$UNIT)$END",
    RegexOption.IGNORE_CASE,
)
private val ABSOLUTE = Regex(
    "(?:$START(?<day1>$DAY)$WS+)?${START}o$WS+(?:godzinie$WS+)?(?<h>$HOUR)$END" +
        "(?:(?:[:.]|$WS+)(?<m>$MINUTE)$END)?(?:$WS+(?<day2>$DAY)$END)?",
    RegexOption.IGNORE_CASE,
)
private val UNIT_SECONDS = listOf(
    "sekund" to 1L, "minut" to 60L, "godzin" to 3600L, "dni" to 86400L, "dzień" to 86400L, "tydzień" to 604800L,
    "tygodni" to 604800L,
)
private val SPACES = PY_WS_REGEX

private fun number(word: String): Int {
    val w = SPACES.replace(pyLower(word), " ")
    return if (isAllDigits(w)) w.toInt() else NUMBER_WORDS.getValue(w)
}

private fun hour(word: String): Int {
    val w = SPACES.replace(pyLower(word), " ")
    return if (isAllDigits(w)) w.toInt() else HOUR_WORDS.getValue(w)
}

/** Określenie czasu i jego zakres w tekście. */
data class When(val due: ZonedDateTime, val start: Int, val end: Int)

/**
 * Pierwsze określenie czasu w tekście ("za 10 minut", "jutro o 18:30"), liczone od [now] (czas lokalny).
 * Null, gdy tekst go nie zawiera albo godzina jest niepoprawna.
 */
fun findWhen(text: String, now: ZonedDateTime): When? {
    val found = listOfNotNull(RELATIVE.find(text)?.let { it to true }, ABSOLUTE.find(text)?.let { it to false })
        .sortedBy { it.first.range.first }
    for ((match, relative) in found) {
        val due = if (relative) relativeDue(match, now) else absoluteDue(match, now)
        if (due != null) return When(due, match.range.first, match.range.last + 1)
    }
    return null
}

private fun MatchResult.group(name: String): String? = groups[name]?.value

private fun relativeDue(m: MatchResult, now: ZonedDateTime): ZonedDateTime? {
    if (m.group("half") != null) return now.plusMinutes(30)
    if (m.group("quarter") != null) return now.plusMinutes(15)
    if (m.group("oneandhalf") != null) return now.plusMinutes(90)
    val unit = pyLower(m.group("unit") ?: return null)
    val base = UNIT_SECONDS.first { unit.startsWith(it.first) }.second
    val n = m.group("n")?.let(::number) ?: 1
    return now.plusSeconds(n * base)
}

private fun absoluteDue(m: MatchResult, now: ZonedDateTime): ZonedDateTime? {
    val h = hour(m.group("h") ?: return null)
    val minute = m.group("m")?.let(::number) ?: 0
    if (h !in 0..23 || minute !in 0..59) return null
    val day = pyLower(m.group("day1") ?: m.group("day2") ?: "")
    val offset = when (day) {
        "jutro" -> 1L
        "pojutrze" -> 2L
        else -> 0L
    }
    var due = now.withHour(h).withMinute(minute).withSecond(0).withNano(0).plusDays(offset)
    if (day.isEmpty() && !due.isAfter(now)) due = due.plusDays(1) // godzina bez dnia, która już minęła, to jutro
    return due
}

// ---- opisy dni i godzin ----

private fun local(dt: Instant, now: ZonedDateTime): ZonedDateTime = dt.atZone(now.zone)

/** "dziś", "wczoraj", "jutro", "3 dni temu" albo data, w strefie [now]. */
fun dayLabel(dt: Instant, now: ZonedDateTime): String {
    val d = local(dt, now).toLocalDate()
    val diff = ChronoUnit.DAYS.between(now.toLocalDate(), d)
    when (diff) {
        0L -> return "dziś"
        -1L -> return "wczoraj"
        -2L -> return "przedwczoraj"
        1L -> return "jutro"
        2L -> return "pojutrze"
    }
    if (diff in -6L..-1L) return "${-diff} dni temu"
    val label = "${d.dayOfMonth} ${MONTHS[d.monthValue - 1]}"
    return if (d.year == now.year) label else "$label ${d.year}"
}

/** "dziś o 18:30". */
fun atLabel(dt: Instant, now: ZonedDateTime): String = "${dayLabel(dt, now)} o ${clockLabel(dt, now)}"

fun clockLabel(dt: Instant, now: ZonedDateTime): String {
    val l = local(dt, now)
    return "${l.hour}:%02d".format(java.util.Locale.ROOT, l.minute)
}

/** "2 h 5 min", "3 d 4 h", "mniej niż minuta". */
fun durationLabel(seconds: Double): String {
    val s = seconds.toLong()
    if (s < 60) return "mniej niż minuta"
    val minutes = s / 60
    if (minutes < 60) return "$minutes min"
    val hours = minutes / 60
    if (hours < 24) return "$hours h ${minutes % 60} min"
    return "${hours / 24} d ${hours % 24} h"
}

// ---- polecenia przypomnień ----

private val PREFIX = Regex(
    "^$WS*(?:iris[$PY_WS_INNER,:]+)?przypomnij(?:$WS+mi|$WS+się)?$END[$PY_WS_INNER,]*",
    RegexOption.IGNORE_CASE,
)
private val CONJUNCTION = Regex("^(?:że|żeby|aby|abym|bym)$END[$PY_WS_INNER,]*", RegexOption.IGNORE_CASE)
private val LIST = Regex(
    "^(?:iris[$PY_WS_INNER,:]+)?(?:jakie$WS+mam$WS+przypomnienia|moje$WS+przypomnienia|pokaż$WS+przypomnienia|" +
        "lista$WS+przypomnień|czy$WS+mam$WS+(?:jakieś$WS+)?przypomnienia)[$PY_WS_INNER?.!]*$",
    RegexOption.IGNORE_CASE,
)
private val CANCEL = Regex(
    "^(?:iris[$PY_WS_INNER,:]+)?(?:usuń|anuluj|skasuj)$WS+(?:wszystkie$WS+|moje$WS+)?przypomnienia[$PY_WS_INNER.!]*$",
    RegexOption.IGNORE_CASE,
)

enum class ReminderKind { SET, LIST, CANCEL, BAD }

data class ReminderCommand(val kind: ReminderKind, val due: ZonedDateTime? = null, val text: String = "", val reason: String = "")

/**
 * Polecenie przypomnienia albo null (wypowiedź trafia dalej, np. do LLM). Bez określenia czasu "przypomnij mi"
 * jest zwykłym pytaniem ("przypomnij mi, jak się nazywa ...").
 */
fun parseReminder(text: String, now: ZonedDateTime): ReminderCommand? {
    val stripped = pyStrip(text)
    if (LIST.containsMatchIn(stripped)) return ReminderCommand(ReminderKind.LIST)
    if (CANCEL.containsMatchIn(stripped)) return ReminderCommand(ReminderKind.CANCEL)
    if (!PREFIX.containsMatchIn(stripped)) return null
    val found = findWhen(stripped, now) ?: return null
    var content = stripped.substring(0, found.start) + " " + stripped.substring(found.end)
    content = PREFIX.replaceFirst(content, "")
    content = stripChars(SPACES.replace(content, " "), " ,;:-")
    content = stripChars(CONJUNCTION.replaceFirst(content, ""), " ,;:-")
    content = pyStrip(rstripChars(content, ".!?…"))
    return reminderCommand(content, found.due, now)
}

/** Sprawdza treść i termin przypomnienia (spec, sekcja 9); także dla narzędzia `iris_remind`. */
fun reminderCommand(content: String, due: ZonedDateTime, now: ZonedDateTime): ReminderCommand {
    if (cpLength(content) !in MIN_REMINDER_CHARS..MAX_REMINDER_CHARS) {
        return ReminderCommand(ReminderKind.BAD, reason = "Powiedz, o czym przypomnieć, np.: przypomnij mi za 10 minut, że wyjąć pranie.")
    }
    val delta = Duration.between(now, due).toMillis() / 1000.0
    if (delta < MIN_REMINDER_S || delta > MAX_REMINDER_DAYS * 86400) {
        return ReminderCommand(ReminderKind.BAD, reason = "Mogę przypomnieć najwcześniej za 10 sekund i najpóźniej za 30 dni.")
    }
    return ReminderCommand(ReminderKind.SET, due, content)
}

fun reminderSetText(due: Instant, now: ZonedDateTime): String = "Dobrze, przypomnę ${atLabel(due, now)}."

fun reminderListText(dues: List<Instant>, now: ZonedDateTime): String {
    if (dues.isEmpty()) return "Nie masz przypomnień."
    val word = plural(dues.size, "przypomnienie", "przypomnienia", "przypomnień")
    return "Masz ${dues.size} $word: ${dues.joinToString(", ") { atLabel(it, now) }}."
}

fun reminderCancelText(count: Int): String = if (count > 0) "Usunięte przypomnienia: $count." else "Nie masz przypomnień."

private fun reminderSep(text: String): String = if (pyLower(text).startsWith("o ")) " " else ": "

/** Tekst dostarczanego przypomnienia: "Przypomnienie o ..." albo "Przypomnienie: ...". */
fun reminderSayText(text: String): String = "Przypomnienie${reminderSep(text)}$text."

fun reminderLateText(text: String, due: Instant, now: ZonedDateTime): String {
    val whenText = if (dayLabel(due, now) == "dziś") clockLabel(due, now) else atLabel(due, now)
    return "Zaległe przypomnienie z $whenText${reminderSep(text)}$text."
}

// ---- rozmowy (epizody) ----

/** Rozmowa: czas, liczba wypowiedzi i etykiety pojęć od najsilniejszych (bez tekstu wypowiedzi). */
data class Episode(val id: Long, val startedAt: Instant, val lastAt: Instant, val turns: Int, val labels: List<String> = emptyList())

/** Czy wypowiedź w chwili [now] przedłuża epizod [last] (spec, sekcja 9). */
fun continues(last: Episode?, now: Instant, gapS: Double): Boolean =
    last != null && Duration.between(last.lastAt, now).toMillis() / 1000.0 <= gapS

fun turnsText(n: Int): String = "$n ${plural(n, "wypowiedź", "wypowiedzi", "wypowiedzi")}"

const val MAX_EPISODE_LABELS = 6

/** "wczoraj o 18:20, 6 wypowiedzi, pojęcia: kawa, basen". */
fun describeEpisode(ep: Episode, now: ZonedDateTime, withConcepts: Boolean): String {
    var out = "${atLabel(ep.startedAt, now)}, ${turnsText(ep.turns)}"
    if (withConcepts && ep.labels.isNotEmpty()) out += ", pojęcia: " + ep.labels.take(MAX_EPISODE_LABELS).joinToString(", ")
    return out
}

fun historyText(episodes: List<Episode>, now: ZonedDateTime): String =
    if (episodes.isEmpty()) "Nie pamiętam takiej rozmowy." else episodes.joinToString("\n") { describeEpisode(it, now, withConcepts = true) }

fun conversationLine(current: Episode, now: ZonedDateTime): String =
    "Rozmowa: od ${clockLabel(current.startedAt, now)}, wypowiedź nr ${current.turns}"

fun previousLine(previous: Episode, now: ZonedDateTime, withConcepts: Boolean): String =
    "Poprzednia rozmowa: " + describeEpisode(previous, now, withConcepts)

// ---- raport stanu aplikacji ----

/** Dane raportu stanu na telefonie (narzędzie `iris_status`, spec, sekcja 14). */
data class PhoneStatus(
    val now: ZonedDateTime,
    val version: String,
    val uptimeS: Double,
    val starts: Int,
    /** np. "Claude, model claude-opus-5-5, zdalny" albo "brak". */
    val llm: String,
    val voice: Boolean,
    val concepts: Int,
    val links: Int,
    val forgotten: Int,
    val episodes: Int,
    val current: Episode?,
    val previous: Episode?,
    val reminders: List<Instant>,
    val notifications: Boolean,
)

/** Raport stanu dla modelu: jeden wiersz na temat, tylko dane aplikacji. */
fun phoneStatusText(s: PhoneStatus): String {
    val lines = mutableListOf(
        "Aplikacja IRIS na telefonie, wersja ${s.version}.",
        "Czas działania: ${durationLabel(s.uptimeS)} (uruchomienie aplikacji nr ${s.starts}).",
        "Model językowy: ${s.llm}. Głos: ${if (s.voice) "dostępny" else "niedostępny"}.",
        "Pamięć: ${s.concepts} ${plural(s.concepts, "pojęcie", "pojęcia", "pojęć")}, " +
            "${s.links} ${plural(s.links, "połączenie", "połączenia", "połączeń")}, zapomniane z czasem: ${s.forgotten}.",
    )
    var talk = "Rozmowy: ${s.episodes} ${plural(s.episodes, "zapamiętana", "zapamiętane", "zapamiętanych")}"
    s.current?.let { talk += "; bieżąca od ${clockLabel(it.startedAt, s.now)}, ${turnsText(it.turns)}" }
    s.previous?.let { talk += "; poprzednia ${atLabel(it.startedAt, s.now)}" }
    lines += "$talk."
    lines += if (s.reminders.isEmpty()) {
        "Przypomnienia: brak."
    } else {
        "Przypomnienia: ${s.reminders.size}, najbliższe ${atLabel(s.reminders.min(), s.now)}."
    }
    lines += "Powiadomienia: ${if (s.notifications) "włączone" else "wyłączone"}."
    return lines.joinToString("\n")
}

/** Skrót raportu do bloku kontekstu, gdy model nie dostaje narzędzi. */
fun phoneStatusLine(s: PhoneStatus): String =
    "IRIS: działa ${durationLabel(s.uptimeS)}, uruchomienie nr ${s.starts}, pamięta " +
        "${s.concepts} ${plural(s.concepts, "pojęcie", "pojęcia", "pojęć")} i " +
        "${s.episodes} ${plural(s.episodes, "rozmowę", "rozmowy", "rozmów")}, przypomnienia: ${s.reminders.size}"
