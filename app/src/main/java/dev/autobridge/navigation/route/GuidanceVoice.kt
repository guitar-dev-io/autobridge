package dev.autobridge.navigation.route

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import dev.autobridge.i18n.AppLocale
import dev.autobridge.logging.StructuredLog
import java.util.Locale

enum class VoiceLanguage(val tag: String?) { AUTO(null), THAI("th"), ENGLISH("en") }

/**
 * Speaks the guidance on the navigation stream, so Android Auto plays it at the car's own guidance
 * volume, and lets music dip under it only while it speaks. A voice stored on the phone is chosen
 * over an online one, and when the wanted language has none, English is spoken rather than nothing.
 * Main thread only.
 */
internal class GuidanceVoice(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val audio = app.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes).build()

    private var ready = false
    private var closed = false
    private var waiting: Said? = null
    private var speaking: Said? = null

    /** An online voice failed on this trip: only stored ones are used from here on. */
    private var storedOnly = false
    private val engine = TextToSpeech(app) { status -> main.post { opened(status) } }

    private data class Said(val key: String, val turn: RouteManeuver, val inMeters: Double?, val again: Boolean = false)

    private fun opened(status: Int) {
        if (closed) return
        if (status != TextToSpeech.SUCCESS) {
            StructuredLog.w(TAG, "no speech engine, status=$status")
            return
        }
        engine.setAudioAttributes(attributes)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) = Unit
            override fun onDone(id: String?) { main.post { ended(id) } }
            override fun onStop(id: String?, interrupted: Boolean) { main.post { ended(id) } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { main.post { failed(id) } }
            override fun onError(id: String?, code: Int) { main.post { failed(id) } }
        })
        ready = true
        waiting?.let(::say)
        waiting = null
    }

    /** Announces [turn], [inMeters] ahead or now when null. */
    fun announce(key: String, turn: RouteManeuver, inMeters: Double?) = say(Said(key, turn, inMeters))

    private fun say(said: Said) {
        if (!ready) {
            waiting = said
            return
        }
        // Never over a call, whether it is ringing or being talked on.
        if (audio?.mode in CALL_MODES) return
        val language = choose()
        val words = words(said, language)
        val extras = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, RouteSettings.current().voiceVolume / 100f) }
        // The turn being made is heard to the end; the one after it can wait those two seconds.
        val queue = if (speaking?.inMeters == null && speaking != null && said.inMeters != null) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
        speaking = said
        audio?.requestAudioFocus(focus)
        if (engine.speak(words, queue, extras, said.key) != TextToSpeech.SUCCESS) failed(said.key)
    }

    private fun words(said: Said, language: String): String {
        val texts = NativeTexts(app, Locale.forLanguageTag(language))
        val turn = said.turn.copy(street = SpeechPlan.street(said.turn.street, language),
            exitSign = SpeechPlan.sign(said.turn.exitSign, language))
        return texts.spoken(turn, said.inMeters?.let(NavigationSession::rounded))
    }

    /** Picks the voice and returns the language the words must be in. */
    private fun choose(): String {
        val chosen = RouteSettings.current().voiceLanguage.tag
            ?: AppLocale.rebase(app).resources.configuration.locales[0].language.takeIf { it == "th" } ?: "en"
        val voices = runCatching { engine.voices }.getOrNull().orEmpty()
        val voice = pick(voices, chosen, storedOnly) ?: pick(voices, "en", storedOnly)
        if (voice != null && engine.setVoice(voice) == TextToSpeech.SUCCESS) return voice.locale.language
        // An engine that lists no voices may still take a language.
        if (engine.setLanguage(Locale.forLanguageTag(chosen)) >= TextToSpeech.LANG_AVAILABLE) return chosen
        engine.setLanguage(Locale.ENGLISH)
        return "en"
    }

    private fun failed(id: String?) {
        val said = speaking?.takeIf { it.key == id }
        ended(id)
        if (said == null || said.again || closed) return
        StructuredLog.w(TAG, "speech failed, trying a stored voice")
        storedOnly = true
        say(said.copy(again = true))
    }

    private fun ended(id: String?) {
        // A prompt cut short by the next one must not take the focus away from it.
        if (speaking?.key != id) return
        speaking = null
        audio?.abandonAudioFocusRequest(focus)
    }

    fun close() {
        closed = true
        waiting = null
        speaking = null
        runCatching { engine.stop() }
        runCatching { engine.shutdown() }
        audio?.abandonAudioFocusRequest(focus)
    }

    internal companion object {
        private const val TAG = "GuidanceVoice"
        private val CALL_MODES = setOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)

        /** The best installed voice for [language]: stored on the phone first, then by quality. */
        fun pick(voices: Collection<Voice>, language: String, storedOnly: Boolean): Voice? = voices
            .filter { it.locale.language == language && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty() }
            .filter { !storedOnly || !it.isNetworkConnectionRequired }
            .sortedWith(compareBy<Voice> { it.isNetworkConnectionRequired }.thenByDescending { it.quality }.thenBy { it.name })
            .firstOrNull()
    }
}
