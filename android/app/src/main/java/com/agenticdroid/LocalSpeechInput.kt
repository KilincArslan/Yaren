package com.agenticdroid

import android.annotation.SuppressLint
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.IOException
import kotlin.math.abs
import kotlin.math.log10
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The recognizer and meter share one live microphone. Closing the write end finalizes the local session. */
internal class LocalSpeechInput {
    private val pipe = ParcelFileDescriptor.createPipe()
    private var recording: Job? = null
    @Volatile private var finishRequested = false

    fun attach(intent: Intent) {
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
    }

    @SuppressLint("MissingPermission")
    fun start(scope: CoroutineScope, onLevel: (Float) -> Unit, onEnd: () -> Unit, onError: () -> Unit) {
        if (recording != null) return
        recording = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(Dispatchers.IO) {
                    val mono = AudioFormat.CHANNEL_IN_MONO
                    val pcm = AudioFormat.ENCODING_PCM_16BIT
                    val minBuffer = AudioRecord.getMinBufferSize(RATE, mono, pcm)
                    if (minBuffer <= 0) throw IOException("PCM input unavailable")
                    val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, mono, pcm,
                        maxOf(minBuffer, FRAME_SAMPLES * 8))
                    try {
                        val fd = pipe[1].fileDescriptor
                        Os.fcntlInt(fd, OsConstants.F_SETFL, Os.fcntlInt(fd, OsConstants.F_GETFL, 0) or OsConstants.O_NONBLOCK)
                        mic.startRecording()
                        check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                        val samples = ShortArray(FRAME_SAMPLES)
                        val bytes = ByteArray(FRAME_SAMPLES * 2)
                        val endpoint = SpeechEndpoint()
                        val start = SystemClock.elapsedRealtime()
                        while (!finishRequested) {
                            currentCoroutineContext().ensureActive()
                            val count = mic.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                            if (count <= 0) throw IOException("PCM read failed")
                            var peak = 0
                            for (i in 0 until count) {
                                val value = samples[i].toInt()
                                peak = maxOf(peak, abs(value))
                                bytes[i * 2] = value.toByte()
                                bytes[i * 2 + 1] = (value shr 8).toByte()
                            }
                            var offset = 0
                            val writeStarted = SystemClock.elapsedRealtime()
                            while (offset < count * 2) {
                                currentCoroutineContext().ensureActive()
                                try {
                                    offset += Os.write(fd, bytes, offset, count * 2 - offset)
                                } catch (e: ErrnoException) {
                                    if (e.errno != OsConstants.EAGAIN || SystemClock.elapsedRealtime() - writeStarted > 500) throw e
                                    delay(5)
                                }
                            }
                            val elapsed = SystemClock.elapsedRealtime() - start
                            val ended = endpoint.shouldStop(elapsed, peak)
                            val level = if (endpoint.hasRecentSpeech(elapsed)) pcmMeterLevel(samples, count) else 0f
                            withContext(Dispatchers.Main.immediate) { onLevel(level) }
                            if (ended) break
                        }
                    } finally {
                        runCatching { mic.stop() }
                        mic.release()
                    }
                }
                onEnd()
            } catch (e: Exception) {
                if (isActive) onError()
            } finally {
                pipe[1].close()
            }
        }
    }

    fun finish() { finishRequested = true }

    fun close() {
        finishRequested = true
        val job = recording
        if (job == null) pipe[1].close() else job.cancel()
        pipe[0].close()
    }

    private companion object {
        const val RATE = 16_000
        const val FRAME_SAMPLES = 640
    }
}

internal fun pcmMeterLevel(samples: ShortArray, count: Int): Float {
    if (count <= 0) return 0f
    var squareSum = 0.0
    for (i in 0 until count) {
        val value = samples[i].toDouble()
        squareSum += value * value
    }
    if (squareSum == 0.0) return 0f
    val db = 10 * log10(squareSum / count / (32768.0 * 32768.0))
    return ((db + 48) / 36).coerceIn(0.0, 1.0).toFloat()
}
