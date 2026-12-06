package com.agenticdroid

import kotlinx.coroutines.flow.Flow

internal data class AssistantUiState(
    val phase: AssistantPhase = AssistantPhase.Ready,
    val status: String = "Hazır",
    val command: String = "",
    val acceptsCommands: Boolean = false,
    val reply: String = "",
    val inputPhase: SpeechInputPhase = SpeechInputPhase.IDLE,
    val speechReady: Boolean = true,
    val notice: String? = null,
    val confirmationVoiceFeedback: String? = null,
    val canInterruptWithVoice: Boolean = false,
    val runningTaskId: Long? = null,
    val taskDialogue: AssistantTaskDialogue? = null,
    val inputLevels: Flow<Float>? = null,
    val transcriptPreview: String = "",
    val hasSpokenCommand: Boolean = false,
    val openCommandEditor: Boolean = false,
) {
    val listening: Boolean get() = inputPhase != SpeechInputPhase.IDLE
}

internal enum class SpeechInputPhase(val label: String) {
    IDLE(""), STARTING("Mikrofon hazırlanıyor"), LISTENING("Dinleniyor"), PROCESSING("Konuşma yazıya çevriliyor");

    val stopLabel: String get() = if (this == LISTENING) "Dinlemeyi bitir" else "Sesli girişi iptal et"
}

internal data class AssistantTaskDialogue(
    val question: String = "",
    val waiting: Boolean = false,
    val answer: String? = null,
)

internal sealed interface AssistantPhase {
    data object Ready : AssistantPhase
    data object Running : AssistantPhase
    data class AwaitingUser(val prompt: AssistantPrompt) : AssistantPhase
    data class Finished(val message: String, val outcome: AssistantOutcome) : AssistantPhase
}

internal enum class AssistantOutcome { VERIFIED, OBSERVED, DISPATCHED, REPLIED, CONVERSATION_ENDED, UNVERIFIED, STOPPED, FAILED }

internal data class AssistantPrompt(
    val id: Long,
    val kind: AssistantPromptKind,
    val title: String,
    val details: String,
)

internal enum class AssistantPromptKind { QUESTION, CONFIRM, HANDOFF }

internal sealed interface AssistantReply {
    data class Answer(val text: String) : AssistantReply
    data object Approve : AssistantReply
    data object Decline : AssistantReply
    data object Revise : AssistantReply
    data object Resume : AssistantReply
}

internal data class AssistantUiActions(
    val onCommandChange: (String) -> Unit,
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onToggleListening: (promptId: Long?) -> Unit,
    val onReplyChange: (promptId: Long, text: String) -> Unit,
    val onRespond: (promptId: Long, reply: AssistantReply) -> Unit,
    val onReturnToPhone: (promptId: Long) -> Unit,
    val onSpeakResult: () -> Unit,
    val onEditReply: (promptId: Long) -> Unit = {},
    val onStopAndListen: () -> Unit = {},
    val onPauseForQuestion: (taskId: Long) -> Unit = {},
    val onTaskQuestionChange: (taskId: Long, question: String) -> Unit = { _, _ -> },
    val onAskDuringTask: (taskId: Long) -> Unit = {},
    val onResumeTask: (taskId: Long) -> Unit = {},
    val onEditCommand: () -> Unit = {},
)

internal enum class AccessibilitySetup { CONNECTED, CONNECTING, DISABLED, DISCONNECTED, UNKNOWN }
internal enum class ContactsAccess { NOT_GRANTED, GRANTED, SYSTEM_SETTINGS }
internal enum class CalendarAccess { NOT_GRANTED, GRANTED, SYSTEM_SETTINGS }
internal enum class CarrierCallAccess { NOT_GRANTED, GRANTED, SYSTEM_SETTINGS }

internal data class SettingsUiState(
    val accessibility: AccessibilitySetup = AccessibilitySetup.CONNECTED,
    val contacts: ContactsAccess = ContactsAccess.NOT_GRANTED,
    val speakResponses: Boolean = false,
    val showConnection: Boolean = false,
    val gatewayUrl: String = "",
    val sessionCode: String = "",
    val isDefaultAssistant: Boolean = false,
    val wakeWordEnabled: Boolean = false,
    val edgeShortcutEnabled: Boolean = true,
    val continueVoiceConversation: Boolean = false,
    val carrierCallAccess: CarrierCallAccess? = null,
    val canWriteSystemSettings: Boolean = false,
    val calendarAccess: CalendarAccess = CalendarAccess.NOT_GRANTED,
    val calendarWriteAccess: CalendarAccess = CalendarAccess.NOT_GRANTED,
    val routineNotifications: RoutineNotificationStatus? = null,
)

internal data class SettingsUiActions(
    val onOpenAccessibilitySettings: () -> Unit,
    val onRequestContactsAccess: () -> Unit,
    val onSpeakResponsesChange: (Boolean) -> Unit,
    val onShowConnectionChange: (Boolean) -> Unit,
    val onSaveConnection: (String, String) -> Boolean,
    val onOpenDefaultAssistantSettings: () -> Unit = {},
    val onRequestAssistantTile: () -> Unit = {},
    val onWakeWordChange: (Boolean) -> Unit = {},
    val onEdgeShortcutChange: (Boolean) -> Unit = {},
    val onContinueVoiceConversationChange: (Boolean) -> Unit = {},
    val onRequestCarrierCallAccess: () -> Unit = {},
    val onManageSystemSettingsAccess: () -> Unit = {},
    val onRequestCalendarAccess: () -> Unit = {},
    val onRequestCalendarWriteAccess: () -> Unit = {},
    val onManageRoutineNotifications: () -> Unit = {},
)
