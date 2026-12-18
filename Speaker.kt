package de.kickrvoice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** Sprachrückmeldung. [onSpeaking] meldet, ob gerade gesprochen wird (inkl. kurzer Nachlaufzeit). */
class Speaker(context: Context, private val onSpeaking: (Boolean) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false

    init {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.GERMAN
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) { onSpeaking(true) }
                    override fun onDone(utteranceId: String?) {
                        main.postDelayed({ onSpeaking(false) }, 600)
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { onSpeaking(false) }
                })
                ready = true
            }
        }
    }

    fun speak(text: String) {
        if (!ready) return
        onSpeaking(true)
        val r = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "u${System.nanoTime()}")
        if (r != TextToSpeech.SUCCESS) onSpeaking(false)
    }

    fun shutdown() {
        tts?.shutdown()
    }
}
