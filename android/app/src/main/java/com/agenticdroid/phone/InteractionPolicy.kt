package com.agenticdroid.phone

import org.json.JSONObject

internal data class InteractionControl(
    val resourceName: String,
    val text: String,
    val label: String,
    val hint: String,
    val editable: Boolean,
) {
    val resourceWords = resourceName.replace(CAMEL_BOUNDARY, " ").replace('_', ' ')
    val visibleLabels = listOf(if (editable) hint else text, label)
    val description = (visibleLabels + resourceWords).joinToString(" ")
    val searchNamed = SEARCH_RESOURCE.containsMatchIn(resourceWords)
}

internal data class InteractionDescendant(
    val path: List<Int>,
    val label: String,
    val independentlyClickable: Boolean,
)

internal enum class InteractionHandoffReason(val wireValue: String) {
    MESSAGE_CONTROL("message_control"),
    CRITICAL_TARGET("critical_target"),
    CRITICAL_DESCENDANT("critical_descendant"),
    UNLABELED_CONTROL("unlabeled_control"),
}

internal enum class InteractionRecovery(val route: String, val actionKind: String? = null) {
    BLOCKED("interaction_blocked"),
    OBSERVE_LABELED_CONTROLS("observe_labeled_controls"),
    OBSERVE_CURRENT_SURFACE("observe_current_surface"),
    SEND_MESSAGE("propose_action", "send_message"),
    VIDEO_CALL("propose_action", "app_video_call"),
    SET_ALARM("propose_action", "set_alarm"),
    SET_TIMER("propose_action", "set_timer"),
    ;

    fun addTo(result: JSONObject): JSONObject = result.put("next_route", route).put("retry_same_target", false).apply {
        actionKind?.let { put("next_action_kind", it) }
    }

    companion object {
        fun from(result: JSONObject): InteractionRecovery? = entries.singleOrNull {
            it.route == result.optString("next_route") && it.actionKind.orEmpty() == result.optString("next_action_kind")
        }
    }
}

internal fun interactionRecovery(
    type: String,
    reason: InteractionHandoffReason,
    evidence: InteractionRecovery? = null,
): InteractionRecovery = when {
    type in setOf("click", "tap") && evidence?.actionKind != null -> evidence
    reason == InteractionHandoffReason.UNLABELED_CONTROL -> InteractionRecovery.OBSERVE_LABELED_CONTROLS
    else -> InteractionRecovery.BLOCKED
}

internal fun clockInteractionRecovery(targetLabels: List<String>, contextLabels: List<String>): InteractionRecovery {
    val explicit = targetLabels.mapNotNull { label ->
        when {
            label.matchesAny(ALARM_COMMIT_LABELS) -> InteractionRecovery.SET_ALARM
            label.matchesAny(TIMER_COMMIT_LABELS) -> InteractionRecovery.SET_TIMER
            else -> null
        }
    }
    val semanticContext = contextLabels.mapNotNull { label ->
        when {
            label.matchesAny(ALARM_CONTEXT_LABELS) -> InteractionRecovery.SET_ALARM
            label.matchesAny(TIMER_CONTEXT_LABELS) -> InteractionRecovery.SET_TIMER
            else -> null
        }
    }
    return (explicit + semanticContext).distinct().singleOrNull() ?: InteractionRecovery.OBSERVE_LABELED_CONTROLS
}

private fun String.matchesAny(labels: Set<String>): Boolean = labels.any { it.equals(trim(), ignoreCase = true) }

internal fun requiresInteractionHandoff(
    type: String,
    control: InteractionControl,
    descendants: () -> List<InteractionDescendant> = { emptyList() },
): Boolean = interactionHandoffReason(type, control, descendants) != null

internal fun interactionHandoffReason(
    type: String,
    control: InteractionControl,
    descendants: () -> List<InteractionDescendant> = { emptyList() },
): InteractionHandoffReason? {
    if (type == "scroll") return null
    val searchContext = when (type) {
        "set_text", "focus", "set_selection" -> control.editable
        "click", "tap" -> control.searchNamed
        else -> false
    }
    val searchLabels = if (searchContext) control.visibleLabels.map(String::trim).filter {
        isTurkishSearchLabel(it, control.searchNamed) ||
            (type in EDIT_ACTIONS && control.editable && control.searchNamed && TURKISH_SEARCH_SUFFIX.containsMatchIn(it))
    } else emptyList()
    val actionableLabels = (control.visibleLabels.map { interactionLabel(it, searchLabels) } + control.resourceWords)
        .joinToString(" ")
    if (isCriticalControl(actionableLabels) ||
        control.visibleLabels.any(::isCallControl)
    ) return InteractionHandoffReason.CRITICAL_TARGET
    if (type !in CHILD_CONTEXT_ACTIONS) return null

    val children = descendants()
    val independent = children.filter { it.independentlyClickable }.map { it.path }
    val inheritedLabels = children.filter { child ->
        independent.none { child.path.take(it.size) == it }
    }.map { it.label }
    if (isCriticalControl(inheritedLabels.joinToString(" ") { interactionLabel(it, searchLabels) }) ||
        inheritedLabels.any(::isCallControl)
    ) {
        return InteractionHandoffReason.CRITICAL_DESCENDANT
    }
    return if (control.text.isBlank() && control.label.isBlank() && inheritedLabels.all(String::isBlank) &&
        !LOCAL_NAVIGATION.containsMatchIn(control.description)
    ) InteractionHandoffReason.UNLABELED_CONTROL else null
}

