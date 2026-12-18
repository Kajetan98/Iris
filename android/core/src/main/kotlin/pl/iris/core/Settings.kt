package pl.iris.core

import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope

/**
 * Ustawienia aplikacji (docs/spec.md, sekcja 14). Pamięć w rozmowie i uczenie się z modelu są domyślnie
 * wyłączone: przy silniku Claude ich włączenie oznacza, że pojęcia i wypowiedzi trafiają do Anthropic.
 */
enum class EngineKind {
    CLAUDE,
    LOCAL,
    DEEPSEEK,
    KIMI,

    /** Inny dostawca z API zgodnym z OpenAI (adres w ustawieniach). */
    OPENAI,
    ;

    /** Silnik zgodny z OpenAI (ADR-0004): klucz, model i opcjonalny model do myślenia w [ProviderSettings]. */
    val openAi: Boolean get() = this == DEEPSEEK || this == KIMI || this == OPENAI

    /** Nazwa dostawcy w komunikatach i raporcie stanu. */
    val label: String
        get() = when (this) {
            CLAUDE -> "Claude"
            LOCAL -> "model na telefonie"
            DEEPSEEK -> "DeepSeek"
            KIMI -> "Kimi"
            OPENAI -> "zgodne z OpenAI"
        }
}

/** Ustawienia dostawcy zgodnego z OpenAI; klucz zapisany zaszyfrowany, osobno dla każdego dostawcy (spec, sekcja 14). */
data class ProviderSettings(
    val apiKey: String = "",
    /** Nazwa modelu, wymagana (np. z dokumentacji dostawcy). */
    val model: String = "",
    /** Model rozumujący dla trybu myślenia; puste: ten sam model. */
    val thinkingModel: String = "",
    /** Adres API, tylko dla [EngineKind.OPENAI] (`https://...`). */
    val baseUrl: String = "",
)

data class Settings(
    /** Claude API (zdalny) albo model na telefonie (lokalny, bez klucza i opłat). */
    val engine: EngineKind = EngineKind.CLAUDE,
    /** Nazwa pliku `.litertlm` skopiowanego do pamięci aplikacji; puste, gdy nie wybrano modelu. */
    val localModel: String = "",
    val apiKey: String = "",
    /** Identyfikator workspace (`wrkspc_...`); potrzebny tylko dla klucza niepowiązanego z workspace. */
    val workspaceId: String = "",
    val model: String = DEFAULT_CLAUDE_MODEL,
    /** Pamięć trafia do modelu (`send_memory = always`), inaczej `never`. */
    val useMemory: Boolean = false,
    /** Pojęcia z rozmów wyciąga model (`infer = always`), inaczej tylko heurystyka (`never`). */
    val learn: Boolean = false,
    val preferOffline: Boolean = false,
    /** Sprawdzanie aktualizacji aplikacji przy starcie (żądanie do GitHuba). */
    val checkUpdates: Boolean = true,
    /** Hasło wybudzające "Hej Iris" / "Irysku" przy otwartej aplikacji (wymaga modelu Vosk). */
    val wakeWord: Boolean = false,
    /** Nasłuch hasła także w tle i przy wyłączonym ekranie (usługa pierwszoplanowa ze stałym powiadomieniem). */
    val wakeBackground: Boolean = false,
    /** DeepSeek, Kimi i inny dostawca zgodny z OpenAI. */
    val providers: Map<EngineKind, ProviderSettings> = emptyMap(),
    /** Tryb myślenia przy każdym pytaniu (`thinking = always`), inaczej tylko na prośbę ("zastanów się ..."). */
    val thinkingAlways: Boolean = false,
    /** Klucz Brave Search API; pusty: wyszukiwanie wyłączone. */
    val braveKey: String = "",
) {
    val hasKey: Boolean get() = apiKey.isNotBlank()

    fun provider(kind: EngineKind): ProviderSettings = providers[kind] ?: ProviderSettings()

    /** Adres API wybranego dostawcy zgodnego z OpenAI; pusty, gdy brak albo nie zaczyna się od `https://`. */
    fun baseUrl(kind: EngineKind): String = when (kind) {
        EngineKind.DEEPSEEK -> OPENAI_BASE_URLS.getValue("deepseek")
        EngineKind.KIMI -> OPENAI_BASE_URLS.getValue("kimi")
        EngineKind.OPENAI -> provider(kind).baseUrl.trim().takeIf { it.startsWith("https://") && it.length > "https://".length }.orEmpty()
        else -> ""
    }

    /** Jest czym rozmawiać: klucz dla Claude, plik modelu dla silnika lokalnego, klucz, model i adres dla zgodnych z OpenAI. */
    val ready: Boolean
        get() = when (engine) {
            EngineKind.LOCAL -> localModel.isNotBlank()
            EngineKind.CLAUDE -> hasKey
            else -> provider(engine).let { it.apiKey.isNotBlank() && it.model.isNotBlank() } && baseUrl(engine).isNotEmpty()
        }
}

