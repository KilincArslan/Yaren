package com.agenticdroid

import android.os.SystemClock
import android.util.Log

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.Proxy
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class ModelDecision(
    val name: String,
    val arguments: JSONObject,
    val serverTiming: ServerTiming,
)

internal data class ServerTiming(val gatewayMs: Long?, val upstreamMs: Long?)

internal class GatewayException(
    message: String,
    val reason: AgentTerminalReason = AgentTerminalReason.GATEWAY_FAILURE,
    val retryableTransport: Boolean = false,
) : Exception(message)

internal class ModelGateway private constructor(
    private val endpoint: HttpUrl,
    private val sessionCode: String,
    private val deviceControl: Boolean,
    private val voiceSession: Boolean,
    private val nativeControl: Boolean,
    private val routinesAvailable: () -> Boolean,
    private val preferredName: () -> String?,
) {
    private val healthEndpoint = checkNotNull(endpoint.resolve("/health"))

    /** Prepare the same HTTPS connection used by decisions while a voice turn is listening. */
    internal suspend fun prepareVoiceConnection() {
        if (!endpoint.isHttps || !shouldPrepare(healthEndpoint)) return
        suspendCancellableCoroutine { waiting ->
            val request = Request.Builder().url(healthEndpoint).get().build()
            val call = client.newCall(request)
            call.timeout().timeout(1_500, TimeUnit.MILLISECONDS)
            waiting.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    waiting.resume(Unit)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { received ->
                            val source = received.body?.source()
                            // Reading a small response to EOF lets OkHttp reuse its connection.
                            if (received.isSuccessful && source != null && !source.request(2_049)) {
                                noteConnection(healthEndpoint)
                            }
                        }
                    } catch (_: IOException) {
                        // Preparatory transport errors never block a decision.
                    } finally {
                        waiting.resume(Unit)
                    }
                }
            })
        }
    }

    suspend fun decide(payload: JSONObject): ModelDecision = decide(payload, deviceControl, null)

    suspend fun decide(payload: JSONObject, hasScreen: Boolean, missing: MissingScreen?): ModelDecision = suspendCancellableCoroutine { pending ->
        preferredName()?.let { payload.put("preferred_first_name", it) }
        val request = Request.Builder().url(endpoint)
            .header("Authorization", "Bearer $sessionCode")
            .header("X-Yaren-Toolset", toolset(hasScreen))
            .header("X-Yaren-Daily-Actions", "1")
            .apply { if (routinesAvailable()) {
                header("X-Yaren-Routines", "1")
                header("X-Yaren-Routine-Voice", "1")
            } }
            .header("X-Yaren-Contract", "3")
            .header("X-Yaren-Local-Decisions", "1")
            .apply {
                if (hasScreen) header("X-Yaren-App-Video", "1")
                else if (missing != null) header("X-Yaren-Screen-Access", missing.code)
            }
            .header("X-Yaren-Device-Clock", OffsetDateTime.now().withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            .post(payload.toString().toRequestBody(JSON_TYPE))
            .build()
        val transport = if (endpoint.isHttps) client else localClient
        val call = transport.newCall(request)
        pending.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!endpoint.isHttps && !call.isCanceled()) {
                    Log.w("AgenticDroid", "Loopback gateway transport failed: ${e.javaClass.simpleName}")
                }
                pending.resumeWithException(GatewayException(
                    "Model sunucusuna ulaşılamadı.",
                    retryableTransport = e is java.net.UnknownHostException || e is java.net.ConnectException ||
                        e is java.net.NoRouteToHostException || e is java.net.SocketException,
                ))
            }

            override fun onResponse(call: Call, response: Response) {
                val decision = try {
                    response.use {
                        val source = it.body?.source() ?: error("Empty response")
                        if (source.request(MAX_RESPONSE_BYTES + 1)) error("Oversized response")
                        val json = JSONObject(source.readUtf8())
                        if (!it.isSuccessful) {
                            val providerError = json.optJSONObject("error")
                            val message = providerError?.optString("message").orEmpty().take(200)
                            throw GatewayException(
                                when (it.code) {
                                    401, 403 -> "Erişim kodu kabul edilmedi. Yaren’de Ayarlar → Bağlantı bölümünü kontrol et."
                                    429 -> "Model isteği sınırına ulaşıldı."
                                    else -> message.ifBlank { "Model sunucusu isteği tamamlayamadı (${it.code})." }
                                },
                                gatewayTerminalReason(it.code, providerError?.optString("code")),
                            )
                        }
                        ModelDecision(
                            json.getString("name"), json.getJSONObject("arguments"),
                            parseServerTiming(it.headers("Server-Timing").joinToString(",")),
                        )
                    }
                } catch (e: GatewayException) {
                    pending.resumeWithException(e)
                    return
                } catch (_: Exception) {
                    pending.resumeWithException(GatewayException("Model yanıtı okunamadı."))
                    return
                }
                if (endpoint.isHttps) noteConnection(healthEndpoint)
                pending.resume(decision)
            }
        })
    }

    internal val voiceHost get() = healthEndpoint.toString()

    internal fun voiceProfileCall(): Call {
        val transport = if (endpoint.isHttps) client else localClient
        return transport.newCall(Request.Builder().url(healthEndpoint).get().build()).apply {
            timeout().timeout(3, TimeUnit.SECONDS)
        }
    }

    internal fun speechOutputCall(body: okhttp3.RequestBody): Call {
        val url = checkNotNull(endpoint.resolve("/v1/voice/speak"))
        val transport = if (endpoint.isHttps) client else localClient
        return transport.newCall(Request.Builder().url(url)
            .header("Authorization", "Bearer $sessionCode").post(body).build())
    }

    private fun toolset(hasScreen: Boolean) = when {
        voiceSession && hasScreen -> "2-voice"
        voiceSession && nativeControl -> "2-voice-native"
        voiceSession -> "2-voice-chat"
        hasScreen -> "2"
        nativeControl -> "2-native"
        else -> "2-chat"
    }

    companion object {
        private const val MAX_RESPONSE_BYTES = 32_768L
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        private val client = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS)
            .readTimeout(28, TimeUnit.SECONDS)
            .eventListenerFactory { if (BuildConfig.DEBUG) GatewayNetworkTrace() else EventListener.NONE }
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
        private val localClient = client.newBuilder().proxy(Proxy.NO_PROXY).build()
        private var lastConnection: Pair<HttpUrl, Long>? = null
        private var lastPreparation: Pair<HttpUrl, Long>? = null

        @Synchronized
        private fun shouldPrepare(health: HttpUrl): Boolean {
            val now = SystemClock.elapsedRealtime()
            if (lastConnection?.let { it.first == health && now - it.second < 30_000 } == true ||
                lastPreparation?.let { it.first == health && now - it.second < 8_000 } == true
            ) return false
            lastPreparation = health to now
            return true
        }

        @Synchronized
        private fun noteConnection(health: HttpUrl) {
            lastConnection = health to SystemClock.elapsedRealtime()
        }

        fun create(
            url: String, sessionCode: String, debug: Boolean, deviceControl: Boolean = true, voiceSession: Boolean = false,
            nativeControl: Boolean = false, routinesAvailable: () -> Boolean = { false }, preferredName: () -> String? = { null },
        ): ModelGateway? {
            val base = url.trim().toHttpUrlOrNull() ?: return null
            val loopback = base.host in setOf("localhost", "127.0.0.1", "::1")
            if (!base.isHttps && !(debug && loopback)) return null
            if (base.username.isNotEmpty() || base.password.isNotEmpty() ||
                base.query != null || base.fragment != null ||
                sessionCode.length !in 24..128 || sessionCode.any { it.code !in 33..126 }
            ) return null
            val endpoint = base.resolve("/v1/decide") ?: return null
            return ModelGateway(endpoint, sessionCode, deviceControl, voiceSession, nativeControl, routinesAvailable, preferredName)
        }
    }
}

internal fun gatewayTerminalReason(status: Int, code: String?): AgentTerminalReason =
    if (status == 504 && code == "provider_timeout") AgentTerminalReason.PROVIDER_TIMEOUT
    else AgentTerminalReason.GATEWAY_FAILURE

internal fun parseServerTiming(header: String?): ServerTiming {
    val values = header.orEmpty().split(',').mapNotNull { metric ->
        val (name, parameters) = metric.trim().split(';', limit = 2).takeIf { it.size == 2 }
            ?: return@mapNotNull null
        val duration = parameters.split(';').map(String::trim).firstOrNull { it.startsWith("dur=") }
            ?.removePrefix("dur=")?.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..120_000.0 }
            ?: return@mapNotNull null
        name.trim() to kotlin.math.round(duration).toLong()
    }.toMap()
    return ServerTiming(values["gateway"], values["upstream"])
}
