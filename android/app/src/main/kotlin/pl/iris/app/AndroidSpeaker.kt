package pl.iris.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import pl.iris.core.Speaker

/** Synteza mowy z systemu (spec, sekcja 14): `TextToSpeech`, polski głos, jeśli system go ma. */
class AndroidSpeaker(context: Context) : Speaker {
    @Volatile
    private var ready = false

    // Wywołania zwrotne według identyfikatora wypowiedzi: zdania odpowiedzi czekają w kolejce TextToSpeech.
    private val callbacks = java.util.concurrent.ConcurrentHashMap<String, () -> Unit>()
    private val next = java.util.concurrent.atomic.AtomicLong()

    private val main = Handler(Looper.getMainLooper())

    // Wywołanie zwrotne idzie przez main.post, więc `tts` jest już przypisane, gdy init() się wykona.
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status -> main.post { init(status) } }

    override val available: Boolean get() = ready

    private fun init(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val result = tts.setLanguage(Locale.forLanguageTag("pl-PL"))
        ready = result == TextToSpeech.LANG_AVAILABLE || result == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
            result == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) = finish(utteranceId)

            @Deprecated("Zastąpione przez onError(String?, Int)")
            override fun onError(utteranceId: String?) = finish(utteranceId)

            override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId)

            override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(utteranceId)
        })
    }

    override fun speak(text: String, onDone: () -> Unit) {
        callbacks.clear() // przerwane wypowiedzi nie zgłaszają końca
        say(text, TextToSpeech.QUEUE_FLUSH, onDone)
    }

    override fun enqueue(text: String, onDone: () -> Unit) = say(text, TextToSpeech.QUEUE_ADD, onDone)

    override fun stop() {
        callbacks.clear()
        tts.stop()
    }

    private fun say(text: String, mode: Int, onDone: () -> Unit) {
        val id = "iris-${next.incrementAndGet()}"
        callbacks[id] = onDone
        val limited = text.take(TextToSpeech.getMaxSpeechInputLength())
        if (tts.speak(limited, mode, null, id) == TextToSpeech.ERROR) finish(id)
    }

    private fun finish(utteranceId: String?) {
        utteranceId?.let { callbacks.remove(it) }?.invoke()
    }
}
