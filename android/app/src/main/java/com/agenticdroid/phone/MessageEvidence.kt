package com.agenticdroid.phone

import java.text.Normalizer
import java.util.Locale

internal data class MessageBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top

    fun contains(other: MessageBounds): Boolean = other.width > 0 && other.height > 0 &&
        left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom

    fun beside(other: MessageBounds): Boolean {
        val gap = maxOf(other.left - right, left - other.right)
        val overlap = minOf(bottom, other.bottom) - maxOf(top, other.top)
        val rowHeight = maxOf(height, other.height)
        // A toolbar-sized gap can contain editor accessory controls or padding.
        return gap in 0..(rowHeight + rowHeight / 4) && overlap * 2 >= minOf(height, other.height)
    }
}

internal data class MessageNode(
    val path: List<Int>,
    val bounds: MessageBounds,
    val resourceName: String = "",
    val role: String = "",
    val text: String = "",
    val label: String = "",
    val hint: String = "",
    val enabled: Boolean = true,
    val editable: Boolean = false,
    val clickable: Boolean = false,
    val heading: Boolean = false,
    val collection: Boolean = false,
    val scrollable: Boolean = false,
    val eligible: Boolean = true,
) {
    val resourceWords = resourceName.replace(CAMEL_BOUNDARY, "_").lowercase(Locale.ROOT)
        .split('_', '-', '.', ' ').filter(String::isNotBlank)

    val searchField: Boolean = editable && enabled && eligible &&
        ("search" in resourceWords || sequenceOf(hint, label).any { semanticLabel(it) in SEARCH_LABELS })

    val composer: Boolean = editable && enabled && eligible && !searchField &&
        (resourceWords.any(COMPOSER_RESOURCES::contains) || sequenceOf(hint, label).any {
            semanticLabel(it) in COMPOSER_LABELS
        })

    val sendControl: Boolean = clickable && enabled && eligible && !editable && role in BUTTON_ROLES &&
        resourceWords in SEND_RESOURCES && sequenceOf(text, label).any { semanticLabel(it) in SEND_LABELS }
}

// Some editors report their placeholder as text without Android's showing-hint flag.
internal fun isEmptyMessageComposer(composer: MessageNode, nodes: List<MessageNode>): Boolean {
    if (!composer.composer) return false
    if (composer.text.isEmpty()) return true
    val placeholder = composer.text == composer.hint || semanticLabel(composer.text) in COMPOSER_LABELS
    return placeholder && nodes.none { isMessageControlPair(it, composer, nodes) }
}

internal fun isMessageControlPair(control: MessageNode, composer: MessageNode, nodes: List<MessageNode> = emptyList()): Boolean {
    val commonParentDepth = control.path.zip(composer.path).takeWhile { (first, second) -> first == second }.size
    if (!control.sendControl || !composer.composer || commonParentDepth !in 1..<minOf(control.path.size, composer.path.size)) {
        return false
    }
    if (control.path.size - commonParentDepth <= 3 && composer.path.size - commonParentDepth <= 3 &&
        control.bounds.beside(composer.bounds)
    ) return true

    // Some native message editors put accessory controls around the text input and send button.
    // Use the two actual sibling regions within their compact shared editor area in that case.
    val parentPath = control.path.take(commonParentDepth)
    val parent = nodes.singleOrNull { it.path == parentPath && it.eligible } ?: return false
    val controlArea = nodes.singleOrNull { it.path == control.path.take(commonParentDepth + 1) && it.eligible }
        ?: return false
    val composerArea = nodes.singleOrNull { it.path == composer.path.take(commonParentDepth + 1) && it.eligible }
        ?: return false
    return parent.bounds.height <= 2 * maxOf(control.bounds.height, composer.bounds.height) &&
        parent.bounds.contains(controlArea.bounds) && parent.bounds.contains(composerArea.bounds) &&
        controlArea.bounds.contains(control.bounds) && composerArea.bounds.contains(composer.bounds) &&
        controlArea.bounds.beside(composerArea.bounds)
}

