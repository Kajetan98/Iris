package pl.iris.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Sterowanie ekranem rozmowy (docs/spec.md, sekcja 14): stany, napisy, komunikaty. Mowa i synteza
 * są portami ([Recognizer], [Speaker]), które na telefonie implementuje Android; reszta działa na JVM.
 */

enum class Phase { IDLE, LISTENING, THINKING, SPEAKING }

enum class RecognizerError { NO_MATCH, NO_PERMISSION, UNAVAILABLE, NETWORK, BUSY, OTHER }

interface Recognizer {
    interface Listener {
        /** Poziom mikrofonu 0-1 podczas słuchania. */
        fun onLevel(level: Float)

        fun onResult(text: String)

        fun onError(error: RecognizerError)
    }

    fun start(listener: Listener, preferOffline: Boolean)

    /** Kończy nagrywanie; wynik przyjdzie przez [Listener.onResult]. */
    fun stop()

    /** Porzuca rozpoznawanie bez wyniku. */
    fun cancel()
}

interface Speaker {
    /** Czy system ma głos do czytania odpowiedzi po polsku. */
    val available: Boolean

    /** Czyta [text] od razu, przerywając wcześniejszą mowę; [onDone] wywołane po zakończeniu. */
    fun speak(text: String, onDone: () -> Unit)

    /**
     * Dodaje [text] do kolejki za zdaniami, które jeszcze są czytane (odpowiedź zdanie po zdaniu); [onDone] po jego
     * przeczytaniu. Po [stop] wywołania zwrotne z kolejki przepadają. Domyślnie jak [speak].
     */
    fun enqueue(text: String, onDone: () -> Unit) = speak(text, onDone)

    fun stop()
}

data class Turn(
    val id: Int,
    val heard: String? = null,
    val reply: String? = null,
    val note: String? = null,
    val warn: Boolean = false,
)

data class UiState(
    val phase: Phase = Phase.IDLE,
    val turns: List<Turn> = emptyList(),
    val notice: String? = null,
    /** Poziom dźwięku dla fali (0-1): mikrofon przy słuchaniu. */
    val level: Float = 0f,
    val ready: Boolean = false,
)

object Texts {
    const val STATE_IDLE = "Dotknij i mów"
    const val STATE_IDLE_NO_MODEL = "Wybierz model w ustawieniach"
    const val STATE_LISTENING = "Słucham"
    const val STATE_THINKING = "Przygotowuję odpowiedź"
    const val STATE_SPEAKING = "Mówię"

    const val NO_MODEL = "Wybierz model w ustawieniach (klucz API i model dostawcy albo plik modelu na telefonie), żeby rozmawiać. Polecenia pamięci działają bez modelu."
    const val NO_MATCH = "Nic nie rozpoznano. Mów bliżej mikrofonu."
    const val NO_PERMISSION = "Brak zgody na mikrofon. Zezwól na nią w ustawieniach systemu albo pisz."
    const val RECOGNIZER_UNAVAILABLE = "Ten telefon nie ma usługi rozpoznawania mowy. Możesz pisać."
    const val RECOGNIZER_NETWORK = "Rozpoznawanie mowy potrzebuje sieci albo pakietu offline. Spróbuj ponownie."
    const val RECOGNIZER_BUSY = "Rozpoznawanie mowy jest zajęte. Spróbuj za chwilę."
    const val RECOGNIZER_OTHER = "Rozpoznawanie mowy nie zadziałało. Spróbuj ponownie."
    const val REFUSED = "Model odmówił odpowiedzi."
    const val UNAVAILABLE = "Brak połączenia z modelem. Spróbuj ponownie."
    const val CONFIG = "Model odrzucił klucz API albo ustawienia. Sprawdź klucz i nazwę modelu; dla klucza Claude bez przypisanego workspace wpisz też jego ID."
    const val FAILED = "Nie udało się przygotować odpowiedzi."
    const val NO_VOICE = "System nie ma polskiego głosu, więc odpowiedzi są tylko w napisach."

    /** Opis pojęcia na liście pamięci: siła bieżąca w procentach, liczba użyć i główna domena. */
    fun conceptMeta(view: ConceptView): String =
        "siła ${Math.rint(view.effective * 100).toLong()}%, użyć ${view.concept.hits}, kontekst: ${view.domain}"

