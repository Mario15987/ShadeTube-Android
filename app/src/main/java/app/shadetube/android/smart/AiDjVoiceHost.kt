package app.shadetube.android.smart

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import app.shadetube.android.playback.PlaybackServiceBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

data class DjVoiceOption(
    val name: String,
    val label: String,
    val localeTag: String,
)

/**
 * Spotify-DJ-style Android TTS host with smooth music ducking via [PlaybackServiceBridge].
 * Lazily initializes system TextToSpeech, routes speech via USAGE_MEDIA / CONTENT_TYPE_SPEECH
 * so it plays cleanly over Bluetooth/USB DAC/speakers, and guarantees volume restoration.
 */
class AiDjVoiceHost(
    private val context: Context,
    private val serviceBridge: PlaybackServiceBridge,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val utteranceSeq = AtomicLong(0L)

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var initializing: Boolean = false

    private var pendingSpeak: PendingSpeak? = null
    private var safetyRestoreJob: Job? = null

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _availableVoices = MutableStateFlow<List<DjVoiceOption>>(emptyList())
    val availableVoices: StateFlow<List<DjVoiceOption>> = _availableVoices.asStateFlow()

    private data class PendingSpeak(
        val text: String,
        val isRussian: Boolean,
        val preferredVoiceName: String,
        val speechRate: Float,
    )

    fun warmUp() {
        ensureInitialized()
    }

    fun speak(
        text: String,
        isRussian: Boolean,
        preferredVoiceName: String = "",
        speechRate: Float = 1.05f,
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (!initialized) {
            pendingSpeak = PendingSpeak(clean, isRussian, preferredVoiceName, speechRate)
            ensureInitialized()
            return
        }
        speakNow(clean, isRussian, preferredVoiceName, speechRate)
    }

    fun stop() {
        pendingSpeak = null
        safetyRestoreJob?.cancel()
        safetyRestoreJob = null
        runCatching { tts?.stop() }
        if (_isSpeaking.value) {
            _isSpeaking.value = false
        }
        serviceBridge.setDuckVolume(1.0f)
    }

    fun shutdown() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        initialized = false
        initializing = false
    }

    private fun ensureInitialized() {
        if (initialized || initializing) return
        initializing = true
        runCatching {
            val engine = TextToSpeech(context.applicationContext) { status ->
                initializing = false
                if (status == TextToSpeech.SUCCESS) {
                    initialized = true
                    configureAudioAttributes()
                    attachListener()
                    refreshVoices()
                    val pending = pendingSpeak
                    pendingSpeak = null
                    if (pending != null) {
                        scope.launch {
                            speakNow(pending.text, pending.isRussian, pending.preferredVoiceName, pending.speechRate)
                        }
                    }
                } else {
                    initialized = false
                    pendingSpeak = null
                }
            }
            tts = engine
        }.onFailure {
            initializing = false
            initialized = false
            pendingSpeak = null
        }
    }

    private fun configureAudioAttributes() {
        val engine = tts ?: return
        runCatching {
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
        }
    }

    private fun attachListener() {
        val engine = tts ?: return
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                scope.launch {
                    _isSpeaking.value = true
                    serviceBridge.setDuckVolume(DUCK_VOLUME)
                }
            }

            override fun onDone(utteranceId: String?) {
                scope.launch { finishSpeaking() }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                scope.launch { finishSpeaking() }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                scope.launch { finishSpeaking() }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                scope.launch { finishSpeaking() }
            }
        })
    }

    private fun finishSpeaking() {
        safetyRestoreJob?.cancel()
        safetyRestoreJob = null
        _isSpeaking.value = false
        serviceBridge.setDuckVolume(1.0f)
    }

    private fun speakNow(
        text: String,
        isRussian: Boolean,
        preferredVoiceName: String,
        speechRate: Float,
    ) {
        val engine = tts ?: return
        runCatching {
            val targetLocale = if (isRussian) Locale.forLanguageTag("ru-RU") else Locale.US
            val selectedVoice = if (preferredVoiceName.isNotBlank()) {
                engine.voices?.firstOrNull { it.name == preferredVoiceName }
            } else {
                engine.voices
                    ?.filter { it.locale?.language.equals(targetLocale.language, ignoreCase = true) && !it.isNetworkConnectionRequired }
                    ?.maxByOrNull { it.quality }
            }
            if (selectedVoice != null) {
                engine.voice = selectedVoice
            } else {
                engine.language = targetLocale
            }
            engine.setSpeechRate(speechRate.coerceIn(0.75f, 1.5f))
            engine.setPitch(1.0f)

            val uttId = "shadetube_dj_${utteranceSeq.incrementAndGet()}"
            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            _isSpeaking.value = true
            serviceBridge.setDuckVolume(DUCK_VOLUME)
            safetyRestoreJob?.cancel()
            safetyRestoreJob = scope.launch {
                delay(MAX_SPEECH_DUCK_MS)
                finishSpeaking()
            }
            val code = engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, uttId)
            if (code != TextToSpeech.SUCCESS) {
                finishSpeaking()
            }
        }.onFailure {
            finishSpeaking()
        }
    }

    fun refreshVoices() {
        val engine = tts ?: return
        runCatching {
            val all = engine.voices.orEmpty()
                .filter { v ->
                    val lang = v.locale?.language?.lowercase(Locale.ROOT).orEmpty()
                    lang in setOf("ru", "en", "uk", "de", "es", "fr", "tr", "pt", "ja", "ko")
                }
                .sortedWith(
                    compareByDescending<android.speech.tts.Voice> {
                        it.locale?.language.equals("ru", ignoreCase = true) || it.locale?.language.equals("en", ignoreCase = true)
                    }.thenByDescending { it.quality }.thenBy { it.name },
                )
                .take(24)
                .map { v ->
                    val tag = v.locale?.toLanguageTag().orEmpty()
                    val qual = if (v.quality >= 400) "HQ" else "Std"
                    val shortName = v.name.substringAfterLast('#').substringAfterLast('-').take(16)
                    DjVoiceOption(
                        name = v.name,
                        label = "${v.locale?.displayLanguage ?: tag} ($shortName • $qual)",
                        localeTag = tag,
                    )
                }
            _availableVoices.value = all
        }
    }

    companion object {
        private const val DUCK_VOLUME = 0.20f
        private const val MAX_SPEECH_DUCK_MS = 20_000L
    }
}
