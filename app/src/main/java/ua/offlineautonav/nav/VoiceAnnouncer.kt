package ua.offlineautonav.nav

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import ua.offlineautonav.core.BlackBoxLogger
import ua.offlineautonav.core.LogCat
import ua.offlineautonav.core.SettingsStore
import java.io.File
import java.util.Locale

/**
 * Голосові підказки українською: системний TTS (uk-UA), якщо голосу немає —
 * заздалегідь записані фрази з filesDir/voice/<ключ>.mp3|ogg|wav (tools/generate_voice.py),
 * інакше — звукові сигнали різних патернів. Миттєве вимкнення звуку (БЕЗ ЗВУКУ).
 */
class VoiceAnnouncer(private val context: Context, private val settings: SettingsStore, private val log: BlackBoxLogger) {
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile var ukrainianAvailable = false
        private set
    private val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var player: MediaPlayer? = null
    private val tone by lazy { runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90) }.getOrNull() }
    private val voiceDir: File get() = File(context.filesDir, "voice")
    private var focusRequest: AudioFocusRequest? = null

    fun init() {
        try {
            initTts()
        } catch (t: Throwable) {
            tts = null
            ttsReady = false
            log.w(LogCat.SYSTEM, "TTS не створено (немає рушія?): ${t.message}")
        }
    }

    private fun initTts() {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val t = tts ?: return@TextToSpeech
                val uk = Locale("uk", "UA")
                val r = try { t.setLanguage(uk) } catch (e: Throwable) { TextToSpeech.LANG_NOT_SUPPORTED }
                ukrainianAvailable = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
                runCatching { t.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                ) }
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) = abandonFocus()
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) = abandonFocus()
                })
                ttsReady = true
                log.i(LogCat.SYSTEM, if (ukrainianAvailable) "TTS: український голос доступний" else "TTS: українського голосу немає — використовую записи/сигнали")
            } else {
                log.w(LogCat.SYSTEM, "TTS недоступний")
            }
        }
    }

    private val enabled: Boolean get() = settings.value.voiceOn && !settings.value.muted

    /**
     * Озвучення фрази. [key] — ключ запису (radar, overspeed, reb, turn_left…), [text] — текст для TTS,
     * [urgent] — перервати поточну фразу.
     */
    fun say(key: String, text: String, urgent: Boolean = false) {
        if (!enabled) return
        val t = tts
        if (ttsReady && ukrainianAvailable && t != null) {
            requestFocus()
            val rc = try {
                t.speak(text, if (urgent) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "$key-${System.nanoTime()}")
            } catch (e: Throwable) {
                TextToSpeech.ERROR
            }
            if (rc != TextToSpeech.ERROR) return
            log.throttled("tts_speak", 60_000, "W", LogCat.SYSTEM, "TTS не озвучив фразу: перехід на записи/сигнали")
        }
        val file = listOf("mp3", "ogg", "wav").map { File(voiceDir, "$key.$it") }.firstOrNull { it.exists() }
        if (file != null) {
            playFile(file)
            return
        }
        beep(key)
    }

    private fun playFile(f: File) {
        try {
            player?.release()
            requestFocus()
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                )
                setDataSource(f.absolutePath)
                setOnCompletionListener { abandonFocus() }
                prepare()
                start()
            }
        } catch (t: Throwable) {
            beep("generic")
        }
    }

    private fun beep(key: String) {
        val g = tone ?: return
        when {
            key.startsWith("radar") -> g.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 600)
            key.startsWith("overspeed") -> g.startTone(ToneGenerator.TONE_CDMA_HIGH_L, 400)
            key.startsWith("reb") -> g.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 800)
            key.startsWith("turn") || key.startsWith("slight") || key.startsWith("uturn") -> g.startTone(ToneGenerator.TONE_PROP_BEEP2, 250)
            else -> g.startTone(ToneGenerator.TONE_PROP_ACK, 200)
        }
    }

    fun stopNow() {
        runCatching { tts?.stop() }
        player?.let { runCatching { it.stop() } }
        abandonFocus()
    }

    private fun requestFocus() {
        if (Build.VERSION.SDK_INT >= 26) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                ).build()
            focusRequest = req
            runCatching { am?.requestAudioFocus(req) }
        }
    }

    private fun abandonFocus() {
        focusRequest?.let { r -> runCatching { am?.abandonAudioFocusRequest(r) } }
        focusRequest = null
    }

    fun shutdown() {
        runCatching { tts?.shutdown() }
        runCatching { player?.release() }
        runCatching { tone?.release() }
    }
}
