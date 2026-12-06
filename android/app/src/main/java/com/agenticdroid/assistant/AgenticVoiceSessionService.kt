package com.agenticdroid.assistant

import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.util.Log
import com.agenticdroid.AssistantActivity
import com.agenticdroid.AssistantEntry

class AgenticVoiceSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return object : VoiceInteractionSession(this) {
            override fun onPrepareShow(args: Bundle?, showFlags: Int) {
                setUiEnabled(false)
            }

            override fun onShow(args: Bundle?, showFlags: Int) {
                try {
                    if (showFlags and SHOW_SOURCE_ACTIVITY != 0) return
                    val keyguard = context.getSystemService(KeyguardManager::class.java)
                    if (keyguard?.isKeyguardLocked == false) {
                        val entry = when {
                            WakeWordState.consumeInvocation(args) -> AssistantEntry.WAKE_WORD
                            WakeWordState.hasInvocationMarker(args) ||
                                showFlags and (SHOW_SOURCE_APPLICATION or SHOW_SOURCE_NOTIFICATION) != 0 -> AssistantEntry.PANEL
                            else -> AssistantEntry.SYSTEM_ASSISTANT
                        }
                        startAssistantActivity(AssistantActivity.commandIntent(context, entry))
                    }
                } catch (_: ActivityNotFoundException) {
                    Log.w("AgenticVoiceSession", "Assistant activity unavailable")
                } catch (_: SecurityException) {
                    Log.w("AgenticVoiceSession", "System declined assistant activity launch")
                } finally {
                    // The activity has its own window and does not belong to a voice task.
                    hide()
                }
            }
        }
    }
}