private fun isCallControl(value: String) = CALL_CONTROL_LABELS.any { it.equals(value.trim(), ignoreCase = true) }

private val CALL_CONTROL_LABELS = setOf(
    "Görüntülü arama", "Video araması", "Sesli arama", "Telefon et", "Aramayı başlat",
)

internal fun isClockCommitControl(action: String, control: InteractionControl): Boolean =
    action in CHILD_CONTEXT_ACTIONS && (control.visibleLabels.any { label ->
        label.matchesAny(CLOCK_COMMIT_LABELS)
    } || CLOCK_COMMIT_RESOURCE.containsMatchIn(control.resourceWords))

private val ALARM_COMMIT_LABELS = setOf("Alarmı kaydet", "Alarmı kur", "Save alarm", "Set alarm")
private val TIMER_COMMIT_LABELS = setOf("Sayacı başlat", "Zamanlayıcıyı başlat", "Start timer", "Set timer")
private val CLOCK_COMMIT_LABELS = setOf("Başlat", "Kaydet", "Start", "Save") + ALARM_COMMIT_LABELS + TIMER_COMMIT_LABELS
private val ALARM_CONTEXT_LABELS = setOf("Alarm", "Alarmlar", "Alarm ekle", "Alarm düzenle", "Alarms", "Add alarm", "Edit alarm")
private val TIMER_CONTEXT_LABELS = setOf("Sayaç", "Zamanlayıcı", "Timer", "Timers", "Geri sayım", "Countdown")
private val CLOCK_COMMIT_RESOURCE = Regex("""\b(?:alarm|timer)\s+(?:start|save|accept|confirm)\b""", RegexOption.IGNORE_CASE)

internal fun isProtectedSettingsTitle(value: String): Boolean = PROTECTED_SETTINGS.containsMatchIn(value)

private val PROTECTED_SETTINGS = Regex(
    """\b(app permissions|permission manager|restricted settings|install unknown apps|modify system settings|developer options|factory reset|uygulama izinleri|izin yöneticisi|kısıtlanmış ayarlar|bilinmeyen uygulamaları yükle|sistem ayarlarını değiştir(?:me|meye)?|geliştirici seçenekleri|fabrika ayarları)\b""",
    RegexOption.IGNORE_CASE,
)

private fun isTurkishSearchLabel(value: String, searchNamed: Boolean): Boolean =
    TURKISH_SEARCH_LABELS.any { value.trim().equals(it, ignoreCase = true) } ||
        (searchNamed && (TURKISH_COMBINED_SEARCH_LABEL.matches(value.trim()) ||
            TURKISH_SCOPED_SEARCH_LABEL.matches(value.trim())))

private fun interactionLabel(content: String, searchLabels: List<String>): String {
    val label = content.trim()
    return if (label in searchLabels) label.replace(TURKISH_SEARCH_SUFFIX, "") else content
}

private fun isCriticalControl(description: String): Boolean =
    CRITICAL_CONTROL.containsMatchIn(description) || ORDER_OR_PAYMENT_COMMIT.containsMatchIn(description)

private val CRITICAL_CONTROL = Regex(
    """\b(send|submit|publish|post|share|forward|voice note|record audio|record video|pay|purchase|buy|transfer|call|delete|remove|install|uninstall|authorize|allow|grant|enable|confirm|accept|sign in|log in|reset|factory|developer options|gönder|yayınla|yayımla|paylaş|sesli mesaj|ses kaydet|video kaydet|öde|satın al|aktar|ara|sil|yükle|kaldır|izin ver|etkinleştir|onayla|kabul et|giriş yap|sıfırla|geliştirici seçenekleri)\b""",
    RegexOption.IGNORE_CASE,
)
private val ORDER_OR_PAYMENT_COMMIT = Regex(
    """(?:^|[^\p{L}\p{N}])(?:sipariş(?:i|ini)?\s+(?:ver|tamamla|onayla)|""" +
        """(?:place|complete|finalize)\s+(?:(?:an|the|your)\s+)?order|""" +
        """öde|ödeme(?:yi|ni)?\s+(?:yap|tamamla|onayla))(?:$|[^\p{L}\p{N}])""",
    RegexOption.IGNORE_CASE,
)
private val TURKISH_SEARCH_SUFFIX = Regex("""\bara$""", RegexOption.IGNORE_CASE)
private val EDIT_ACTIONS = setOf("set_text", "focus", "set_selection")
private val TURKISH_SEARCH_LABELS = setOf("Ara", "Kişi ara", "Kişilerde ara", "Sohbet ara", "Mesajlarda ara")
private val TURKISH_COMBINED_SEARCH_LABEL = Regex("""(?:.{1,64}\s)?sor\s+(?:veya|ya da)\s+ara""", RegexOption.IGNORE_CASE)
// Accept a single named scope. A longer phrase can also be an instruction to call someone later.
private val TURKISH_SCOPED_SEARCH_LABEL = Regex(
    """\p{L}{1,64}(?:['’](?:da|de|ta|te)|\s+(?:içinde|arasında))\s+ara""", RegexOption.IGNORE_CASE,
)
private val SEARCH_RESOURCE = Regex("""\bsearch\b""", RegexOption.IGNORE_CASE)
private val LOCAL_NAVIGATION = Regex("""\b(back|search|tab|navigation|next|previous|expand|collapse)\b""")
private val CAMEL_BOUNDARY = Regex("(?<=[a-z])(?=[A-Z])")
private val CHILD_CONTEXT_ACTIONS = setOf("click", "tap", "long_press", "expand", "collapse")