    fun state(phase: Phase, ready: Boolean): String = when (phase) {
        Phase.IDLE -> if (ready) STATE_IDLE else STATE_IDLE_NO_MODEL
        Phase.LISTENING -> STATE_LISTENING
        Phase.THINKING -> STATE_THINKING
        Phase.SPEAKING -> STATE_SPEAKING
    }

    fun recognizer(error: RecognizerError): String = when (error) {
        RecognizerError.NO_MATCH -> NO_MATCH
        RecognizerError.NO_PERMISSION -> NO_PERMISSION
        RecognizerError.UNAVAILABLE -> RECOGNIZER_UNAVAILABLE
        RecognizerError.NETWORK -> RECOGNIZER_NETWORK
        RecognizerError.BUSY -> RECOGNIZER_BUSY
        RecognizerError.OTHER -> RECOGNIZER_OTHER
    }

    /** Błąd konfiguracji z opisem od API (status i komunikat, bez klucza i bez treści rozmowy), żeby było widać przyczynę. */
    fun config(detail: String): String = if (detail.isBlank()) CONFIG else "$CONFIG\n$detail"

    fun chat(kind: ChatErrorKind): String = when (kind) {
        ChatErrorKind.REFUSED -> REFUSED
        ChatErrorKind.UNAVAILABLE -> UNAVAILABLE
        ChatErrorKind.CONFIG -> CONFIG
        ChatErrorKind.FAILED -> FAILED
    }
}

const val MAX_TURNS = 20