internal data class ConversationHeader(val title: MessageNode, val identifier: MessageNode?)

internal data class ContactProfile(val title: MessageNode, val phone: MessageNode)

internal data class ScopedConversationAnchors(
    val title: List<Int>, val profile: List<Int>?, val composer: List<Int>, val send: List<Int>?, val hasDraft: Boolean,
    val publishedTitle: String,
)

internal fun scopedConversationAnchors(
    nodes: List<MessageNode>, window: MessageBounds, recipient: String, draft: String, publishedRecipient: String,
): ScopedConversationAnchors? {
    val title = conversationHeader(nodes, window)?.title?.takeIf { it.text == recipient } ?: return null
    val composer = nodes.singleOrNull { it.composer }?.takeIf { window.contains(it.bounds) } ?: return null
    val send = nodes.singleOrNull { it.sendControl }?.takeIf { isMessageControlPair(it, composer, nodes) }
    // Some native editors expose a declared hint as text. Never replace an unrelated draft.
    val empty = composer.text.isEmpty() || (composer.hint.isNotBlank() && composer.text == composer.hint &&
        nodes.none { it.sendControl })
    if (!empty && composer.text != draft) return null
    val profile = nodes.lastOrNull { it.enabled && it.clickable && isMessageRecipientTarget(it, title, window) }
    return ScopedConversationAnchors(title.path, profile?.path, composer.path, send?.path?.takeUnless { empty },
        !empty, publishedRecipient)
}

internal fun contactProfile(nodes: List<MessageNode>, expectedName: String): ContactProfile? {
    if (nodes.any { it.composer || it.eligible && isGroupLabel(it) }) return null
    val titles = nodes.filter { node ->
        node.eligible && !node.editable && node.role == "TextView" && node.text.isNotBlank() &&
            node.resourceWords.any(PROFILE_RESOURCES::contains) &&
            node.resourceWords.any(PROFILE_NAME_RESOURCES::contains)
    }
    val title = titles.singleOrNull()?.takeIf {
        !hasHiddenControls(it.text, false) && canonicalIdentity(it.text) == canonicalIdentity(expectedName)
    } ?: return null
    val phone = nodes.singleOrNull { number ->
        number.eligible && !number.editable && number.role == "TextView" && isPhoneAddress(number.text) &&
            ("phone" in number.resourceWords || semanticLabel(number.label) in PHONE_FIELD_LABELS || nodes.any { carrier ->
                carrier.eligible && "phone" in carrier.resourceWords && number.path.isBelow(carrier.path)
            })
    } ?: return null
    return ContactProfile(title, phone)
}

internal fun isPhoneAddress(text: String): Boolean = PHONE_FORMAT.matches(text.trim()) &&
    text.count { it in '0'..'9' } in 8..15

internal fun isMessageRecipientTarget(target: MessageNode, title: MessageNode, window: MessageBounds): Boolean =
    target == title || (target.eligible && target.clickable && !target.editable && title.path.isBelow(target.path) &&
        window.contains(target.bounds) && target.bounds.contains(title.bounds) &&
        target.bounds.bottom <= window.top + window.height / 3)

/** A native, uniquely resolved result may detach before Android delivers its click event. */
internal data class CandidateClick(
    val windowId: Int,
    val appPackage: String,
    val className: String,
    val dispatchedAt: Long,
    val identity: String,
) {
    fun matches(windowId: Int, appPackage: String?, className: String?, eventAt: Long, labels: List<String>): Boolean {
        if (this.windowId != windowId || this.appPackage != appPackage || this.className.isBlank() ||
            this.className != className || eventAt !in dispatchedAt..dispatchedAt + 600
        ) return false
        val available = labels.map(::canonicalIdentity).filter(String::isNotBlank)
        return available.isEmpty() || canonicalIdentity(identity) in available
    }
}

