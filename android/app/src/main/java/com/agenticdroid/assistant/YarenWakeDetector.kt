package com.agenticdroid.assistant

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Returns after releasing the microphone so command recognition can take over. */
@SuppressLint("MissingPermission")
internal suspend fun listenForYaren(profile: WakePhraseProfile) {
    val channel = AudioFormat.CHANNEL_IN_MONO
    val format = AudioFormat.ENCODING_PCM_16BIT
    val rate = WakePhraseProfile.RATE
    val minimum = AudioRecord.getMinBufferSize(rate, channel, format)
    check(minimum > 0) { "Microphone configuration unavailable" }
    val detector = WakePhraseStream(profile)
    val audio = AudioRecord(
        MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, channel, format, maxOf(minimum, 8192),
    )
    try {
        check(audio.state == AudioRecord.STATE_INITIALIZED)
        audio.startRecording()
        check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        val samples = ShortArray(1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val size = audio.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING)
            check(size >= 0) { "Microphone read failed" }
            if (size == 0) {
                delay(25)
            } else if (detector.accept(samples, size)) {
                return
            }
        }
    } finally {
        try {
            if (audio.recordingState == AudioRecord.RECORDSTATE_RECORDING) audio.stop()
        } finally {
            audio.release()
        }
    }
}
