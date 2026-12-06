package com.agenticdroid

internal data class VoiceTurn(val user: String, val assistant: String)

internal fun recognitionListenLimitMs(automatic: Boolean, confirmation: Boolean): Long =
    if (automatic || confirmation) 10_000L else 45_000L

internal data class VoiceFarewell(val taskId: Long, val resultId: Long) {
    fun isCurrent(state: AgentState, ignoredResultId: Long?): Boolean =
        state.taskId == taskId && state.resultId == resultId && resultId != ignoredResultId &&
            state.terminalReason == AgentTerminalReason.CONVERSATION_ENDED && !state.active &&
            state.pending == null && !state.yieldVoiceAfterResult
}

/** In-memory conversation tied to one system panel and its own task results. */
internal class VoiceConversation(private val now: () -> Long) {
    private enum class FollowUp { NONE, PENDING, STARTED }

    private val turns = ArrayDeque<VoiceTurn>()
    private var owner: Any? = null
    private var taskId: Long? = null
    private var command: String? = null
    private var lastPrompt: Long? = null
    private var lastResult: Long? = null
    private var listenAfterResult = true
    private var followUp = FollowUp.NONE
    private var expiresAt = 0L

    fun begin(panel: Any, id: Long, userCommand: String, listenAfterResult: Boolean = true) {
        if (!isOwnedBy(panel)) clear()
        owner = panel
        taskId = id
        command = userCommand.take(MAX_COMMAND_LENGTH)
        this.listenAfterResult = listenAfterResult
        lastPrompt = null
        lastResult = null
        followUp = FollowUp.NONE
        expiresAt = now() + LIFETIME_MS
    }

    fun adopt(panel: Any, id: Long?): Boolean {
        expire()
        if (id == null || id != taskId) return false
        owner = panel
        return true
    }

    fun isOwnedBy(panel: Any): Boolean {
        expire()
        return owner === panel
    }

    fun priorTurns(panel: Any): List<VoiceTurn> =
        if (isOwnedBy(panel) && lastResult != null) turns.toList() else emptyList()

    fun takeFarewell(panel: Any, state: AgentState, ignoredResultId: Long?): VoiceFarewell? {
        if (state.terminalReason != AgentTerminalReason.CONVERSATION_ENDED || !isOwnedBy(panel)) return null
        val farewell = VoiceFarewell(taskId ?: return null, state.resultId ?: return null)
        if (!farewell.isCurrent(state, ignoredResultId)) return null
        clear()
        return farewell
    }

    /** Each question, local confirmation or eligible terminal result offers one listening turn. */
    fun offerFollowUp(panel: Any, state: AgentState): Boolean {
        if (!isOwnedBy(panel) || taskId != state.taskId || lastResult != null) return false
        val prompt = state.pending
        if (state.requestedConfirmation || prompt?.kind == PromptKind.CONFIRM) command = null
        if (prompt != null) {
            if (prompt.kind == PromptKind.HANDOFF) {
                clear()
                return false
            }
            if (!state.active || prompt.id <= (lastPrompt ?: 0L)) return false
            lastPrompt = prompt.id
            followUp = FollowUp.PENDING
            expiresAt = now() + LIFETIME_MS
            return true
        }

        if (state.active) return false
        val id = state.resultId ?: return false
        val endsConversation = when (state.terminalReason) {
            AgentTerminalReason.STOPPED -> !state.requestedConfirmation || !state.voiceFollowUp
            else -> false
        }
        if (finishedDeviceTurn(state) || state.yieldVoiceAfterResult || endsConversation || !listenAfterResult) {
            clear()
            return false
        }
        val outcome = when (state.terminalReason) {
            AgentTerminalReason.VERIFIED -> "Önceki görev tamamlandı ve cihazda doğrulandı."
            AgentTerminalReason.OBSERVED -> "Önceki görevde sonuç gözlendi."
            AgentTerminalReason.DISPATCHED -> "Önceki istek Android’e iletildi."
            AgentTerminalReason.REPLIED -> "Yaren önceki komuta doğrudan yanıt verdi."
            AgentTerminalReason.UNVERIFIED, AgentTerminalReason.NO_PROGRESS, AgentTerminalReason.LOCAL_DEADLINE,
            AgentTerminalReason.PROVIDER_TIMEOUT, AgentTerminalReason.GATEWAY_FAILURE,
            AgentTerminalReason.ANDROID_FAILURE, AgentTerminalReason.STOPPED -> null
            else -> {
                clear()
                return false
            }
        }
        val previousCommand = command
        if (outcome != null && previousCommand != null) {
            if (turns.size == MAX_TURNS) turns.removeFirst()
            // Displayed results can contain screen text. Retain only the local outcome.
            turns.addLast(VoiceTurn(previousCommand, outcome))
        } else {
            // A task omitted from history must not make an older task look like the last turn.
            turns.clear()
        }
        command = null
        lastResult = id
        followUp = FollowUp.PENDING
        expiresAt = now() + LIFETIME_MS
        return true
    }

    /** A transient interruption can occur after the recognizer is ready but before it returns a result. */
    fun hasPendingFollowUp(panel: Any, state: AgentState): Boolean {
        if (!isOwnedBy(panel) || taskId != state.taskId || followUp == FollowUp.NONE || state.yieldVoiceAfterResult) return false
        val prompt = state.pending
        return if (prompt != null) {
            lastResult == null && state.active && prompt.kind != PromptKind.HANDOFF && prompt.id == lastPrompt
        } else {
            !state.active && !finishedDeviceTurn(state) && state.resultId != null && state.resultId == lastResult
        }
    }

    private fun finishedDeviceTurn(state: AgentState): Boolean {
        val declined = state.terminalReason == AgentTerminalReason.STOPPED && state.requestedConfirmation && state.voiceFollowUp
        return state.deviceWorkStarted && !declined && !state.followUpInPanel
    }

    fun discardFollowUp(panel: Any) {
        if (isOwnedBy(panel)) followUp = FollowUp.NONE
    }

    fun completeFollowUp(panel: Any, state: AgentState) {
        if (hasPendingFollowUp(panel, state)) followUp = FollowUp.NONE
    }

    fun markFollowUpStarted(panel: Any, state: AgentState) {
        if (hasPendingFollowUp(panel, state)) followUp = FollowUp.STARTED
    }

    fun discardStartedFollowUp(panel: Any, state: AgentState) {
        if (followUp == FollowUp.STARTED) completeFollowUp(panel, state)
    }

    fun clearIfOwnedBy(panel: Any) {
        if (isOwnedBy(panel)) clear()
    }

    fun expire() {
        if (owner != null && now() >= expiresAt) clear()
    }

    fun clear() {
        turns.clear()
        owner = null
        taskId = null
        command = null
        lastPrompt = null
        lastResult = null
        followUp = FollowUp.NONE
        expiresAt = 0L
    }

    companion object {
        const val LIFETIME_MS = 180_000L
        private const val MAX_TURNS = 3
        private const val MAX_COMMAND_LENGTH = 400
    }
}
