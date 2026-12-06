package com.agenticdroid

internal class AssistantAnnouncements {
    private var spokenResultId = 0L
    private var spokenPromptId = 0L
    private var interruptedResultId: Long? = null
    private var interruptedPromptId: Long? = null

    fun announceResult(state: AgentState, ignoredResultId: Long?, speak: (String) -> Boolean): Boolean {
        val id = state.resultId ?: return false
        if (id == ignoredResultId || (id <= spokenResultId && id != interruptedResultId) || state.yieldVoiceAfterResult) return false
        val message = spokenResult(state) ?: return false
        if (!speak(message)) return false
        spokenResultId = maxOf(spokenResultId, id)
        interruptedResultId = null
        return true
    }

    fun ignoreResult(id: Long?) {
        if (id != null) {
            spokenResultId = maxOf(spokenResultId, id)
            if (interruptedResultId == id) interruptedResultId = null
        }
    }

    fun announcePrompt(prompt: AgentPrompt, speak: (String) -> Boolean): Boolean {
        if (prompt.id <= spokenPromptId && prompt.id != interruptedPromptId) return false
        val message = when (prompt.kind) {
            PromptKind.CONFIRM ->
                "${utteranceSentence(prompt.spokenConfirmation ?: prompt.title)} Kararını söyleyebilirsin."
            PromptKind.QUESTION, PromptKind.HANDOFF -> prompt.details.ifBlank { prompt.title }
        }
        if (!speak(message)) return false
        spokenPromptId = maxOf(spokenPromptId, prompt.id)
        interruptedPromptId = null
        return true
    }

    /** Retry only the current announcement whose audio was actually interrupted. */
    fun interrupt(state: AgentState) {
        val prompt = state.pending
        if (prompt != null && prompt.id == spokenPromptId) interruptedPromptId = prompt.id
        else if (prompt == null && state.resultId == spokenResultId) interruptedResultId = state.resultId
    }
}

internal fun spokenResult(state: AgentState): String? {
    if (state.active || state.pending != null) return null
    val result = state.result ?: return null
    return state.spokenResult ?: when (state.terminalReason) {
        AgentTerminalReason.NO_PROGRESS -> "Görev ilerlemedi. Son durumu ekrandan kontrol edebilirsiniz."
        AgentTerminalReason.LOCAL_DEADLINE -> "Görev için süre doldu."
        AgentTerminalReason.PROVIDER_TIMEOUT, AgentTerminalReason.GATEWAY_FAILURE ->
            "Sunucudan yanıt alamadım. Tekrar deneyebilirsiniz."
        AgentTerminalReason.STOPPED -> "Görevi durdurdum."
        else -> result
    }
}

private fun utteranceSentence(text: String): String {
    val trimmed = text.trim()
    return if (trimmed.endsWith('.') || trimmed.endsWith('?') || trimmed.endsWith('!')) trimmed else "$trimmed."
}