fun Settings.toCoreConfig(): CoreConfig = CoreConfig(
    memory = MemoryConfig(infer = if (learn) InferPolicy.ALWAYS else InferPolicy.NEVER),
    llm = LlmConfig(
        model = when {
            engine == EngineKind.LOCAL -> localModel.trim()
            engine.openAi -> provider(engine).model.trim()
            else -> model.trim().ifEmpty { DEFAULT_CLAUDE_MODEL }
        },
        sendMemory = if (useMemory) SendMemory.ALWAYS else SendMemory.NEVER,
        thinking = if (thinkingAlways) ThinkingMode.ALWAYS else ThinkingMode.ON_REQUEST,
        thinkingModel = if (engine.openAi) provider(engine).thinkingModel.trim() else "",
    ),
)

/** Przechowywanie ustawień (na telefonie: SharedPreferences, klucz API zaszyfrowany kluczem z Keystore). */
interface SettingsStore {
    fun load(): Settings

    fun save(settings: Settings)
}

/**
 * Rozmowa zależna od ustawień: po każdej zmianie buduje [Chat] od nowa (z nową konfiguracją i kluczem).
 * Bez klucza (albo bez wybranego modelu lokalnego) działają polecenia pamięci, a rozmowa kończy się [ChatDisabled].
 */
class ConversationHost(
    private val store: MemoryStore,
    private val clock: Clock,
    private val transport: HttpTransport,
    private val scope: CoroutineScope,
    private val zone: ZoneId = ZoneId.systemDefault(),
    initial: Settings = Settings(),
    private val local: LocalGenerator? = null,
    private val journal: JournalStore = InMemoryJournalStore(),
    private val scheduler: ReminderScheduler? = null,
    private val app: () -> AppInfo = { AppInfo() },
    /** GET z nagłówkami dla wyszukiwarki; bez niego wyszukiwanie jest wyłączone. */
    private val http: HttpGet? = null,
) : Conversation {
    // Uruchomienie aplikacji: proces tworzy jedną rozmowę na cały czas działania (raport stanu, spec, sekcja 14).
    private val startedMono = clock.monotonic()
    private val starts = try {
        journal.noteStart()
    } catch (_: Exception) {
        0
    }

    @Volatile
    private var chat: Chat = build(initial)

    fun update(settings: Settings) {
        chat = build(settings)
    }

    private fun build(settings: Settings): Chat {
        val config = settings.toCoreConfig()
        val kind = settings.engine
        val engine: LlmEngine? = when {
            !settings.ready -> null
            kind == EngineKind.LOCAL -> local?.let { LocalEngine(it, settings.localModel.trim()) }
            kind == EngineKind.CLAUDE -> ClaudeEngine({ settings.apiKey }, config.llm, transport, workspaceId = settings.workspaceId)
            else -> OpenAiEngine({ settings.provider(kind).apiKey }, config.llm, transport, settings.baseUrl(kind), kind.label)
        }
        val assistant = engine?.let { Assistant(it, config.llm) }
        val llm = when {
            engine == null -> "brak (polecenia pamięci i przypomnień działają bez modelu)"
            kind == EngineKind.LOCAL -> "model na telefonie ${settings.localModel.trim()}, lokalny"
            kind == EngineKind.OPENAI -> "API zgodne z OpenAI, model ${config.llm.model}, zdalny"
            else -> "${kind.label}, model ${config.llm.model}, zdalny"
        }
        // Wyszukiwanie tylko z kluczem Brave; model dostaje je jako narzędzie, więc silnik lokalny go nie używa.
        val search = if (settings.braveKey.isNotBlank() && http != null) BraveSearch({ settings.braveKey }, config.search, http) else null
        return Chat(config, clock, store, assistant, scope, zone, journal, scheduler, StatusContext(startedMono, starts, llm, app), search)
    }

    override suspend fun say(text: String): ChatReply = chat.say(text)

    override suspend fun say(text: String, onSentence: suspend (String) -> Unit): ChatReply = chat.say(text, onSentence)

    override suspend fun memory(): MemoryView = chat.memory()

    override suspend fun forget(key: String): Boolean = chat.forget(key)

    override suspend fun reminders(): List<Reminder> = chat.reminders()

    override suspend fun cancelReminder(id: Long): Boolean = chat.cancelReminder(id)

    override suspend fun episodes(limit: Int): List<Episode> = chat.episodes(limit)
}
