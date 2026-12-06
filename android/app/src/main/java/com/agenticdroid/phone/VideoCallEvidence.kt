package com.agenticdroid.phone

internal enum class VideoCallDispatch { REQUESTED, CALL_SCREEN, UNAVAILABLE, CANCELLED, UNCERTAIN }

internal fun interface PreparedVideoCall {
    suspend fun start(canDispatch: () -> Boolean): VideoCallDispatch
}

internal data class VideoCallControl(val recipient: MessageNode, val button: MessageNode)

private fun normalizedLabel(value: String) = canonicalIdentity(value.trim())
private val videoActions = setOf(
    "Görüntülü arama", "Görüntülü ara", "Görüntülü arama başlat", "Video araması", "Video call", "Start video call",
).map(::normalizedLabel).toSet()
private val endActions = setOf("Aramayı sonlandır", "Aramayı bitir", "Kapat", "End call", "Hang up").map(::normalizedLabel).toSet()
private val cameraActions = setOf(
    "Kamerayı kapat", "Kamerayı aç", "Kamerayı çevir", "Kamerayı değiştir", "Videoyu kapat",
    "Turn camera off", "Turn off camera", "Switch camera", "Flip camera", "Turn video off",
).map(::normalizedLabel).toSet()

/** Only a named call button in the recipient's own conversation header can start a call. */
internal fun videoCallControl(
    nodes: List<MessageNode>, window: MessageBounds, name: String, unavailable: (String) -> Unit = {},
): VideoCallControl? {
    fun missing(reason: String): VideoCallControl? { unavailable(reason); return null }
    val title = conversationHeader(nodes, window)?.title ?: return missing("conversation_title_unverified")
    if (canonicalIdentity(title.text) != canonicalIdentity(name)) return missing("conversation_recipient_changed")
    val bar = nodes.filter { title.path.isBelow(it.path) && it.eligible &&
        (it.role == "Toolbar" || "toolbar" in it.resourceWords || "actionbar" in it.resourceWords)
    }.maxByOrNull { it.path.size }
    val button = nodes.singleOrNull {
        if (!it.eligible || !it.enabled || !it.clickable || it.editable || !window.contains(it.bounds) ||
            sequenceOf(it.label, it.text).none { value -> normalizedLabel(value) in videoActions }
        ) return@singleOrNull false
        if (bar != null) it.path.isBelow(bar.path) && bar.bounds.contains(it.bounds)
        else {
            // Android can flatten a toolbar out of its accessibility tree. The explicitly named
            // action must still occupy the recipient header row, outside scrollable content.
            val rowOverlap = minOf(it.bounds.bottom, title.bounds.bottom) - maxOf(it.bounds.top, title.bounds.top)
            it.bounds.bottom <= window.top + window.height / 3 &&
                rowOverlap * 2 >= minOf(it.bounds.height, title.bounds.height) &&
                (it.bounds.left >= title.bounds.right || it.bounds.right <= title.bounds.left) &&
                nodes.none { ancestor -> (ancestor.collection || ancestor.scrollable) && it.path.isBelow(ancestor.path) }
        }
    } ?: return missing(if (bar == null) "header_video_action_unverified" else "toolbar_video_action_unverified")
    return VideoCallControl(title, button)
}

/** An outgoing interface is evidence of initiation, even while the remote party is still ringing. */
internal fun visibleVideoCall(nodes: List<MessageNode>, name: String): Boolean {
    val visible = nodes.filter { it.eligible }
    if (visible.none { canonicalIdentity(it.text) == canonicalIdentity(name) || canonicalIdentity(it.label) == canonicalIdentity(name) }) return false
    val buttons = visible.filter { it.enabled && it.clickable }.flatMap { listOf(normalizedLabel(it.label), normalizedLabel(it.text)) }
    return buttons.any(endActions::contains) && buttons.any(cameraActions::contains)
}
