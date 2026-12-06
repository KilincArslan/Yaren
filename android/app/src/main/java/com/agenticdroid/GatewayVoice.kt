package com.agenticdroid

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Plays one synthesized reply. Leaving the panel cancels the request and playback. */
internal class GatewayVoice(private val app: Context, private val gateway: () -> ModelGateway?) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var output: Job? = null
    private var player: MediaPlayer? = null
    private var playbackFile: File? = null

    private var cachedProfile: Pair<String, Boolean>? = null
    private var profileTime = 0L

    private suspend fun cloudProfile(endpoint: ModelGateway): Boolean {
        cachedProfile?.let { (host, enabled) ->
            if (host == endpoint.voiceHost && SystemClock.elapsedRealtime() - profileTime < 120_000) return enabled
        }
        val enabled = suspendCancellableCoroutine<Boolean> { pending ->
            val call = endpoint.voiceProfileCall()
            pending.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = pending.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (!it.isSuccessful) pending.resumeWithException(IOException("Gateway unavailable"))
                        else {
                            val mode = it.header("X-Yaren-Speech")
                            val earlierGateway = mode != null && mode != "android" && it.header("X-Yaren-Speech-Stream") == "pcm24"
                            pending.resume(mode == "gateway" || earlierGateway)
                        }
                    }
                }
            })
        }
        cachedProfile = endpoint.voiceHost to enabled
        profileTime = SystemClock.elapsedRealtime()
        return enabled
    }

    fun speak(text: String, onLocal: () -> Unit, done: (Boolean) -> Unit) {
        stopOutput()
        val endpoint = gateway() ?: return onLocal()
        output = scope.launch {
            try {
                if (!cloudProfile(endpoint)) { onLocal(); return@launch }
                val body = JSONObject().put("text", text).toString().toRequestBody("application/json".toMediaType())
                val bytes = request(endpoint, body, 6_000_000)
                val file = File.createTempFile("reply-", ".wav", app.cacheDir)
                playbackFile = file
                withContext(Dispatchers.IO) { file.writeBytes(bytes) }
                val sound = MediaPlayer()
                player = sound
                sound.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                sound.setDataSource(file.absolutePath)
                sound.setOnCompletionListener { if (player === sound) { stopOutput(); done(true) } }
                sound.setOnErrorListener { _, _, _ -> if (player === sound) { stopOutput(); done(false) }; true }
                sound.setOnPreparedListener { if (player === sound) sound.start() }
                sound.prepareAsync()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                stopOutput()
                done(false)
            }
        }
    }

    fun stopOutput() {
        output?.cancel()
        output = null
        player?.release()
        player = null
        playbackFile?.delete()
        playbackFile = null
    }

    fun close() { stopOutput(); scope.cancel() }

    private suspend fun request(gateway: ModelGateway, body: RequestBody, limit: Long): ByteArray =
        suspendCancellableCoroutine { pending ->
            val call = gateway.speechOutputCall(body)
            pending.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = pending.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val bytes = response.use {
                            if (!it.isSuccessful) throw IOException("Voice HTTP " + it.code)
                            val source = it.body?.source() ?: throw IOException("Empty voice response")
                            if (source.request(limit + 1)) throw IOException("Oversized voice response")
                            source.readByteArray()
                        }
                        pending.resume(bytes)
                    } catch (e: Exception) {
                        pending.resumeWithException(e)
                    }
                }
            })
        }
}