internal fun conversationHeader(nodes: List<MessageNode>, window: MessageBounds, verifiedHeaderBottom: Int? = null): ConversationHeader? {
    val headerBottom = maxOf(window.top + window.height / 3, verifiedHeaderBottom ?: window.top)
    fun toolbar(node: MessageNode) = nodes.lastOrNull {
        node.path.isBelow(it.path) && (it.role == "Toolbar" || it.resourceWords.any(TOOLBAR_RESOURCES::contains))
    }
    val candidates = nodes.filter { node ->
        node.eligible && !node.editable && node.text.isNotBlank() && node.text.length <= 150 &&
            window.contains(node.bounds) && node.bounds.bottom <= headerBottom &&
            nodes.none { it.collection && node.path.isBelow(it.path) } &&
            node.resourceWords.none(HEADER_STATUS_RESOURCES::contains) &&
            (node.heading || node.resourceWords.any(HEADER_RESOURCES::contains) ||
                (node.role == "TextView" && node.resourceWords.containsAll(listOf("contact", "name"))) ||
                toolbar(node) != null)
    }
    val title = candidates.filterNot { isFullIdentifier(it.text) }.singleOrNull()
        ?: candidates.singleOrNull()?.takeIf {
            // Unsaved contacts can display their full address as the conversation title.
            isFullIdentifier(it.text) && (it.heading || it.resourceWords.any(HEADER_RESOURCES::contains)) &&
                (it.text.trim().startsWith("+") || '@' in it.text)
        } ?: return null
    val titleArea = toolbar(title)
    if (nodes.any { candidate ->
        candidate.eligible && (if (titleArea != null) candidate == titleArea || candidate.path.isBelow(titleArea.path)
            else window.contains(candidate.bounds) && candidate.bounds.bottom <= headerBottom) &&
            isGroupLabel(candidate)
    }) return null
    val identifiers = candidates.filter { isFullIdentifier(it.text) }
    if (identifiers.size > 1) return null
    val identifier = identifiers.singleOrNull()
    if (identifier != null && identifier.path.dropLast(1) != title.path.dropLast(1) &&
        (toolbar(identifier) == null || toolbar(identifier) != toolbar(title))
    ) return null
    return ConversationHeader(title, identifier)
}

private fun isGroupLabel(node: MessageNode): Boolean =
    ("group" in node.resourceWords && node.resourceWords.any(GROUP_RESOURCES::contains)) ||
        sequenceOf(node.label, node.text).any { semanticLabel(it) in GROUP_LABELS }

internal fun uniqueSearchResult(
    nodes: List<MessageNode>, queryField: MessageNode, selected: MessageNode,
): MessageNode? {
    if (!queryField.searchField || queryField.text.isBlank() || !selected.clickable || !selected.eligible) return null
    val collection = nodes.lastOrNull { it.collection && selected.path.isBelow(it.path) } ?: return null
    if (collection.scrollable || !collection.eligible) return null
    val query = accessibleSearchQuery(queryField.text)
    if (query.isBlank()) return null
    val exactNames = nodes.filter { node ->
        node.eligible && !node.editable && sequenceOf(node.text, node.label).any { canonicalIdentity(it) == query }
    }
    val name = exactNames.singleOrNull() ?: return null
    return name.takeIf {
        (it.path == selected.path || it.path.isBelow(selected.path)) &&
            nodes.none { candidate -> candidate.clickable && candidate.path.isBelow(selected.path) &&
                (candidate.path == it.path || it.path.isBelow(candidate.path)) }
    }
}

// Native editable views can expose a leading zero-width caret marker in their accessibility text.
// This only normalizes the observed search query, never a recipient name, address, or draft.
internal fun accessibleSearchQuery(observed: String): String = canonicalIdentity(observed.removePrefix("\u200B"))

internal fun requestedRecipient(identity: String, originalCommand: String, draft: String): Boolean {
    val canonical = canonicalIdentity(identity)
    if (canonical.isBlank() || canonical == canonicalIdentity(draft) || hasHiddenControls(identity, false)) return false
    if (isFullIdentifier(identity) || canonical.count(Char::isLetter) < 2) return false
    return wholeIdentity(canonical).containsMatchIn(commandWithoutDraft(originalCommand, draft))
}

