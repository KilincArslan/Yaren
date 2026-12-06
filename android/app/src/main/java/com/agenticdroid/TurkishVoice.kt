package com.agenticdroid

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

internal class TurkishVoice(context: Context, private val gateway: () -> ModelGateway?) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private val inputScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var micInput: LocalSpeechInput? = null
    private var useSystemMic = false
    private var engine: TextToSpeech? = null
    private var previousVoice: Voice? = null
    private val cloud = GatewayVoice(app, gateway)
    private var localReady by mutableStateOf(false)
    private var closed = false
    private var utterance = 0L
    private data class Speech(val id: String, val requestedAt: Long)
    private var activeSpeech: Speech? by mutableStateOf(null)
    val speaking: Boolean get() = activeSpeech != null
    val speechToken: String? get() = activeSpeech?.id
    val playbackActive = snapshotFlow { speaking }
    private val debug = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    var transcriptPreview by mutableStateOf("")
        private set
    var inputPhase by mutableStateOf(SpeechInputPhase.IDLE)
        private set
    private val inputLevelSamples = MutableSharedFlow<Float>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val inputLevels = inputLevelSamples.asSharedFlow()
    val listening: Boolean get() = inputPhase != SpeechInputPhase.IDLE
    val speechReady: Boolean get() = !closed && (gateway() != null || localReady)
    var waitingForSpeechEngine by mutableStateOf(gateway() == null)
        private set
    var lastPlaybackErrorCode: Int? = null
        private set

    init {
        val initializationStartedAt = SystemClock.elapsedRealtime()
        main.postDelayed({
            if (!closed && waitingForSpeechEngine) waitingForSpeechEngine = false
        }, 4_000L)
        engine = TextToSpeech(app) { status ->
            main.post {
                if (closed) return@post
                if (status == TextToSpeech.SUCCESS) {
                    engine?.setOnUtteranceProgressListener(speechProgress)
                    localReady = (engine?.setLanguage(turkishLocale) ?: TextToSpeech.LANG_NOT_SUPPORTED) >= 0
                }
                waitingForSpeechEngine = false
                if (debug) {
                    val elapsed = SystemClock.elapsedRealtime() - initializationStartedAt
                    traceSpeech("initialized ready=$speechReady init_ms=$elapsed")
                }
            }
        }
    }

    fun listen(confirmation: Boolean, onReady: () -> Unit, onTranscript: (String) -> Unit, onError: (String) -> Unit) {
        if (closed || listening) return
        transcriptPreview = ""
        val available = SpeechRecognizer.isOnDeviceRecognitionAvailable(app)
        if (!available) {
            onError(
                if (confirmation) confirmationRecognitionError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
                else "Bu cihazda çevrimdışı konuşma tanıma kullanılamıyor. Komutunuzu yazabilirsiniz."
            )
            return
        }

        stopSpeaking()
        val speech = try {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
        } catch (_: RuntimeException) {
            onError(
                if (confirmation) confirmationRecognitionError(SpeechRecognizer.ERROR_CLIENT)
                else "Konuşma tanıma açılamadı. Komutunuzu yazabilirsiniz."
            )
            return
        }
        val input = if (useSystemMic) null else runCatching { LocalSpeechInput() }.getOrNull()
        micInput = input
        recognizer = speech
        inputPhase = SpeechInputPhase.STARTING
        val listeningRequestedAt = SystemClock.elapsedRealtime()
        fun traceRecognition(stage: String) {
            if (debug && !confirmation && recognizer === speech) {
                val elapsed = SystemClock.elapsedRealtime() - listeningRequestedAt
                Log.d("AgenticDroid", "Speech input: $stage recognizer_elapsed_ms=$elapsed")
            }
        }
        val segments = mutableListOf<String>()
        var heardReady = false
        fun recognizedText(bundle: Bundle?): String? =
            bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

        fun commitTranscript(text: String?) {
            if (recognizer !== speech) return
            endListening()
            if (text.isNullOrBlank() || confirmation && (!heardReady ||
                    spokenConfirmation(text) == SpokenConfirmation.APPROVE &&
                    segments.any { spokenConfirmation(it) != SpokenConfirmation.APPROVE })) {
                onError(recognitionError(SpeechRecognizer.ERROR_NO_MATCH, confirmation))
            }
            else onTranscript(text)
        }
        speech.setRecognitionListener(object : RecognitionListener {
            private fun ready() {
                if (recognizer !== speech || inputPhase != SpeechInputPhase.STARTING) return
                heardReady = true
                inputPhase = SpeechInputPhase.LISTENING
                traceRecognition("ready")
                input?.start(inputScope, onLevel = { if (recognizer === speech) emitInputLevel(it) },
                    onEnd = { if (recognizer === speech) inputPhase = SpeechInputPhase.PROCESSING },
                    onError = {
                        if (recognizer === speech) {
                            useSystemMic = true
                            endListening()
                            onError(recognitionError(SpeechRecognizer.ERROR_AUDIO, confirmation))
                        }
                    })
                onReady()
            }

            override fun onResults(results: Bundle?) {
                if (recognizer !== speech) return
                traceRecognition("final")
                commitTranscript(recognizedText(results) ?: segments.joinToString(" "))
            }

            override fun onSegmentResults(segmentResults: Bundle) {
                if (recognizer !== speech || input == null) return
                recognizedText(segmentResults)?.let { segments.add(it) }
                if (!confirmation) transcriptPreview = segments.joinToString(" ").take(1000)
            }

            override fun onEndOfSegmentedSession() {
                if (input != null) commitTranscript(segments.joinToString(" "))
            }

            override fun onError(error: Int) {
                if (recognizer !== speech) return
                if (input != null && error in setOf(SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_AUDIO)) {
                    useSystemMic = true
                }
                endListening()
                onError(recognitionError(error, confirmation))
            }

            override fun onReadyForSpeech(params: Bundle?) = ready()
            override fun onBeginningOfSpeech() = ready()
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() {
                if (recognizer !== speech) return
                if (input == null) inputPhase = SpeechInputPhase.PROCESSING
                traceRecognition("end_of_speech")
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (!confirmation && recognizer === speech) {
                    transcriptPreview = (segments + listOfNotNull(recognizedText(partialResults))).joinToString(" ").take(1000)
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, turkishLocale.toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, !confirmation)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        try {
            traceRecognition("start")
            input?.attach(intent)
            speech.startListening(intent)
        } catch (_: RuntimeException) {
            endListening()
            onError(
                if (confirmation) confirmationRecognitionError(SpeechRecognizer.ERROR_CLIENT)
                else "Mikrofon açılamadı. Komutunuzu yazabilirsiniz."
            )
        }
    }

    fun finishListening() {
        val speech = recognizer ?: return
        if (inputPhase == SpeechInputPhase.PROCESSING) return
        inputPhase = SpeechInputPhase.PROCESSING
        micInput?.finish() ?: speech.stopListening()
    }

    private fun emitInputLevel(level: Float) {
        if (inputPhase != SpeechInputPhase.LISTENING) return
        inputLevelSamples.tryEmit(level)
    }

    fun cancelListening() {
        transcriptPreview = ""
        val speech = recognizer
        recognizer = null
        micInput?.close()
        micInput = null
        inputPhase = SpeechInputPhase.IDLE
        if (speech != null) {
            speech.cancel()
            speech.destroy()
        }
    }

    fun speak(text: String): Boolean = speak(text, localOnly = false)

    fun speak(text: String, localOnly: Boolean): Boolean {
        if (!speechReady || listening || closed || text.isBlank()) return false
        stopSpeaking()
        val id = "agent_${++utterance}"
        activeSpeech = Speech(id, SystemClock.elapsedRealtime())
        lastPlaybackErrorCode = null
        if (!localOnly) {
            previousVoice?.let { engine?.setVoice(it) }
            previousVoice = null
            cloud.speak(text, onLocal = { if (activeSpeech?.id == id) speakLocal(text, id) }) { ok ->
                if (activeSpeech?.id == id) {
                    if (ok) activeSpeech = null else finishFailedPlayback(id, TextToSpeech.ERROR)
                }
            }
            return true
        }
        val tts = engine
        val selected = try {
            tts?.voices?.firstOrNull { voice ->
                voice.locale.language == "tr" && !voice.isNetworkConnectionRequired &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in voice.features
            }
        } catch (_: Exception) { null }
        if (!localReady || tts == null || selected == null) {
            finishFailedPlayback(id, TextToSpeech.ERROR)
            return false
        }
        val before = runCatching { tts.voice }.getOrNull()
        val set = runCatching { tts.setVoice(selected) == TextToSpeech.SUCCESS && tts.voice == selected }.getOrDefault(false)
        if (!set) {
            finishFailedPlayback(id, TextToSpeech.ERROR)
            return false
        }
        previousVoice = previousVoice ?: before
        return speakLocal(text, id)
    }

    private fun speakLocal(text: String, id: String): Boolean {
        if (!localReady) {
            finishFailedPlayback(id, TextToSpeech.ERROR)
            return false
        }
        val queued = engine?.speak(text.take(TextToSpeech.getMaxSpeechInputLength()), TextToSpeech.QUEUE_FLUSH, null, id)
        if (queued != TextToSpeech.SUCCESS) {
            finishFailedPlayback(id, queued ?: TextToSpeech.ERROR)
            return false
        }
        traceSpeech("queued")
        return true
    }

    fun stopSpeaking() {
        if (activeSpeech != null) traceSpeech("stopped")
        activeSpeech = null
        cloud.stopOutput()
        engine?.stop()
    }

    private val speechProgress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String) {
            if (!debug) return
            val startedAt = SystemClock.elapsedRealtime()
            main.post {
                val speech = activeSpeech
                if (speech?.id == utteranceId) {
                    traceSpeech("started request_to_start_ms=${startedAt - speech.requestedAt}")
                }
            }
        }

        override fun onDone(utteranceId: String) {
            main.post {
                val speech = activeSpeech
                if (speech?.id == utteranceId) {
                    activeSpeech = null
                    traceSpeech("completed")
                }
            }
        }

        @Deprecated("Use the callback with an error code")
        override fun onError(utteranceId: String) = onError(utteranceId, TextToSpeech.ERROR)

        override fun onError(utteranceId: String, errorCode: Int) {
            main.post { finishFailedPlayback(utteranceId, errorCode) }
        }

        override fun onStop(utteranceId: String, interrupted: Boolean) {
            main.post {
                if (activeSpeech?.id == utteranceId) activeSpeech = null
            }
        }
    }

    private fun finishFailedPlayback(id: String, code: Int) {
        if (activeSpeech?.id != id) return
        activeSpeech = null
        lastPlaybackErrorCode = code
        traceSpeech("error=$code")
    }

    private fun traceSpeech(event: String) {
        if (debug) Log.d("AgenticDroid", "Speech output: $event")
    }

    fun close() {
        closed = true
        cancelListening()
        stopSpeaking()
        inputScope.cancel()
        cloud.close()
        engine?.shutdown()
        engine = null
        localReady = false
    }

    private fun endListening() {
        val speech = recognizer
        recognizer = null
        micInput?.close()
        micInput = null
        inputPhase = SpeechInputPhase.IDLE
        speech?.destroy()
    }

    private fun recognitionError(error: Int, confirmation: Boolean): String {
        if (confirmation) return confirmationRecognitionError(error)
        return when (error) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                "Sesli giriş için mikrofon izni gerekli. Yazılı giriş kullanabilirsiniz."
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                "Çevrimdışı Türkçe konuşma tanıma hazır değil. Telefonun konuşma ayarlarından Türkçe dil paketini kontrol edebilir veya komutunuzu yazabilirsiniz."
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                "Konuşma hizmetine bağlanılamadı. Yeniden deneyebilir veya yazabilirsiniz."
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_NO_MATCH ->
                "Konuşmayı anlayamadım. Yeniden deneyebilir veya yazabilirsiniz."
            else -> "Konuşma tanıma tamamlanamadı. Yeniden deneyebilir veya yazabilirsiniz."
        }
    }

    private fun confirmationRecognitionError(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Sesli yanıt için mikrofon izni gerekli. Ekrandaki onay düğmelerini kullanabilirsiniz."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            "Cihazda çevrimdışı Türkçe konuşma tanıma kullanılamıyor. Ekrandaki onay düğmelerini kullanabilirsiniz."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_NO_MATCH ->
            "Onay yanıtını anlayamadım. Yeniden deneyebilir veya ekrandaki düğmeleri kullanabilirsiniz."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_AUDIO ->
            "Cihaz mikrofonu açamadı. Yeniden deneyebilir veya ekrandaki düğmeleri kullanabilirsiniz."
        else -> "Cihazdaki konuşma tanıma tamamlanamadı. Ekrandaki onay düğmelerini kullanabilirsiniz."
    }
}

internal suspend fun Flow<Boolean>.awaitSpeechCompletion(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) {
    first { !it }
    true
} == true

internal fun callOwnsAudio(mode: Int): Boolean = when (mode) {
    AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION,
    AudioManager.MODE_CALL_SCREENING, AudioManager.MODE_CALL_REDIRECT, AudioManager.MODE_COMMUNICATION_REDIRECT -> true
    else -> false
}

internal enum class SpokenConfirmation { APPROVE, DECLINE, REVISE }

private val turkishLocale = Locale.forLanguageTag("tr-TR")

internal fun spokenConfirmation(transcript: String): SpokenConfirmation? {
    val words = transcript.trim().lowercase(turkishLocale)
    val phrase = when (words.lastOrNull()) {
        '.', '!' -> words.dropLast(1)
        else -> words
    }
    return when (phrase) {
        "onaylıyorum" -> SpokenConfirmation.APPROVE
        "onaylamıyorum" -> SpokenConfirmation.DECLINE
        "düzelt" -> SpokenConfirmation.REVISE
        else -> null
    }
}