class IrisController(
    private val conversation: Conversation,
    private val recognizer: Recognizer,
    private val speaker: Speaker,
    private val scope: CoroutineScope,
    ready: Boolean = false,
    private var preferOffline: Boolean = false,
) {
    private val _state = MutableStateFlow(UiState(ready = ready))
    val state: StateFlow<UiState> = _state.asStateFlow()

    @Volatile
    private var counter = 0
    private var announced = 0
    private var job: Job? = null

    @Volatile
    private var muted = 0

    /** Dotknięcie przycisku: zaczyna słuchanie, kończy je albo przerywa mowę. */
    fun onTalk() {
        when (_state.value.phase) {
            Phase.IDLE -> startListening()
            Phase.LISTENING -> recognizer.stop()
            Phase.SPEAKING -> {
                muted = counter // dalsze zdania tej odpowiedzi trafią tylko do napisów
                speaker.stop()
                _state.update { it.copy(phase = Phase.IDLE) }
            }
            Phase.THINKING -> Unit
        }
    }

    /** Wypowiedź wpisana z klawiatury. */
    fun submit(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        when (_state.value.phase) {
            Phase.LISTENING -> recognizer.cancel()
            Phase.SPEAKING -> {
                muted = counter
                speaker.stop()
            }
            Phase.THINKING -> return
            Phase.IDLE -> Unit
        }
        handle(t)
    }

    /**
     * Przypomnienie przy otwartej aplikacji (spec, sekcja 14): napis w rozmowie i mowa, gdy aplikacja jest w spoczynku.
     * Ma własną numerację (ujemną), żeby nie przerwać kończenia trwającej tury.
     */
    fun announce(text: String) {
        val id = -(++announced)
        _state.update { it.copy(turns = (it.turns + Turn(id, reply = text)).takeLast(MAX_TURNS)) }
        if (_state.value.phase != Phase.IDLE || !speaker.available) return
        _state.update { it.copy(phase = Phase.SPEAKING) }
        speaker.speak(text) { _state.update { if (it.phase == Phase.SPEAKING) it.copy(phase = Phase.IDLE) else it } }
    }

    /** Użytkownik nie dał zgody na mikrofon. */
    fun onPermissionDenied() = _state.update { it.copy(phase = Phase.IDLE, notice = Texts.NO_PERMISSION) }

    fun clearNotice() = _state.update { it.copy(notice = null) }

    fun configure(ready: Boolean, preferOffline: Boolean) {
        this.preferOffline = preferOffline
        _state.update { it.copy(ready = ready) }
    }

    fun shutdown() {
        recognizer.cancel()
        speaker.stop()
        job?.cancel()
    }

    private fun startListening() {
        _state.update { it.copy(phase = Phase.LISTENING, notice = null, level = 0f) }
        recognizer.start(
            object : Recognizer.Listener {
                override fun onLevel(level: Float) = _state.update {
                    if (it.phase == Phase.LISTENING) it.copy(level = level.coerceIn(0f, 1f)) else it
                }

                override fun onResult(text: String) {
                    if (_state.value.phase != Phase.LISTENING) return
                    val t = text.trim()
                    if (t.isEmpty()) onError(RecognizerError.NO_MATCH) else handle(t)
                }

                override fun onError(error: RecognizerError) {
                    if (_state.value.phase != Phase.LISTENING) return
                    _state.update { it.copy(phase = Phase.IDLE, level = 0f, notice = Texts.recognizer(error)) }
                }
            },
            preferOffline,
        )
    }

    private fun handle(text: String) {
        val id = ++counter
        _state.update {
            it.copy(phase = Phase.THINKING, level = 0f, notice = null, turns = (it.turns + Turn(id, heard = text)).takeLast(MAX_TURNS))
        }
        val reply = SpokenReply(id)
        job = scope.launch {
            try {
                val result = conversation.say(text) { sentence -> reply.add(sentence) }
                setTurn(id) { it.copy(reply = result.text, note = null) }
                if (!speaker.available && result.text.isNotBlank()) {
                    _state.update { if (it.notice == null) it.copy(notice = Texts.NO_VOICE) else it }
                }
                reply.finish()
            } catch (e: CancellationException) {
                throw e
            } catch (_: ChatDisabled) {
                failTurn(reply, Texts.NO_MODEL, warn = false)
            } catch (e: ChatError) {
                val note = if (e.kind == ChatErrorKind.CONFIG) Texts.config(e.message.orEmpty()) else Texts.chat(e.kind)
                failTurn(reply, note, warn = true)
            } catch (_: Exception) {
                failTurn(reply, Texts.FAILED, warn = true) // np. baza pamięci; treść wyjątku może zawierać dane
            }
        }
    }

    /**
     * Odpowiedź tury podawana zdanie po zdaniu (spec, sekcja 14): napis rośnie z każdym zdaniem, zdania idą do kolejki
     * syntezy. Gdy kolejka się opróżni przed końcem tury (np. runda narzędzi), stan wraca do "Przygotowuję odpowiedź".
     */
    private inner class SpokenReply(val id: Int) {
        private var caption = ""
        private var pending = 0
        private var done = false

        fun add(sentence: String) {
            caption = if (caption.isEmpty()) sentence else "$caption $sentence"
            val text = caption
            setTurn(id) { it.copy(reply = text) }
            if (!speaker.available || id != counter || muted == id) return
            synchronized(this) { pending++ }
            _state.update { if (it.phase == Phase.THINKING) it.copy(phase = Phase.SPEAKING) else it }
            speaker.enqueue(sentence, ::spoken)
        }

        private fun spoken() {
            val (rest, finished) = synchronized(this) { --pending to done }
            if (rest > 0 || counter != id) return
            _state.update {
                when {
                    it.phase != Phase.SPEAKING -> it
                    finished -> it.copy(phase = Phase.IDLE)
                    else -> it.copy(phase = Phase.THINKING)
                }
            }
        }

        /** Koniec tury: spoczynek od razu albo po przeczytaniu kolejki. */
        fun finish() {
            val rest = synchronized(this) {
                done = true
                pending
            }
            if (rest > 0 && muted != id) return
            _state.update { if (counter == id && (it.phase == Phase.THINKING || it.phase == Phase.SPEAKING)) it.copy(phase = Phase.IDLE) else it }
        }
    }

    private fun failTurn(reply: SpokenReply, note: String, warn: Boolean) {
        setTurn(reply.id) { it.copy(note = note, warn = warn) }
        reply.finish()
    }

    private fun setTurn(id: Int, change: (Turn) -> Turn) = _state.update { s ->
        s.copy(turns = s.turns.map { if (it.id == id) change(it) else it })
    }
}
