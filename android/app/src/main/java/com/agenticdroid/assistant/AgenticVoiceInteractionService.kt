package com.agenticdroid.assistant

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.util.Log
import com.agenticdroid.AgentController
import com.agenticdroid.AssistantConfiguration
import com.agenticdroid.R
import com.agenticdroid.callOwnsAudio
import com.agenticdroid.visibleAssistantHosts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class AgenticVoiceInteractionService : VoiceInteractionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val configuration by lazy { AssistantConfiguration(this) }
    private var started = false
    private var shutDown = false

    override fun onReady() {
        super.onReady()
        setDisabledShowContext(
            VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT
        )
        if (started || shutDown) return
        started = true
        scope.launch {
            configuration.wakeWordChanges.collectLatest { enabled ->
                if (!enabled) return@collectLatest
                try {
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
                        !VoiceInteractionService.isActiveService(this@AgenticVoiceInteractionService,
                            ComponentName(this@AgenticVoiceInteractionService, AgenticVoiceInteractionService::class.java))
                    ) {
                        configuration.wakeWordEnabled = false
                        return@collectLatest
                    }
                    startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                    val profile = withContext(Dispatchers.IO) { assets.open("hey-yaren.bin").use(::WakePhraseProfile) }
                    listenWhenIdle(profile)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w("YarenWake", "Listener stopped (" + failure.javaClass.simpleName + ")")
                    WakeWordState.error.value = "Hey Yaren dinlemesi başlatılamadı. Mikrofon iznini kontrol edip yeniden açabilirsiniz."
                    configuration.wakeWordEnabled = false
                } finally {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
            }
        }
    }

    private suspend fun listenWhenIdle(profile: WakePhraseProfile) {
        val audio = getSystemService(AudioManager::class.java)
        val callAudio = callbackFlow {
            val listener = AudioManager.OnModeChangedListener { trySend(callOwnsAudio(it)) }
            audio.addOnModeChangedListener(mainExecutor, listener)
            trySend(callOwnsAudio(audio.mode))
            awaitClose { audio.removeOnModeChangedListener(listener) }
        }
        combine(visibleAssistantHosts, AgentController.state.map { it.active }, callAudio) { hosts, active, inCall ->
            hosts == 0 && !active && !inCall
        }.distinctUntilChanged().collectLatest { idle ->
            if (!idle) return@collectLatest
            while (true) {
                if (visibleAssistantHosts.value != 0 || AgentController.state.value.active ||
                    callOwnsAudio(audio.mode)
                ) return@collectLatest
                WakeWordState.withWakeMicrophone {
                    withContext(Dispatchers.IO) { listenForYaren(profile) }
                }
                currentCoroutineContext().ensureActive()
                if (configuration.wakeWordEnabled && visibleAssistantHosts.value == 0 &&
                    !AgentController.state.value.active && !callOwnsAudio(audio.mode) &&
                    !getSystemService(KeyguardManager::class.java).isKeyguardLocked
                ) {
                    Log.i("YarenWake", "Local wake phrase matched")
                    showSession(WakeWordState.issueInvocation(), 0)
                }
                delay(800)
            }
        }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Sesle çağırma", NotificationManager.IMPORTANCE_LOW))
        val disable = Intent(this, AgenticVoiceInteractionService::class.java).setAction(STOP_WAKE)
        val action = PendingIntent.getService(this, 0, disable, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_assistant_tile)
            .setContentTitle("Hey Yaren açık")
            .setContentText("Yaren’i çağırmak için “Hey Yaren” deyin.")
            .setOnlyAlertOnce(true).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Dinlemeyi kapat", action).build())
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP_WAKE) {
            configuration.wakeWordEnabled = false
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onShutdown() {
        shutDown = true
        scope.cancel()
        super.onShutdown()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "wake_phrase"
        const val NOTIFICATION = 2418
        const val STOP_WAKE = "com.agenticdroid.assistant.STOP_WAKE"
    }
}

/** Only a recent, local acoustic match can authorize wake-word dictation. */
internal object WakeWordState {
    val error = MutableStateFlow<String?>(null)
    private val wakeRecording = MutableStateFlow(false)
    val microphoneInUse = wakeRecording.asStateFlow()
    private const val TOKEN = "com.agenticdroid.assistant.WAKE_TOKEN"
    private var token: String? = null
    private var issuedAt = 0L

    suspend fun withWakeMicrophone(block: suspend () -> Unit) {
        wakeRecording.value = true
        try {
            block()
        } finally {
            wakeRecording.value = false
        }
    }

    fun issueInvocation(): Bundle {
        val id = UUID.randomUUID().toString()
        token = id
        issuedAt = SystemClock.elapsedRealtime()
        return Bundle().apply { putString(TOKEN, id) }
    }

    fun hasInvocationMarker(args: Bundle?): Boolean = args?.containsKey(TOKEN) == true

    fun consumeInvocation(args: Bundle?): Boolean {
        val id = token ?: return false
        if (args?.getString(TOKEN) != id) return false
        token = null
        return SystemClock.elapsedRealtime() - issuedAt < 5_000
    }
}