internal fun requestedRecipientAddresses(originalCommand: String, draft: String): Set<String> {
    val command = QUOTED_CONTENT.replace(commandWithoutDraft(originalCommand, draft), " ")
    return (PHONE_IN_COMMAND.findAll(command) + HANDLE_IN_COMMAND.findAll(command))
        .map { canonicalIdentity(it.value.trimEnd('.')) }.filter(::isFullIdentifier).toSet()
}

private fun commandWithoutDraft(originalCommand: String, draft: String): String {
    val command = canonicalIdentity(originalCommand)
    val normalizedDraft = canonicalIdentity(draft)
    return if (normalizedDraft.isEmpty()) command else wholeIdentity(normalizedDraft).replace(command, " ")
}

internal fun canonicalIdentity(value: String): String {
    val trimmed = Normalizer.normalize(value.trim(), Normalizer.Form.NFC)
    if (PHONE_FORMAT.matches(trimmed)) {
        val digits = trimmed.filter { it in '0'..'9' }
        if (digits.length in 8..15) return digits
    }
    val ascii = trimmed.lowercase(Locale.ROOT)
    if (HANDLE_FORMAT.matches(ascii)) return ascii
    return trimmed.lowercase(TURKISH).replace(SPACE_RUN, " ")
}

internal fun isFullIdentifier(value: String): Boolean {
    val canonical = canonicalIdentity(value)
    return canonical.length in 8..15 && canonical.all { it in '0'..'9' } || HANDLE_FORMAT.matches(canonical)
}

/** Before dispatch, reserve matching bubbles even when their receipt is still pending. */
internal fun outgoingMessageCount(nodes: List<MessageNode>, text: String, includePending: Boolean = false): Int {
    val outgoing = nodes.filter {
        it.eligible && ("outgoing" in it.resourceWords || it.resourceWords.containsAll(listOf("message", "sent")) ||
            semanticLabel(it.label) in OUTGOING_LABELS)
    }
    val receipts = nodes.filter { node ->
        node.eligible && !node.editable && node.role in RECEIPT_ROLES &&
            node.resourceWords.any(RECEIPT_RESOURCES::contains) &&
            sequenceOf(node.label, node.text).any { semanticLabel(it) in SENT_RECEIPT_LABELS }
    }
    return nodes.asSequence().filter { it.eligible && !it.editable && it.text == text }.mapNotNull { node ->
        if (nodes.any { ancestor ->
                (ancestor.path == node.path || node.path.isBelow(ancestor.path)) &&
                    ancestor.resourceWords.any(EXCLUDED_MESSAGE_CONTENT::contains)
            }) return@mapNotNull null
        outgoing.lastOrNull { node.path == it.path || node.path.isBelow(it.path) }?.path ?: run {
            if (!node.resourceWords.containsAll(listOf("message", "text")) && "body" !in node.resourceWords) return@run null
            val bubble = nodes.lastOrNull { candidate ->
                candidate.eligible && !candidate.collection && "incoming" !in candidate.resourceWords &&
                    node.path.isBelow(candidate.path) && candidate.bounds.contains(node.bounds) &&
                    ("bubble" in candidate.resourceWords || ("row" in candidate.resourceWords &&
                        candidate.resourceWords.any(MESSAGE_ROW_RESOURCES::contains)))
            } ?: return@run null
            // A receipt only supports the exact message inside its own visible bubble.
            bubble.path.takeIf { includePending || receipts.any { receipt ->
                receipt.path.isBelow(bubble.path) && bubble.bounds.contains(receipt.bounds) &&
                    !receipt.path.isBelow(node.path) && receipt.bounds.top >= node.bounds.top
            } }
        }
    }.distinct().count()
}

internal fun hasHiddenControls(value: String, allowMultiline: Boolean): Boolean = value.any {
    it in BIDI_CONTROLS || (it.isISOControl() && (!allowMultiline || it !in PRINTABLE_WHITESPACE))
}

internal fun List<Int>.isBelow(parent: List<Int>): Boolean = size > parent.size && take(parent.size) == parent

