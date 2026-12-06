package com.agenticdroid.assistant

import android.content.Intent
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

// Voice-interaction metadata requires this component. Command input uses TurkishVoice.
class AgenticRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent, listener: Callback) {
        listener.error(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
    }

    override fun onStopListening(listener: Callback) = Unit

    override fun onCancel(listener: Callback) = Unit
}