private fun wholeIdentity(value: String) = Regex("(?<![\\p{L}\\p{N}])${Regex.escape(value)}(?![\\p{L}\\p{N}])")

private fun semanticLabel(value: String) =
    Normalizer.normalize(value.trim(), Normalizer.Form.NFC).lowercase(Locale.ROOT)
        .replace("i\u0307", "i").replace(SPACE_RUN, " ")

private val TURKISH = Locale.forLanguageTag("tr")
private val CAMEL_BOUNDARY = Regex("(?<=[a-z])(?=[A-Z])")
private val SPACE_RUN = Regex("\\s+")
private val PHONE_FORMAT = Regex("""\+?[0-9().\p{Zs}-]{8,24}""")
private val HANDLE_FORMAT = Regex("""(?:[a-z0-9_.+-]+)?@[a-z0-9_][a-z0-9_.-]{2,}""")
private val PHONE_IN_COMMAND = Regex("""(?<![\p{L}\p{N}@.])\+[1-9][0-9().\p{Zs}-]{6,22}[0-9](?![\p{L}\p{N}])""")
private val HANDLE_IN_COMMAND = Regex("""(?<![\p{L}\p{N}._@])(?:[a-z0-9_.+-]+)?@[a-z0-9_][a-z0-9_.-]{2,}(?![\p{L}\p{N}@])""")
private val QUOTED_CONTENT = Regex(""""[^"\n]*"|“[^”\n]*”|‘[^’\n]*’|(?<![\p{L}\p{N}])'[^'\n]*'(?![\p{L}\p{N}])""")
private val SEARCH_LABELS = setOf("ara", "search")
private val COMPOSER_LABELS = setOf("mesaj", "message", "type a message", "mesaj yaz", "mesaj yazın")
private val COMPOSER_RESOURCES = setOf("message", "composer", "compose", "entry")
private val HEADER_RESOURCES = setOf("title", "recipient", "participant")
private val HEADER_STATUS_RESOURCES = setOf("status", "subtitle", "count", "timestamp", "unread", "typing")
private val TOOLBAR_RESOURCES = setOf("toolbar", "header", "actionbar")
private val PROFILE_RESOURCES = setOf("contact", "profile", "person", "participant")
private val PROFILE_NAME_RESOURCES = setOf("title", "name", "recipient")
private val PHONE_FIELD_LABELS = setOf("phone number", "mobile number", "telefon numarası", "cep telefonu numarası")
private val BUTTON_ROLES = setOf("Button", "ImageButton")
private val SEND_LABELS = setOf("send", "send message", "gönder", "mesaj gönder")
private val SEND_RESOURCES = setOf(
    listOf("send"), listOf("send", "button"), listOf("button", "send"),
    listOf("send", "message"), listOf("message", "send"), listOf("send", "message", "button"),
)
private val OUTGOING_LABELS = setOf("outgoing message", "sent message", "giden mesaj", "gönderilen mesaj")
private val MESSAGE_ROW_RESOURCES = setOf("message", "conversation", "chat")
private val EXCLUDED_MESSAGE_CONTENT = setOf("incoming", "quoted", "quote", "preview", "reaction")
private val RECEIPT_ROLES = setOf("ImageView", "TextView", "View")
private val RECEIPT_RESOURCES = setOf("status", "receipt", "delivery")
private val SENT_RECEIPT_LABELS = setOf(
    "sent", "delivered", "read", "message sent", "message delivered", "message read",
    "gönderildi", "teslim edildi", "okundu", "mesaj gönderildi", "mesaj teslim edildi", "mesaj okundu",
)
private val GROUP_LABELS = setOf("group chat", "group conversation", "grup sohbeti", "grup üyeleri")
private val GROUP_RESOURCES = setOf("participants", "members", "title", "name", "avatar")
private val BIDI_CONTROLS = setOf('\u061c', '\u200e', '\u200f', '\u202a', '\u202b', '\u202c', '\u202d', '\u202e', '\u2066',
    '\u2067', '\u2068', '\u2069')
private val PRINTABLE_WHITESPACE = setOf('\n', '\r', '\t')
