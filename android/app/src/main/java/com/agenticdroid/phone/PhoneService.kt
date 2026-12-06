package com.agenticdroid.phone

import com.agenticdroid.ui.YarenMarkDrawable
import com.agenticdroid.ui.YarenMood
import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Region
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import com.agenticdroid.BuildConfig
import com.agenticdroid.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.math.roundToInt

class MessageApproval internal constructor(
    val appPackage: String,
    val recipient: String,
    val recipientDetails: String?,
    val text: String,
    val expiresAtElapsedMs: Long,
)

class MessageProposal internal constructor(val approval: MessageApproval?, val result: JSONObject)

internal data class ScopedMessageView(
    val observation: JSONObject,
    val recipientId: String? = null,
    val profileClickId: String? = null,
    val composerId: String? = null,
    val sendId: String? = null,
    val inProfile: Boolean = false,
)

internal enum class AppSourceRejection {
    INVALID_REFERENCE, TREE_NOT_SENT, TREE_NO_LONGER_CURRENT, SAME_PACKAGE, SERIALIZED_TEXT_MISSING,
    SERVICE_OBSERVATION_MISSING, SERVICE_OBSERVATION_CHANGED, SERVICE_TREE_MISSING, SOURCE_NODE_MISSING,
    TEXT_NOT_EXACT, WINDOW_UNAVAILABLE, WINDOW_PROTECTED, WINDOW_NOT_FOCUSED, WINDOW_ID_CHANGED,
    WINDOW_PACKAGE_CHANGED, WINDOW_BOUNDS_CHANGED, WINDOW_DISPLAY_CHANGED, WINDOW_CONFIGURATION_CHANGED,
    CURRENT_NODE_MISSING, NODE_RESTRICTED, NODE_NOT_VISIBLE,
    NODE_SIGNATURE_CHANGED, NODE_OUTSIDE_WINDOW, NODE_OBSCURED,
}

class PhoneService : AccessibilityService() {
    internal class Binding(val service: PhoneService)

    companion object {
        @Volatile
        internal var binding: Binding? = null
            private set
        val instance: PhoneService? get() = binding?.service
    }

    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private var revision = 0L
    private var latest: Observation? = null
    private var stopButton: Button? = null
    private var edgeShortcut: AssistantEdgeShortcut? = null
    private var searchInput: SearchInput? = null
    private var selectedRecipient: SelectedRecipient? = null
    private var recipientProfile: RecipientProfileVisit? = null
    private var expectedClick: ExpectedClick? = null
    private var recipientRouteFailure = "message_search_required"
    private var pendingMessage: PendingMessage? = null
    private var attemptedTask: String? = null
    private class ReviewedClick(
        val task: String, val surface: WindowState, val button: ScreenNode, val anchors: List<ScreenNode>, val expiresAt: Long,
    )
    private var reviewedClick: ReviewedClick? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        binding = Binding(this)
        if (edgeShortcut == null) {
            edgeShortcut = AssistantEdgeShortcut(this) { stopButton != null }.also { it.attach() }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        edgeShortcut?.apply { hide(); refresh() }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearConnection()
        return super.onUnbind(intent)
    }

    private fun clearConnection() {
        if (instance === this) binding = null
        releaseEdgeShortcut()
        hideStop()
        clearMessageState()
        latest = null
    }

    private fun releaseEdgeShortcut() {
        edgeShortcut?.close()
        edgeShortcut = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        revision++
        val eventPackage = event.packageName?.toString()
        if (eventPackage == packageName) return
        reviewedClick?.let { review ->
            when (event.eventType) {
                AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED ->
                    if (isApplicationEvent(event)) reviewedClick = null
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                    val active = rootInActiveWindow
                    if (active != null && active.packageName != packageName &&
                        windows.any { it.id == active.windowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION } &&
                        (active.packageName?.toString() != review.surface.appPackage || active.windowId != review.surface.windowId)
                    ) reviewedClick = null
                }
            }
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                if (ignoreBankEvent(eventPackage)) return
                if (isApplicationEvent(event)) invalidateMessageApproval("application_interaction")
                val expected = expectedClick
                expectedClick = null
                val source = if (expected != null) event.source else null
                val expectedEvent = event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && expected != null &&
                    expected.expiresAt >= SystemClock.elapsedRealtime() && when {
                        source != null -> source == expected.info
                        else -> expected.detachedCandidate?.matches(
                            windowId = event.windowId,
                            appPackage = event.packageName?.toString(),
                            className = event.className?.toString(),
                            eventAt = event.eventTime,
                            labels = event.text.map(CharSequence::toString).filter(String::isNotBlank).ifEmpty {
                                listOfNotNull(event.contentDescription?.toString())
                            },
                        ) == true
                    }
                if (!expectedEvent) {
                    if (searchInput != null || selectedRecipient != null) {
                        recipientRouteFailure = if (expected != null && source == null) {
                            "message_search_click_source_unavailable"
                        } else "message_search_route_interrupted"
                    }
                    searchInput = null
                    selectedRecipient = null
                    if (recipientProfile != null && isApplicationEvent(event)) {
                        traceRecipientProfile("interrupted")
                        recipientProfile = null
                    }
                }
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                if (ignoreBankEvent(eventPackage)) return
                val pending = pendingMessage
                if (pending != null && pending.surface.ownsEvent(event)) {
                    val source = event.source
                    if (source == null || (source == pending.selection.composer.info && source.text?.toString() != pending.approval.text)) {
                        invalidateMessageApproval("conversation_text_changed")
                    }
                }
            }
            // Layout and scroll notifications can occur when resuming the same conversation.
            // The approved native target and its current bounds are checked again before dispatch.
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                val active = rootInActiveWindow
                val foreground = active?.packageName?.toString()
                if (ignoreBankEvent(foreground)) return
                val applicationWindow = active != null && windows.any {
                    it.id == active.windowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
                }
                if (foreground != null && foreground != packageName && applicationWindow) {
                    val pendingSurface = pendingMessage?.surface
                    if (pendingSurface != null && (foreground != pendingSurface.appPackage || active.windowId != pendingSurface.windowId)) {
                        invalidateMessageApproval("application_window_changed")
                    }
                    if (foreground != searchInput?.appPackage) searchInput = null
                    if (foreground != recipientProfile?.origin?.appPackage) recipientProfile = null
                    if (selectedRecipient != null && foreground != selectedRecipient?.appPackage) {
                        recipientRouteFailure = "message_search_foreground_changed"
                        selectedRecipient = null
                    }
                }
            }
        }
    }

    internal fun hasBankForeground(): Boolean =
        rootInActiveWindow?.packageName?.toString()?.let { BankAppPolicy.isBankApp(packageManager, it) } == true

    private fun ignoreBankEvent(appPackage: String?): Boolean {
        if (appPackage == null || BankAppPolicy.classify(packageManager, appPackage) == false) return false
        invalidateObservation()
        clearMessageState()
        return true
    }

    private fun isApplicationEvent(event: AccessibilityEvent): Boolean = windows.any {
        it.id == event.windowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
    }

    private fun invalidateMessageApproval(reason: String) {
        if (pendingMessage != null && BuildConfig.DEBUG) Log.d("AgenticDroid", "Message approval invalidated: $reason")
        pendingMessage = null
    }

    override fun onInterrupt() {
        stopButton?.performClick()
        clearMessageState()
        latest = null
    }

    override fun onDestroy() {
        clearConnection()
        screenshotExecutor.shutdown()
        super.onDestroy()
    }

    /** Call from the main thread. The overlay cannot take input focus from the current app. */
    fun showStop(onStop: () -> Unit) {
        hideStop()
        edgeShortcut?.hide()
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).roundToInt()
        val character = YarenMarkDrawable(resources, YarenMood.THINKING).apply {
            setBounds(0, 0, dp(23), dp(23))
        }
        val paper = GradientDrawable().apply {
            cornerRadius = dp(28).toFloat()
            setColor(0xfffefdfc.toInt())
            setStroke(dp(1), 0xffdad5d3.toInt())
        }
        val button = Button(this).apply {
            text = "Durdur"
            contentDescription = "Yaren görevini durdur"
            isAllCaps = false
            minHeight = dp(56)
            minWidth = dp(88)
            setTextColor(0xff181719.toInt())
            setPaddingRelative(dp(8), 0, dp(9), 0)
            compoundDrawablePadding = dp(4)
            setCompoundDrawablesRelative(character, null, null, null)
            background = RippleDrawable(ColorStateList.valueOf(0x24181719), paper, null)
            setOnClickListener {
                latest = null
                clearMessageState()
                onStop()
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setTitle(STOP_WINDOW_TITLE)
        }
        getSystemService(WindowManager::class.java).addView(button, params)
        stopButton = button
    }

    fun hideStop() {
        val attached = stopButton
        stopButton = null
        if (attached?.isAttachedToWindow == true) {
            getSystemService(WindowManager::class.java).removeViewImmediate(attached)
        }
        edgeShortcut?.refresh()
    }

    /** Clear route and approval evidence on task boundaries and explicit application handoffs. */
    fun clearMessageState() {
        reviewedClick = null
        searchInput = null
        selectedRecipient = null
        recipientProfile = null
        expectedClick = null
        pendingMessage = null
        recipientRouteFailure = "message_search_required"
    }

    fun invalidateObservation() {
        latest = null
    }

    // Local progress tracking uses the same visible tree for every observation mode.
    internal fun observedTreeHash(observationId: String): Int? = latest
        ?.takeIf { it.id == observationId }
        ?.state?.nodes?.asSequence()?.filter { it.isObservable }
        ?.fold(1) { hash, node -> 31 * hash + node.signature.hashCode() }

    internal fun appSourceRejection(observationId: String, nodeId: String, text: String): AppSourceRejection? {
        val observed = latest ?: return AppSourceRejection.SERVICE_OBSERVATION_MISSING
        if (observed.id != observationId) return AppSourceRejection.SERVICE_OBSERVATION_CHANGED
        if (!observed.hasTree) return AppSourceRejection.SERVICE_TREE_MISSING
        val source = observed.state
        val previous = source.nodeAt(nodeId) ?: return AppSourceRejection.SOURCE_NODE_MISSING
        if (!previous.isObservable) return AppSourceRejection.NODE_RESTRICTED
        if (previous.text != text) return AppSourceRejection.TEXT_NOT_EXACT
        val current = readWindow() ?: return AppSourceRejection.WINDOW_UNAVAILABLE
        if (current.blocked) return AppSourceRejection.WINDOW_PROTECTED
        if (!current.surface.focused) return AppSourceRejection.WINDOW_NOT_FOCUSED
        if (source.windowId != current.windowId) return AppSourceRejection.WINDOW_ID_CHANGED
        if (source.appPackage != current.appPackage) return AppSourceRejection.WINDOW_PACKAGE_CHANGED
        if (source.bounds != current.bounds) return AppSourceRejection.WINDOW_BOUNDS_CHANGED
        if (source.surface.displayId != current.surface.displayId) return AppSourceRejection.WINDOW_DISPLAY_CHANGED
        if (source.surface.configuration != current.surface.configuration) {
            return AppSourceRejection.WINDOW_CONFIGURATION_CHANGED
        }
        val originalSlot = current.nodes.firstOrNull { it.path == previous.path }
        val node = if (originalSlot?.signature == previous.signature || source.truncated || current.truncated ||
            previous.info.windowId != source.windowId || previous.identity.appPackage != source.appPackage
        ) originalSlot else {
            relocatedReadSource(previous, source.nodes, current.nodes, ScreenNode::path,
                ScreenNode::sameNativeNode, ScreenNode::sameReadSource) ?: originalSlot
        } ?: return AppSourceRejection.CURRENT_NODE_MISSING
        return when {
            !node.isObservable -> AppSourceRejection.NODE_RESTRICTED
            !node.info.isVisibleToUser -> AppSourceRejection.NODE_NOT_VISIBLE
            !node.sameReadSource(previous) -> AppSourceRejection.NODE_SIGNATURE_CHANGED
            node.bounds.isEmpty || !current.bounds.contains(node.bounds) -> AppSourceRejection.NODE_OUTSIDE_WINDOW
            current.occlusionOf(listOf(node.bounds)) != null -> AppSourceRejection.NODE_OBSCURED
            else -> null
        }
    }

    suspend fun observe(mode: String): JSONObject? = withContext(Dispatchers.Main.immediate) {
        require(mode in setOf("tree", "image", "both"))
        latest = null
        val state = readWindow() ?: return@withContext null
        if (state.bankApp) {
            clearMessageState()
            return@withContext JSONObject().put("id", JSONObject.NULL).put("reason", BankAppPolicy.REASON).apply {
                if (mode != "tree") markImageUnavailable(BankAppPolicy.REASON)
            }
        }
        trackRecipientProfile(state)
        trackConversation(state)
        if (state.blocked) {
            return@withContext observationJson(null, state).put("reason", "protected_surface").apply {
                if (mode != "tree") markImageUnavailable("protected_surface")
            }
        }

        val visualRevision = revision
        val capture = when {
            mode == "tree" -> null
            state.sensitive -> CaptureFailure.SENSITIVE_SURFACE
            state.truncated -> CaptureFailure.TRUNCATED_TREE
            else -> withTimeoutOrNull(2_000) { captureVisibleWindow(state, visualRevision) }
                ?: CaptureFailure.TIMEOUT
        }
        val image = (capture as? WindowImage)?.data

        if (capture == CaptureFailure.SCREEN_CHANGED ||
            (image != null && (visualRevision != revision || !sameSurface(state)))
        ) {
            return@withContext observationJson(null, state).put("reason", "screen_changed").apply {
                markImageUnavailable(CaptureFailure.SCREEN_CHANGED.reason)
            }
        }

        val observed = Observation(UUID.randomUUID().toString(), state, mode != "image", image != null, visualRevision)
        latest = observed
        observationJson(observed.id, state).apply {
            val profile = recipientProfile
            if (profile?.details != null && !profile.returning) {
                put("recipientEvidence", "profile_captured_return_to_conversation")
            }
            if (mode != "image") {
                val clickablePaths = state.nodes.mapIndexedNotNull { index, node ->
                    if (node.isObservable && AccessibilityNodeInfo.ACTION_CLICK in node.actionIds) node.path to index else null
                }.toMap()
                put("nodes", JSONArray().apply {
                    state.nodes.forEachIndexed { index, node ->
                        if (node.isObservable) {
                            val serialized = node.toJson(index, state.bounds)
                            val clickableAncestor = node.path.indices.reversed()
                                .firstNotNullOfOrNull { length -> clickablePaths[node.path.take(length)] }
                            clickableAncestor?.let { serialized.put("parentClickId", it.toString()) }
                            put(serialized)
                        }
                    }
                })
            }
            if (image != null) put("image", image)
            if (capture is CaptureFailure) markImageUnavailable(capture.reason)
            if (capture == CaptureFailure.SENSITIVE_SURFACE) {
                val androidMarked = state.nodes.any { it.androidSensitive }
                val digitShaped = state.nodes.any { it.privateIdentifier }
                put("imageSensitivitySource", when {
                    androidMarked && digitShaped -> "android_marked_node_and_digit_shaped_text"
                    androidMarked -> "android_marked_node"
                    digitShaped -> "digit_shaped_text"
                    else -> "protected_node"
                })
            }
        }
    }

    private fun videoWindow(app: String, unavailable: (String) -> Unit = {}): WindowState? {
        if (rootInActiveWindow?.packageName?.toString() != app) { unavailable("window_not_ready"); return null }
        val state = readWindow()
        if (state == null || state.appPackage != app) { unavailable("window_not_ready"); return null }
        state.messageSurfaceFailure()?.let { unavailable(it); return null }
        return state
    }

    private fun WindowState.videoTargets(name: String, unavailable: (String) -> Unit = {}): Pair<ScreenNode, ScreenNode>? {
        val evidence = videoCallControl(messageNodes(), bounds.asMessageBounds(), name, unavailable) ?: return null
        val title = nodes.singleOrNull { it.path == evidence.recipient.path } ?: return null
        val button = nodes.singleOrNull { it.path == evidence.button.path } ?: return null
        val targets = listOf(title.bounds, button.bounds)
        if (occlusionOf(targets) != null) {
            unavailable("video_target_obscured")
            moveOwnStopAway(targets)
            return null
        }
        return title to button
    }

    /** Move only Yaren's own stop button; callers must obtain a fresh unobstructed observation. */
    private fun moveOwnStopAway(targets: List<Rect>): Boolean {
        val stop = stopButton?.takeIf { it.isAttachedToWindow && it.width > 0 && it.height > 0 } ?: return false
        val location = IntArray(2).also(stop::getLocationOnScreen)
        val occupied = Rect(location[0], location[1], location[0] + stop.width, location[1] + stop.height)
        if (targets.none { Rect.intersects(occupied, it) }) return false
        val manager = getSystemService(WindowManager::class.java)
        val display = manager.currentWindowMetrics.bounds
        val params = stop.layoutParams as WindowManager.LayoutParams
        val alternate = listOf(Gravity.CENTER_VERTICAL or Gravity.END, Gravity.CENTER_VERTICAL or Gravity.START,
            Gravity.TOP or Gravity.END, Gravity.BOTTOM or Gravity.START).firstOrNull { gravity ->
            if (gravity == params.gravity) return@firstOrNull false
            val bounds = Rect()
            Gravity.apply(gravity, stop.width, stop.height, display, bounds, stop.layoutDirection)
            targets.none { Rect.intersects(bounds, it) }
        } ?: return false
        params.gravity = alternate
        manager.updateViewLayout(stop, params)
        return true
    }

    private fun bindReviewedClick(
        task: String, window: WindowState, button: ScreenNode, anchors: List<ScreenNode>, expiresAt: Long,
    ) = ReviewedClick(task, window, button, anchors, expiresAt).also { reviewedClick = it }

    private enum class ClickDispatch { ACCEPTED, STALE, REJECTED, UNCERTAIN }

    /** Runs synchronously on main after the operation has rechecked its own recipient/content evidence. */
    private suspend fun pressReviewedClick(
        review: ReviewedClick, current: WindowState, button: ScreenNode, anchors: List<ScreenNode>, authorized: () -> Boolean,
    ): ClickDispatch {
        if (reviewedClick !== review) return ClickDispatch.STALE
        reviewedClick = null
        if (attemptedTask == review.task || SystemClock.elapsedRealtime() >= review.expiresAt ||
            !review.surface.sameApprovedWindow(current) || current.messageSurfaceFailure() != null ||
            !button.sameApprovedTarget(review.button) || !button.info.isClickable || !button.info.isEnabled ||
            button.sensitive || anchors.size != review.anchors.size ||
            anchors.indices.any { !anchors[it].sameApprovedTarget(review.anchors[it]) }
        ) return ClickDispatch.STALE
        val controls = anchors + button
        if (controls.any { !it.info.isVisibleToUser || it.info.windowId != current.windowId ||
                it.identity.appPackage != current.appPackage || !current.bounds.contains(it.bounds) } ||
            current.occlusionOf(controls.map { it.bounds }) != null) return ClickDispatch.STALE
        coroutineContext.ensureActive()
        if (!authorized()) return ClickDispatch.STALE
        attemptedTask = review.task
        latest = null
        clearMessageState()
        return try {
            if (button.info.performAction(AccessibilityNodeInfo.ACTION_CLICK)) ClickDispatch.ACCEPTED else ClickDispatch.REJECTED
        } catch (_: RuntimeException) { ClickDispatch.UNCERTAIN }
    }

    /** The controller obtained an exact contact route or this task selected the recipient locally. */
    internal fun prepareVideoCall(
        taskId: String, app: String, recipient: LocalContactResolution.Unique, openedByAddress: Boolean,
        unavailable: (String) -> Unit = {},
    ): PreparedVideoCall? {
        val state = videoWindow(app, unavailable) ?: return null
        val (title, button) = state.videoTargets(recipient.displayName, unavailable) ?: return null
        if (!openedByAddress && selectedRecipient?.let {
                it.taskId == taskId && it.appPackage == app && it.conversationWindow == state.windowId &&
                    it.header == title.identity && it.expiresAt >= SystemClock.elapsedRealtime()
            } != true) return null
        val review = bindReviewedClick(taskId, state, button, listOf(title), deadlineAfter(30_000L))
        return PreparedVideoCall { canDispatch ->
            // The approval panel is dismissing. Wait for the reviewed application to regain focus.
            val returned = withTimeoutOrNull(2_500) {
                while (canDispatch() && reviewedClick === review && videoWindow(app) == null) delay(60)
                true
            } == true
            if (!canDispatch()) return@PreparedVideoCall VideoCallDispatch.CANCELLED
            val current = if (returned) videoWindow(app) else null
            if (current == null) return@PreparedVideoCall VideoCallDispatch.UNAVAILABLE
            val (currentTitle, currentButton) = current.videoTargets(recipient.displayName)
                ?: return@PreparedVideoCall VideoCallDispatch.UNAVAILABLE
            when (pressReviewedClick(review, current, currentButton, listOf(currentTitle), canDispatch)) {
                ClickDispatch.STALE -> return@PreparedVideoCall VideoCallDispatch.UNAVAILABLE
                ClickDispatch.REJECTED, ClickDispatch.UNCERTAIN -> return@PreparedVideoCall VideoCallDispatch.UNCERTAIN
                ClickDispatch.ACCEPTED -> Unit
            }
            val visible = withTimeoutOrNull(3_000) {
                while (videoWindow(app)?.let { visibleVideoCall(it.messageNodes(), recipient.displayName) } != true) delay(130)
                true
            } == true
            if (visible) VideoCallDispatch.CALL_SCREEN else VideoCallDispatch.REQUESTED
        }
    }

    internal fun scopedMessageView(
        observationId: String, recipient: String, draft: String, publishedRecipient: String = recipient,
    ): ScopedMessageView? {
        fun validName(name: String) = name.isNotBlank() && name.length <= 150 && name.any(Char::isLetter) &&
            '@' !in name && name.count(Char::isDigit) < 8 && !hasHiddenControls(name, false)
        if (!validName(recipient) || !validName(publishedRecipient) || draft.isBlank() || draft.length > 2_000 ||
            hasHiddenControls(draft, allowMultiline = true)) return null
        val state = latest?.takeIf { it.hasTree && !it.hasImage && it.id == observationId }?.state ?: return null
        if (state.messageSurfaceFailure() != null) return null
        val nodes = state.messageNodes()
        val window = state.bounds.asMessageBounds()
        val projectedNodes = JSONArray()
        val projection = observationJson(observationId, state).put("availableModes", JSONArray(listOf("tree")))
            .put("nodes", projectedNodes)
        // Serialize only fixed role/action labels and values the user already supplied.
        fun add(path: List<Int>, role: String, label: String, text: String = "", action: String? = null): String? {
            val index = state.nodes.indexOfFirst { it.path == path && it.isObservable }
            val node = state.nodes.getOrNull(index) ?: return null
            if (!node.info.isVisibleToUser || !state.bounds.contains(node.bounds) ||
                state.occlusionOf(listOf(node.bounds)) != null
            ) return null
            val id = index.toString()
            projectedNodes.put(JSONObject().put("id", id).put("role", role).put("enabled", node.info.isEnabled)
                .put("label", label).put("text", text).put("actions", JSONArray(listOfNotNull(action))))
            return id
        }

        val visit = recipientProfile
        if (visit?.details != null && !visit.returning && visit.origin.name == recipient &&
            visit.origin.appPackage == state.appPackage && visit.expiresAt >= SystemClock.elapsedRealtime() &&
            profileDetails(state, recipient) == visit.details
        ) {
            val title = contactProfile(nodes, recipient)?.title ?: return null
            add(title.path, "TextView", "Kişi profili", publishedRecipient) ?: return null
            projection.put("recipientEvidence", "profile_captured_return_to_conversation")
            return ScopedMessageView(projection, inProfile = true)
        }

        val anchors = scopedConversationAnchors(nodes, window, recipient, draft, publishedRecipient) ?: return null
        val titleAction = "click".takeIf { anchors.profile == anchors.title }
        val recipientId = add(anchors.title, "TextView", "Sohbet alıcısı", anchors.publishedTitle, titleAction) ?: return null
        val profileClickId = if (titleAction != null) recipientId else {
            anchors.profile?.let { add(it, "Button", "Alıcı ayrıntılarını aç", action = "click") }
                ?.also { projectedNodes.getJSONObject(0).put("parentClickId", it) }
        }
        val composerId = add(anchors.composer, "EditText", "Mesaj", if (anchors.hasDraft) draft else "", "set_text")
            ?: return null
        val sendId = anchors.send?.let { add(it, "Button", "Gönder") }
        return ScopedMessageView(projection, recipientId, profileClickId, composerId, sendId)
    }

    suspend fun execute(observationId: String, action: JSONObject, taskId: String? = null): JSONObject =
        withContext(Dispatchers.Main.immediate) {
            if (hasBankForeground()) return@withContext result(false, BankAppPolicy.REASON)
            val observation = latest?.takeIf { it.id == observationId }
                ?: return@withContext interactionDenied("stale_observation", InteractionRecovery.OBSERVE_CURRENT_SURFACE)
            val current = readWindow()
                ?: return@withContext interactionDenied("window_unavailable", InteractionRecovery.OBSERVE_CURRENT_SURFACE)
            if (current.bankApp) return@withContext result(false, BankAppPolicy.REASON)
            if (observation.state.windowId != current.windowId || observation.state.appPackage != current.appPackage) {
                return@withContext interactionDenied("window_changed", InteractionRecovery.OBSERVE_CURRENT_SURFACE)
            }
            if (current.blocked) return@withContext interactionDenied("protected_surface", InteractionRecovery.BLOCKED)
            val type = action.optString("type")
            val globalAction = when (type) {
                "back" -> GLOBAL_ACTION_BACK
                "home" -> GLOBAL_ACTION_HOME
                "recents" -> GLOBAL_ACTION_RECENTS
                else -> null
            }
            if (globalAction != null) {
                if (systemActions.none { it.id == globalAction }) {
                    return@withContext result(false, "global_action_unavailable")
                }
                coroutineContext.ensureActive()
                latest = null
                val returningProfile = if (type == "back") profileReturn(current, taskId) else null
                clearMessageState()
                val accepted = performGlobalAction(globalAction)
                if (accepted && returningProfile != null) {
                    recipientProfile = returningProfile
                    traceRecipientProfile("return_requested")
                }
                return@withContext result(accepted, if (accepted) type else "action_rejected")
            }

            val tap = if (type == "tap") observation.state.tapPoint(action) else null
            val previous = if (type == "tap") {
                if (!observation.hasImage || revision != observation.revision || observation.state.bounds != current.bounds) {
                    return@withContext interactionDenied("stale_visual_target", InteractionRecovery.OBSERVE_CURRENT_SURFACE)
                }
                tap?.let { visualTarget(observation.state, it) }
            } else {
                observation.state.nodes.getOrNull(action.optInt("nodeId", -1))
            } ?: return@withContext interactionDenied("target_unverified", InteractionRecovery.OBSERVE_LABELED_CONTROLS)

            val node = current.nodes.firstOrNull { it.path == previous.path }
            if (node == null || node.signature != previous.signature) {
                return@withContext interactionDenied("target_changed", InteractionRecovery.OBSERVE_CURRENT_SURFACE)
            }
            if (node.sensitive || !node.info.isEnabled) {
                return@withContext interactionDenied("target_restricted", InteractionRecovery.BLOCKED)
            }
            if (type in setOf("click", "tap", "long_press") && isBankLauncherTarget(current, node)) {
                latest = null
                return@withContext result(false, BankAppPolicy.REASON)
            }
            val activationPoint = when (type) {
                "tap" -> tap
                "click", "long_press" -> Point(node.bounds.centerX(), node.bounds.centerY())
                else -> null
            }
            if (type != "show_on_screen" && current.isCovered(node.bounds, activationPoint)) {
                moveOwnStopAway(listOf(node.bounds))
                return@withContext interactionDenied("target_obscured", InteractionRecovery.OBSERVE_CURRENT_SURFACE)
            }
            if (type in setOf("click", "tap") &&
                node.info.rangeInfo != null &&
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id in node.actionIds
            ) {
                return@withContext result(false, "use_native_range_action")
            }
            val nativeAction = nativeAction(type, action, node)
                ?: return@withContext result(false, "unsupported_action")
            if (nativeAction.id !in node.actionIds) return@withContext result(false, "unsupported_action")
            val clockControls = current.nodes.filter { candidate ->
                (candidate.path == node.path || candidate.path.isBelow(node.path)) && !candidate.sensitive &&
                    candidate.isClockCommit(type)
            }
            if (clockControls.isNotEmpty() && NativeClock.handlesClockActions(this@PhoneService, current.appPackage)) {
                return@withContext interactionDenied("clock_approval_required", clockRecovery(type, current, node, clockControls))
            }
            val handoff = node.interactionHandoffReason(type, current)
            if (handoff != null) {
                val needsApproval = type in setOf("click", "tap") && node.messageNode(current).sendControl
                if (BuildConfig.DEBUG) Log.d("AgenticDroid", "Interaction handoff: ${handoff.wireValue}")
                val evidence = if (type in setOf("click", "tap")) recoveryEvidence(current, node, handoff) else null
                return@withContext interactionDenied(
                    if (needsApproval) "message_approval_required" else "user_action_required",
                    interactionRecovery(type, handoff, evidence),
                ).put("handoff_category", handoff.wireValue)
            }

            coroutineContext.ensureActive()
            val click = type == "click" || type == "tap"
            val candidate = if (click) searchCandidate(taskId, current, node) else null
            val returningProfile = if (click) profileReturn(current, taskId) else null
            val profile = if (taskId != null && click) {
                profileVisitOrigin(current, node)?.let { RecipientProfileVisit(taskId, it, deadlineAfter(MESSAGE_APPROVAL_TTL)) }
            } else null
            latest = null
            pendingMessage = null
            val dispatchedAt = SystemClock.uptimeMillis()
            val accepted = node.info.performAction(nativeAction.id, nativeAction.args)
            if (accepted) {
                trackInteraction(taskId, current, node, type, action, candidate, dispatchedAt)
                val visit = returningProfile ?: profile
                if (visit != null) {
                    recipientProfile = visit
                    traceRecipientProfile(if (returningProfile == null) "recipient_selected" else "return_requested")
                    val originClick = CandidateClick(current.windowId, current.appPackage,
                        node.info.className?.toString().orEmpty(), dispatchedAt,
                        if (returningProfile != null) node.controlLabel() else visit.origin.name)
                    expectedClick = ExpectedClick(node.info, deadlineAfter(1_500), originClick)
                } else if (recipientProfile?.let { it.taskId == taskId && it.returning &&
                        it.origin.composer.sameNativeSource(node.identity) && type in setOf("click", "tap", "set_text")
                    } != true) {
                    recipientProfile = null
                }
            }
            result(accepted, if (accepted) type else "action_rejected")
        }

    private fun isBankLauncherTarget(state: WindowState, node: ScreenNode): Boolean {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val packages = packageManager
        val flags = PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
        if (packages.queryIntentActivities(home, flags).none { it.activityInfo.packageName == state.appPackage }) return false

        val labels = state.nodes.asSequence()
            .filter { !it.sensitive && (it.path == node.path || it.path.isBelow(node.path)) }
            .flatMap { sequenceOf(it.controlLabel(), it.text) }.filter(String::isNotBlank).toList()
        if (labels.isEmpty()) return false
        val launchers = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val bankLabels = packages.queryIntentActivities(launchers, PackageManager.ResolveInfoFlags.of(0))
            .filter { BankAppPolicy.isBankActivity(packages, it) }
            .map { it.loadLabel(packages).toString() }
        return BankAppPolicy.isLauncherIcon(labels, bankLabels)
    }

    private fun recoveryEvidence(state: WindowState, target: ScreenNode, handoff: InteractionHandoffReason): InteractionRecovery? {
        if (state.messageSurfaceFailure() != null) return null
        val nodes = state.messageNodes()
        val window = state.bounds.asMessageBounds()
        val header = conversationHeader(nodes, window) ?: return null
        if (handoff == InteractionHandoffReason.MESSAGE_CONTROL) {
            val send = nodes.singleOrNull { it.sendControl } ?: return null
            if (send.path != target.path && !send.path.isBelow(target.path)) return null
            val composer = nodes.singleOrNull { it.composer } ?: return null
            val selection = MessageSelection(
                state.nodes.single { it.path == send.path },
                state.nodes.single { it.path == header.title.path },
                state.nodes.single { it.path == composer.path },
                header.identifier?.let { id -> state.nodes.single { it.path == id.path } },
            )
            return InteractionRecovery.SEND_MESSAGE.takeIf { inspectMessage(state, selection).selection != null }
        }
        val video = videoCallControl(nodes, window, header.title.text) ?: return null
        if (video.button.path != target.path || state.occlusionOf(listOf(
                state.nodes.single { it.path == video.recipient.path }.bounds, target.bounds,
            )) != null
        ) return null
        return InteractionRecovery.VIDEO_CALL
    }

    private fun clockRecovery(
        type: String, state: WindowState, target: ScreenNode, controls: List<ScreenNode>,
    ): InteractionRecovery {
        val observe = InteractionRecovery.OBSERVE_LABELED_CONTROLS
        if (type !in setOf("click", "tap") || state.messageSurfaceFailure() != null) return observe
        fun visible(node: ScreenNode): Boolean = !node.sensitive && !node.info.isEditable &&
            node.info.isVisibleToUser && state.bounds.contains(node.bounds) && state.occlusionOf(listOf(node.bounds)) == null

        val targetLabels = controls.filter { candidate ->
            visible(candidate) && (candidate.path == target.path || state.nodes.none { intermediate ->
                intermediate.path.isBelow(target.path) && (intermediate.path == candidate.path ||
                    candidate.path.isBelow(intermediate.path)) && AccessibilityNodeInfo.ACTION_CLICK in intermediate.actionIds
            })
        }.flatMap { listOf(it.text, it.label) }.filter(String::isNotBlank)
        if (targetLabels.isEmpty()) return observe
        val context = state.nodes.filter { (it.info.isHeading || it.info.isSelected) && visible(it) }
            .flatMap { listOf(it.text, it.label) }
        val recovery = clockInteractionRecovery(targetLabels, context)
        val operation = when (recovery) {
            InteractionRecovery.SET_ALARM -> NativeClock.Operation.ALARM
            InteractionRecovery.SET_TIMER -> NativeClock.Operation.TIMER
            else -> return recovery
        }
        return if (NativeClock.handlesClockActions(this, state.appPackage, operation)) recovery else observe
    }

    suspend fun proposeMessage(
        taskId: String,
        originalCommand: String,
        observationId: String,
        controlId: String,
        recipientId: String,
        contentId: String,
    ): MessageProposal = withContext(Dispatchers.Main.immediate) {
        pendingMessage = null
        if (attemptedTask == taskId) return@withContext failedProposal("message_already_attempted")
        val observation = latest?.takeIf { it.id == observationId && it.hasTree }
            ?: return@withContext failedProposal("stale_observation")
        val observed = observation.state
        val control = observed.nodeAt(controlId)?.takeIf { it.isObservable }
            ?: return@withContext failedProposal("message_control_unverified")
        val recipient = observed.nodeAt(recipientId)?.takeIf { it.isObservable }
            ?: return@withContext failedProposal("message_recipient_unverified")
        val composer = observed.nodeAt(contentId)?.takeIf { it.isObservable }
            ?: return@withContext failedProposal("message_content_unverified")
        val selection = MessageSelection(control, recipient, composer, observed.conversationIdentifier())
        val current = readWindow() ?: return@withContext failedProposal("window_unavailable")
        if (!observed.sameCommitWindow(current)) return@withContext failedProposal("message_surface_changed")
        val inspection = inspectMessage(current, selection)
        var evidence = inspection.selection ?: return@withContext failedProposal(inspection.reason)
        val identity = evidence.recipient.text
        val body = evidence.composer.text
        var details = evidence.identifier?.text
        var surface = current
        var verifiedProfile: RecipientProfileVisit? = null
        val nameRequested = requestedRecipient(identity, originalCommand, body)
        val addresses = requestedRecipientAddresses(originalCommand, body)
        trackConversation(current)
        val route = selectedRecipient
        val searchVerified = addresses.isEmpty() && nameRequested && route?.taskId == taskId &&
            route.conversationWindow == current.windowId && route.header == evidence.recipient.identity
        val visibleAddressVerified = addresses.isNotEmpty() && details != null &&
            addresses.singleOrNull() == canonicalIdentity(details)
        if (!searchVerified && !visibleAddressVerified) {
            if (addresses.isEmpty() && !nameRequested) return@withContext failedProposal("message_recipient_not_in_request")
            if (details != null && addresses.isNotEmpty()) {
                return@withContext failedProposal("message_recipient_address_unverified")
            }
            val visit = recipientProfile?.takeIf {
                it.taskId == taskId && it.returning && it.details != null &&
                    it.expiresAt >= SystemClock.elapsedRealtime() && it.origin.matches(current)
            } ?: return@withContext failedProposal(if (addresses.isEmpty()) recipientRouteFailure else "message_recipient_address_unverified")
                .also { it.result.put("recipientEvidence", "open_recipient_details_and_return") }
            val profileAddress = requireNotNull(visit.details).address
            if (addresses.isEmpty()) {
                if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                    return@withContext failedProposal("message_recipient_contacts_permission_needed")
                }
                if (!matchesLocalContact(this@PhoneService, identity, profileAddress, originalCommand, body)) {
                    return@withContext failedProposal("message_recipient_contacts_unverified")
                }
            } else if (addresses.singleOrNull() != canonicalIdentity(profileAddress)) {
                return@withContext failedProposal("message_recipient_address_unverified")
            }
            coroutineContext.ensureActive()
            surface = readWindow()?.takeIf { current.sameCommitWindow(it) && visit.origin.matches(it) &&
                recipientProfile == visit && visit.expiresAt >= SystemClock.elapsedRealtime() }
                ?: return@withContext failedProposal("message_conversation_changed")
            val rechecked = inspectMessage(surface, evidence)
            evidence = rechecked.selection ?: return@withContext failedProposal(rechecked.reason)
            details = profileAddress
            verifiedProfile = visit
        }
        val approval = MessageApproval(
            current.appPackage, identity, details, body, deadlineAfter(MESSAGE_APPROVAL_TTL),
        )
        latest = null
        val click = bindReviewedClick(taskId, surface, evidence.control, evidence.anchors, approval.expiresAtElapsedMs)
        pendingMessage = PendingMessage(taskId, approval, surface, evidence, verifiedProfile, click)
        MessageProposal(approval, result(true, "message_approval_ready"))
    }

    internal fun isMessageSurfaceReady(taskId: String, approval: MessageApproval): Boolean {
        val pending = pendingMessage?.takeIf {
            it.taskId == taskId && it.approval === approval && approval.expiresAtElapsedMs >= SystemClock.elapsedRealtime()
        } ?: return false
        val state = readWindow()?.takeIf(pending.surface::sameApprovedWindow) ?: return false
        return inspectMessage(state, pending.selection, MessageInspectionPhase.APPROVED_RETURN).selection != null
    }

    internal fun hasMessageApproval(taskId: String, approval: MessageApproval): Boolean =
        pendingMessage?.let { it.taskId == taskId && it.approval === approval &&
            approval.expiresAtElapsedMs >= SystemClock.elapsedRealtime() } == true

    suspend fun commitMessage(taskId: String, approval: MessageApproval): JSONObject =
        withContext(Dispatchers.Main.immediate) {
            val pending = pendingMessage
            pendingMessage = null
            if (pending == null || pending.approval !== approval || pending.taskId != taskId ||
                pending.approval.expiresAtElapsedMs < SystemClock.elapsedRealtime()
            ) return@withContext result(false, "message_approval_expired")
            if (attemptedTask == taskId) return@withContext result(false, "message_already_attempted")
            val current = readWindow()?.takeIf(pending.surface::sameApprovedWindow)
                ?: return@withContext result(false, "message_surface_changed")
            val inspection = inspectMessage(current, pending.selection, MessageInspectionPhase.APPROVED_RETURN)
            val evidence = inspection.selection ?: return@withContext result(false, inspection.reason)
            coroutineContext.ensureActive()

            val immediate = readWindow()?.takeIf(current::sameCommitWindow)
                ?: return@withContext result(false, "message_surface_changed")
            if (pending.profile?.let { recipientProfile != it || !it.origin.matches(immediate) } == true) {
                return@withContext result(false, "message_conversation_changed")
            }
            val finalInspection = inspectMessage(immediate, evidence, MessageInspectionPhase.BEFORE_DISPATCH)
            val finalEvidence = finalInspection.selection ?: return@withContext result(false, finalInspection.reason)
            val before = outgoingMessageCount(immediate.messageNodes(), approval.text, includePending = true)
            when (pressReviewedClick(pending.click, immediate, finalEvidence.control, finalEvidence.anchors) {
                pending.approval === approval && pending.taskId == taskId &&
                    !getSystemService(KeyguardManager::class.java).isKeyguardLocked
            }) {
                ClickDispatch.STALE -> return@withContext result(false, "message_surface_changed")
                ClickDispatch.UNCERTAIN -> return@withContext result(false, "message_dispatch_error").put("attempted", true)
                ClickDispatch.REJECTED -> return@withContext result(false, "message_dispatch_rejected").put("attempted", true)
                ClickDispatch.ACCEPTED -> Unit
            }

            val verified = withTimeoutOrNull(2_000) {
                var confirmed = false
                while (!confirmed) {
                    delay(150)
                    val state = readWindow()?.takeIf(immediate::sameApprovedWindow) ?: break
                    if (state.messageSurfaceFailure() != null) break
                    val nodes = state.messageNodes()
                    // A newly rendered message can shift accessibility paths while native views stay the same.
                    val composer = state.nodes.singleOrNull { it.sameNativeNode(finalEvidence.composer) } ?: break
                    val recipient = state.nodes.singleOrNull { it.sameNativeNode(finalEvidence.recipient) } ?: break
                    val identifier = finalEvidence.identifier?.let { prior -> state.nodes.singleOrNull { it.sameNativeNode(prior) } }
                    val headerBottom = maxOf(recipient.bounds.bottom, identifier?.bounds?.bottom ?: recipient.bounds.bottom)
                    val header = conversationHeader(nodes, state.bounds.asMessageBounds(), headerBottom) ?: break
                    val currentComposer = composer.messageNode(state)
                    if (header.title.text != approval.recipient ||
                        header.identifier?.text != finalEvidence.identifier?.text ||
                        recipient.path != header.title.path ||
                        !currentComposer.composer
                    ) break
                    confirmed = outgoingMessageCount(nodes, approval.text) > before &&
                        isEmptyMessageComposer(currentComposer, nodes)
                }
                confirmed
            } ?: false
            result(true, if (verified) "message_sent_visible" else "message_send_unverified")
                .put("attempted", true)
                .put("verifiedSent", verified)
        }

    private fun inspectMessage(
        state: WindowState,
        prior: MessageSelection,
        phase: MessageInspectionPhase = MessageInspectionPhase.OBSERVATION,
    ): MessageInspection {
        state.messageSurfaceFailure()?.let { return MessageInspection(null, it) }
        fun matches(actual: ScreenNode, previous: ScreenNode): Boolean = if (phase == MessageInspectionPhase.APPROVED_RETURN) {
            actual.sameApprovedTarget(previous)
        } else {
            actual.path == previous.path && actual.signature == previous.signature
        }
        val control = state.nodes.singleOrNull { matches(it, prior.control) }
            ?: return MessageInspection(null, "message_control_changed")
        val recipient = state.nodes.singleOrNull { matches(it, prior.recipient) }
            ?: return MessageInspection(null, "message_recipient_changed")
        val composer = state.nodes.singleOrNull { matches(it, prior.composer) }
            ?: return MessageInspection(null, "message_content_changed")
        val messageNodes = state.messageNodes()
        val scope = state.bounds.asMessageBounds()
        val controlNode = control.messageNode(state)
        val recipientNode = recipient.messageNode(state)
        val composerNode = composer.messageNode(state)
        if (messageNodes.singleOrNull { it.composer } != composerNode || composer.sensitive ||
            composer.text.isBlank() || composer.text.length > 2_000 || hasHiddenControls(composer.text, true)
        ) return MessageInspection(null, "message_content_unverified")
        if (!controlNode.sendControl) {
            return MessageInspection(null, "message_control_unverified")
        }
        if (messageNodes.count { it.sendControl } != 1) return MessageInspection(null, "message_control_ambiguous")
        if (!isMessageControlPair(controlNode, composerNode, messageNodes)) {
            return MessageInspection(null, "message_control_context_unverified")
        }
        val headerBottom = if (phase != MessageInspectionPhase.OBSERVATION) {
            // A previously approved native heading may now fall below the ordinary viewport cutoff.
            val priorAddress = prior.identifier?.let { expected -> state.nodes.singleOrNull { matches(it, expected) } }
            maxOf(recipient.bounds.bottom, priorAddress?.bounds?.bottom ?: recipient.bounds.bottom)
        } else null
        val conversation = conversationHeader(messageNodes, scope, headerBottom)
            ?: return MessageInspection(null, "message_recipient_header_unverified")
        val header = conversation.title
        val identifier = conversation.identifier?.let { id -> state.nodes.single { it.path == id.path } }
        if (if (identifier == null) prior.identifier != null else prior.identifier?.let { matches(identifier, it) } != true) {
            return MessageInspection(null, "message_recipient_address_changed")
        }
        if (!isMessageRecipientTarget(recipientNode, header, scope)) {
            return MessageInspection(null, "message_recipient_target_unverified")
        }
        if (header.bounds.bottom >= composerNode.bounds.top ||
            header.path.isBelow(control.path) || header.path.isBelow(composer.path) ||
            control.path.isBelow(header.path) || composer.path.isBelow(header.path)
        ) return MessageInspection(null, "message_recipient_unverified")
        val verifiedRecipient = state.nodes.single { it.path == header.path }
        val targetBounds = listOfNotNull(control.bounds, verifiedRecipient.bounds, composer.bounds, identifier?.bounds)
        if (targetBounds.any { !state.bounds.contains(it) }) {
            return MessageInspection(null, "message_target_outside_window")
        }
        state.occlusionOf(targetBounds)?.let { moveOwnStopAway(targetBounds); return MessageInspection(null, it) }
        return MessageInspection(MessageSelection(control, verifiedRecipient, composer, identifier), "message_evidence_verified")
    }

    private fun searchCandidate(taskId: String?, state: WindowState, node: ScreenNode): MessageNode? {
        val input = searchInput ?: return null
        recipientRouteFailure = "message_search_scope_changed"
        if (input.taskId != taskId || input.windowId != state.windowId || input.appPackage != state.appPackage ||
            input.expiresAt < SystemClock.elapsedRealtime() || state.messageSurfaceFailure() != null
        ) return null
        recipientRouteFailure = "message_search_field_unverified"
        val fields = state.nodes.filter { it.messageNode(state).searchField }
        val field = fields.singleOrNull { it.identity.sameNativeSource(input.field) }
            ?: fields.singleOrNull()?.takeIf { it.identity.sameNamedSlot(input.field) }
            ?: return null
        recipientRouteFailure = if (field.text.isBlank()) "message_search_query_not_exposed"
            else "message_search_query_changed"
        if ('\u200B' in input.query || accessibleSearchQuery(field.text) != canonicalIdentity(input.query)) return null
        recipientRouteFailure = "message_search_candidate_unverified"
        val candidate = uniqueSearchResult(state.messageNodes(), field.messageNode(state), node.messageNode(state))
            ?: return null
        val title = state.nodes.single { it.path == candidate.path }
        // This click dispatches to the native row. The evidence the user could read is in the title and editor.
        val targetBounds = listOf(field.bounds, title.bounds)
        val occlusion = state.occlusionOf(targetBounds)
        if (!state.bounds.contains(node.bounds) || targetBounds.any { !state.bounds.contains(it) } || occlusion != null) {
            recipientRouteFailure = occlusion?.replace("message_target_", "message_search_target_")
                ?: "message_search_target_outside_window"
            return null
        }
        return candidate
    }

    private fun trackInteraction(
        taskId: String?, state: WindowState, node: ScreenNode, type: String, action: JSONObject,
        candidate: MessageNode?, dispatchedAt: Long,
    ) {
        val click = type == "click" || type == "tap"
        val query = searchInput?.query
        val detachedCandidate = if (candidate != null && query != null) CandidateClick(
            state.windowId, state.appPackage, node.info.className?.toString().orEmpty(), dispatchedAt, query,
        ) else null
        val messageNode = node.messageNode(state)
        val route = selectedRecipient
        val composerInteraction = (type == "set_text" || click) && messageNode.composer &&
            route?.taskId == taskId && route?.conversationWindow == state.windowId
        if (click) expectedClick = ExpectedClick(node.info, deadlineAfter(1_500), detachedCandidate)
        else if (!composerInteraction) expectedClick = null
        if (!composerInteraction) selectedRecipient = null
        searchInput = null
        if (taskId != null && candidate != null && query != null) {
            selectedRecipient = SelectedRecipient(taskId, state.appPackage, query, deadlineAfter(30_000))
            recipientRouteFailure = "message_conversation_not_bound"
        } else if (taskId != null && type == "set_text" && messageNode.searchField) {
            searchInput = SearchInput(taskId, state.windowId, state.appPackage, node.identity, action.getString("text"),
                deadlineAfter(30_000))
            recipientRouteFailure = "message_search_result_required"
        }
    }

    private fun trackConversation(state: WindowState) {
        val route = selectedRecipient ?: return
        if (route.expiresAt < SystemClock.elapsedRealtime() || state.appPackage != route.appPackage) {
            recipientRouteFailure = "message_search_scope_changed"
            selectedRecipient = null
            return
        }
        val nodes = state.messageNodes()
        val header = conversationHeader(nodes, state.bounds.asMessageBounds())?.title?.takeIf {
            canonicalIdentity(it.text) == canonicalIdentity(route.query)
        }
        val valid = header != null && nodes.singleOrNull { it.composer } != null && state.messageSurfaceFailure() == null
        if (valid && route.header == null) {
            val actual = state.nodes.single { it.path == header?.path }
            selectedRecipient = route.copy(conversationWindow = state.windowId, header = actual.identity)
        } else if (route.header != null && (!valid || route.conversationWindow != state.windowId ||
                state.nodes.none { it.path == header?.path && it.identity == route.header })) {
            recipientRouteFailure = "message_conversation_changed"
            selectedRecipient = null
        }
    }

    private fun profileVisitOrigin(state: WindowState, node: ScreenNode): ConversationOrigin? {
        if (state.messageSurfaceFailure() != null) return null
        val nodes = state.messageNodes()
        val window = state.bounds.asMessageBounds()
        val title = conversationHeader(nodes, window)?.title ?: return null
        val editor = nodes.singleOrNull { it.composer } ?: return null
        if (!isMessageRecipientTarget(node.messageNode(state), title, window) ||
            state.occlusionOf(listOf(state.nodes.single { it.path == title.path }.bounds)) != null
        ) return null
        return ConversationOrigin(
            state.appPackage, state.windowId, state.nodes.first().identity, title.text,
            state.nodes.single { it.path == title.path }.identity,
            state.nodes.single { it.path == editor.path }.identity,
        )
    }

    private fun trackRecipientProfile(state: WindowState) {
        val visit = recipientProfile ?: return
        if (visit.expiresAt < SystemClock.elapsedRealtime() || visit.origin.appPackage != state.appPackage) {
            recipientProfile = null
        } else if (!visit.returning) {
            val details = profileDetails(state, visit.origin.name)
            if (details != null && visit.details != details) {
                recipientProfile = visit.copy(details = details)
                traceRecipientProfile("profile_verified")
            }
        } else if (!visit.origin.matches(state) && profileDetails(state, visit.origin.name) != visit.details) {
            recipientProfile = null
            traceRecipientProfile("conversation_changed")
        }
    }

    private fun traceRecipientProfile(event: String) {
        if (BuildConfig.DEBUG) Log.d("AgenticDroid", "Recipient profile: $event")
    }

    private fun profileReturn(state: WindowState, taskId: String?): RecipientProfileVisit? =
        recipientProfile?.takeIf {
            it.taskId == taskId && it.details != null && profileDetails(state, it.origin.name) == it.details
        }?.copy(returning = true)

    private fun profileDetails(state: WindowState, expectedName: String): ProfileDetails? {
        if (state.messageSurfaceFailure() != null) return null
        val profile = contactProfile(state.messageNodes(), expectedName) ?: return null
        val title = state.nodes.single { it.path == profile.title.path }
        val phone = state.nodes.single { it.path == profile.phone.path }
        val bounds = listOf(title.bounds, phone.bounds)
        if (bounds.any { !state.bounds.contains(it) } || state.occlusionOf(bounds) != null) return null
        return ProfileDetails(state.windowId, title.identity, phone.identity, phone.text)
    }

    private fun readWindow(): WindowState? {
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) return null
        val root = rootInActiveWindow ?: return null
        val foregroundPackage = root.packageName?.toString() ?: return null
        if (foregroundPackage == packageName) return null
        val bankApp = BankAppPolicy.classify(packageManager, foregroundPackage)
        val interactiveWindows = windows
        val window = interactiveWindows.firstOrNull { it.id == root.windowId } ?: return null
        if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return null
        val bounds = Rect().also(window::getBoundsInScreen)
        if (bounds.isEmpty) return null
        val surface = CommitSurface(
            window.displayId,
            window.isActive && window.isFocused,
            Configuration(resources.configuration),
            if (bankApp != false) emptyList() else interactiveWindows.takeWhile { it.id != window.id }
                .filter { it.displayId == window.displayId }.map(::windowOcclusion),
        )
        if (bankApp != false || foregroundPackage in PROTECTED_PACKAGES ||
            foregroundPackage.endsWith(".permissioncontroller") ||
            foregroundPackage.endsWith(".packageinstaller")
        ) {
            return WindowState(root.windowId, foregroundPackage, bounds, emptyList(), surface, blocked = true, bankApp = bankApp == true)
        }

        val nodes = mutableListOf<ScreenNode>()
        var visited = 0
        var truncated = false
        var blocked = false
        var sensitive = false

        fun visit(info: AccessibilityNodeInfo, path: List<Int>) {
            if (visited >= 320 || path.size > 35) {
                truncated = true
                return
            }
            visited++
            if (!info.isVisibleToUser && path.isNotEmpty()) return
            val node = ScreenNode(info, path)
            if (node.sensitive) sensitive = true
            if (node.protectedField || node.isProtectedSettingsHeading(foregroundPackage)) blocked = true
            nodes.add(node)
            for (index in 0 until minOf(info.childCount, 320 - visited)) {
                info.getChild(index)?.let { visit(it, path + index) }
            }
            if (visited >= 320) truncated = true
        }

        visit(root, emptyList())
        return WindowState(root.windowId, foregroundPackage, bounds, nodes, surface, blocked, sensitive, truncated)
    }

    private fun windowOcclusion(window: AccessibilityWindowInfo): WindowOcclusion {
        val kind = when (window.type) {
            AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
            AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
            AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "keyboard"
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> if (
                window.title?.toString() == STOP_WINDOW_TITLE && window.root?.packageName?.toString() == packageName
            ) "stop_control" else "accessibility_overlay"
            else -> "unknown_window"
        }
        return WindowOcclusion(kind, Region().also(window::getRegionInScreen))
    }

    private fun sameSurface(state: WindowState): Boolean = readWindow()?.let { current ->
        !current.blocked && !current.sensitive && !current.truncated && state.sameWindow(current) &&
            state.nodes.map { it.signature } == current.nodes.map { it.signature }
    } ?: false

    private fun observationJson(id: String?, state: WindowState): JSONObject = JSONObject()
        .put("id", id ?: JSONObject.NULL)
        .put("package", state.appPackage)
        .put("windowId", state.windowId)
        .put("width", state.bounds.width())
        .put("height", state.bounds.height())
        .put("fontScale", resources.configuration.fontScale.toDouble())
        .put("truncated", state.truncated)

    private fun JSONObject.markImageUnavailable(reason: String) {
        put("imageUnavailable", true)
        put("imageUnavailableReason", reason)
    }

    private suspend fun captureVisibleWindow(state: WindowState, visualRevision: Long): WindowCapture {
        val capture = captureWindow(state.windowId)
        if (capture != CaptureFailure.RATE_LIMITED) return capture

        // Android's per-window screenshot interval is 333 ms in AOSP. Retry once.
        delay(350)
        if (visualRevision != revision || !sameSurface(state)) return CaptureFailure.SCREEN_CHANGED
        return captureWindow(state.windowId)
    }

    private suspend fun captureWindow(windowId: Int): WindowCapture = suspendCancellableCoroutine { waiting ->
        try {
            takeScreenshotOfWindow(windowId, screenshotExecutor, object : TakeScreenshotCallback {
                override fun onFailure(errorCode: Int) {
                    val failure = when (errorCode) {
                        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> CaptureFailure.RATE_LIMITED
                        ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> CaptureFailure.SECURE_WINDOW
                        ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> CaptureFailure.ACCESS_DENIED
                        ERROR_TAKE_SCREENSHOT_INVALID_WINDOW, ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY ->
                            CaptureFailure.WINDOW_UNAVAILABLE
                        else -> CaptureFailure.FAILED
                    }
                    if (waiting.isActive) waiting.resume(failure)
                }

                override fun onSuccess(screenshot: ScreenshotResult) {
                    val capture = runCatching {
                        screenshot.hardwareBuffer.use { buffer ->
                            if (!waiting.isActive) return
                            val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                ?: return@use CaptureFailure.ENCODING_FAILED
                            try {
                                WindowImage(encodeImage(hardware))
                            } finally {
                                hardware.recycle()
                            }
                        }
                    }.getOrDefault(CaptureFailure.ENCODING_FAILED)
                    if (waiting.isActive) waiting.resume(capture)
                }
            })
        } catch (_: SecurityException) {
            if (waiting.isActive) waiting.resume(CaptureFailure.ACCESS_DENIED)
        } catch (_: RuntimeException) {
            if (waiting.isActive) waiting.resume(CaptureFailure.FAILED)
        }
    }

    private fun encodeImage(source: Bitmap): String {
        val scale = minOf(1f, 1200f / maxOf(source.width, source.height))
        val software = checkNotNull(source.copy(Bitmap.Config.ARGB_8888, false))
        try {
            val resized = Bitmap.createScaledBitmap(
                software, (software.width * scale).toInt().coerceAtLeast(1),
                (software.height * scale).toInt().coerceAtLeast(1), true,
            )
            try {
                val bytes = ByteArrayOutputStream()
                check(resized.compress(Bitmap.CompressFormat.JPEG, 78, bytes))
                return "data:image/jpeg;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
            } finally {
                if (resized !== software) resized.recycle()
            }
        } finally {
            software.recycle()
        }
    }

    private fun WindowState.tapPoint(action: JSONObject): Point? {
        val x = action.optDouble("x")
        val y = action.optDouble("y")
        if (x !in 0.0..<1.0 || y !in 0.0..<1.0) return null
        return Point(bounds.left + (bounds.width() * x).toInt(), bounds.top + (bounds.height() * y).toInt())
    }

    private fun visualTarget(state: WindowState, point: Point): ScreenNode? {
        return state.nodes.filter {
            it.bounds.contains(point.x, point.y) && AccessibilityNodeInfo.ACTION_CLICK in it.actionIds
        }.minByOrNull { it.bounds.width().toLong() * it.bounds.height() }
    }

    private fun nativeAction(type: String, action: JSONObject, node: ScreenNode): NativeAction? =
        when (type) {
            "click", "tap" -> NativeAction(AccessibilityNodeInfo.ACTION_CLICK)
            "long_press" -> NativeAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
            "show_on_screen" -> NativeAction(SHOW_ON_SCREEN)
            "expand" -> NativeAction(EXPAND)
            "collapse" -> NativeAction(COLLAPSE)
            "focus" -> if (node.info.isEditable) NativeAction(AccessibilityNodeInfo.ACTION_FOCUS) else null
            "set_selection" -> {
                val start = action.opt("selectionStart") as? Int
                val end = action.opt("selectionEnd") as? Int
                val text = node.info.text
                if (!node.info.isEditable || text == null || start == null || end == null ||
                    start !in 0..text.length || end !in start..text.length
                ) null else {
                    NativeAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
                    })
                }
            }
            "set_text" -> action.opt("text").let { text ->
                if (!node.info.isEditable || text !is String || text.length > 2_000) null else {
                    NativeAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    })
                }
            }
            "scroll" -> scrollAction(action.optString("direction"), node)?.let { NativeAction(it) }
            "set_progress" -> {
                val value = action.optDouble("value")
                val range = node.info.rangeInfo
                if (range == null || !value.isFinite() || value !in range.min.toDouble()..range.max.toDouble()) {
                    null
                } else {
                    NativeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, Bundle().apply {
                        putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value.toFloat())
                    })
                }
            }
            else -> null
        }

    private fun scrollAction(direction: String, node: ScreenNode): Int? {
        val candidates = when (direction) {
            "down" -> listOf(SCROLL_DOWN, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            "up" -> listOf(SCROLL_UP, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            "left" -> listOf(SCROLL_LEFT)
            "right" -> listOf(SCROLL_RIGHT)
            "forward" -> listOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            "backward" -> listOf(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            else -> return null
        }
        return candidates.firstOrNull { it in node.actionIds }
    }

    private data class SearchInput(
        val taskId: String,
        val windowId: Int,
        val appPackage: String,
        val field: NodeIdentity,
        val query: String,
        val expiresAt: Long,
    )

    private data class SelectedRecipient(
        val taskId: String,
        val appPackage: String,
        val query: String,
        val expiresAt: Long,
        val conversationWindow: Int? = null,
        val header: NodeIdentity? = null,
    )

    private data class ConversationOrigin(
        val appPackage: String,
        val windowId: Int,
        val root: NodeIdentity,
        val name: String,
        val title: NodeIdentity,
        val composer: NodeIdentity,
    ) {
        fun matches(state: WindowState): Boolean = appPackage == state.appPackage && windowId == state.windowId &&
            state.nodes.firstOrNull()?.identity?.sameNativeSource(root) == true &&
            state.nodes.any { it.identity.sameNativeSource(title) && it.text == name } &&
            state.nodes.any { it.identity.sameNativeSource(composer) && it.messageNode(state).composer }
    }

    private data class ProfileDetails(val windowId: Int, val title: NodeIdentity, val phone: NodeIdentity, val address: String)

    private data class RecipientProfileVisit(
        val taskId: String,
        val origin: ConversationOrigin,
        val expiresAt: Long,
        val details: ProfileDetails? = null,
        val returning: Boolean = false,
    )

    private data class ExpectedClick(
        val info: AccessibilityNodeInfo, val expiresAt: Long, val detachedCandidate: CandidateClick?,
    )

    private data class MessageSelection(
        val control: ScreenNode,
        val recipient: ScreenNode,
        val composer: ScreenNode,
        val identifier: ScreenNode?,
    ) {
        val anchors get() = listOfNotNull(recipient, composer, identifier)
    }

    private data class MessageInspection(val selection: MessageSelection?, val reason: String)

    private enum class MessageInspectionPhase { OBSERVATION, APPROVED_RETURN, BEFORE_DISPATCH }

    private data class PendingMessage(
        val taskId: String,
        val approval: MessageApproval,
        val surface: WindowState,
        val selection: MessageSelection,
        val profile: RecipientProfileVisit?,
        val click: ReviewedClick,
    )

    private data class Observation(
        val id: String,
        val state: WindowState,
        val hasTree: Boolean,
        val hasImage: Boolean,
        val revision: Long,
    )

    private sealed interface WindowCapture
    private data class WindowImage(val data: String) : WindowCapture
    private enum class CaptureFailure(val reason: String) : WindowCapture {
        SENSITIVE_SURFACE("sensitive_surface"),
        TRUNCATED_TREE("truncated_tree"),
        SCREEN_CHANGED("screen_changed"),
        TIMEOUT("capture_timeout"),
        RATE_LIMITED("capture_rate_limited"),
        SECURE_WINDOW("secure_window"),
        ACCESS_DENIED("capture_access_denied"),
        WINDOW_UNAVAILABLE("capture_window_unavailable"),
        FAILED("capture_failed"),
        ENCODING_FAILED("image_encoding_failed"),
    }

    private data class WindowState(
        val windowId: Int,
        val appPackage: String,
        val bounds: Rect,
        val nodes: List<ScreenNode>,
        val surface: CommitSurface,
        val blocked: Boolean,
        val sensitive: Boolean = false,
        val truncated: Boolean = false,
        val bankApp: Boolean = false,
    ) {
        fun sameWindow(other: WindowState): Boolean =
            windowId == other.windowId && appPackage == other.appPackage && bounds == other.bounds

        fun sameCommitWindow(other: WindowState): Boolean = sameWindow(other) &&
            surface.displayId == other.surface.displayId && surface.configuration == other.surface.configuration

        // The approval activity can hide the keyboard and resize the app's viewport.
        fun sameApprovedWindow(other: WindowState): Boolean = windowId == other.windowId && appPackage == other.appPackage &&
            surface.displayId == other.surface.displayId && surface.configuration.orientation == other.surface.configuration.orientation &&
            surface.configuration.densityDpi == other.surface.configuration.densityDpi &&
            surface.configuration.fontScale == other.surface.configuration.fontScale &&
            surface.configuration.layoutDirection == other.surface.configuration.layoutDirection &&
            nodes.firstOrNull()?.let { root -> other.nodes.firstOrNull()?.sameNativeNode(root) } == true

        fun ownsEvent(event: AccessibilityEvent): Boolean = windowId == event.windowId && appPackage == event.packageName?.toString()

        fun messageSurfaceFailure(): String? = when {
            blocked || nodes.any { it.androidSensitive } -> "protected_surface"
            truncated -> "message_tree_incomplete"
            !surface.focused -> "message_window_not_focused"
            else -> null
        }

        fun isCovered(target: Rect, tap: Point?): Boolean {
            if (tap != null) return surface.obscurers.any { it.region.contains(tap.x, tap.y) }
            val visible = Region(target)
            visible.op(bounds, Region.Op.INTERSECT)
            for (overlay in surface.obscurers) visible.op(overlay.region, Region.Op.DIFFERENCE)
            return visible.isEmpty
        }

        fun occlusionOf(bounds: List<Rect>): String? = surface.obscurers.firstOrNull { overlay ->
            bounds.any { Region(overlay.region).op(it, Region.Op.INTERSECT) }
        }?.let { "message_target_obscured_${it.kind}" }

        fun nodeAt(id: String) = id.toIntOrNull()?.let(nodes::getOrNull)
        fun messageNodes() = nodes.map { it.messageNode(this) }

        fun conversationIdentifier(): ScreenNode? = conversationHeader(messageNodes(), bounds.asMessageBounds())
            ?.identifier?.let { identifier -> nodes.single { it.path == identifier.path } }
    }

    private data class CommitSurface(
        val displayId: Int, val focused: Boolean, val configuration: Configuration, val obscurers: List<WindowOcclusion>,
    )

    private data class WindowOcclusion(val kind: String, val region: Region)

    private data class NodeIdentity(
        val path: List<Int>, val uniqueId: String?, val viewId: String, val role: String, val appPackage: String?,
        val source: AccessibilityNodeInfo,
    ) {
        fun sameNativeSource(other: NodeIdentity): Boolean = source == other.source && uniqueId == other.uniqueId &&
            viewId == other.viewId && role == other.role && appPackage == other.appPackage

        // Android may recreate a single search editor when it renders the matching results.
        fun sameNamedSlot(other: NodeIdentity): Boolean = viewId.isNotBlank() && viewId == other.viewId &&
            role == other.role && appPackage == other.appPackage && path == other.path
    }

    private data class NativeAction(val id: Int, val args: Bundle? = null)

    private class ScreenNode(val info: AccessibilityNodeInfo, val path: List<Int>) {
        val bounds = Rect().also(info::getBoundsInScreen)
        private val viewId = info.viewIdResourceName.orEmpty()
        private val description = info.contentDescription?.toString().orEmpty()
        private val hint = info.hintText?.toString() ?: (if (info.isShowingHintText) info.text?.toString() else null).orEmpty()
        val label = description.ifBlank { hint }
        val text = if (info.isEditable && info.isShowingHintText) "" else info.text?.toString().orEmpty()
        private val role = info.className?.toString()?.substringAfterLast('.').orEmpty()
        val actionIds = if (info.isEnabled) info.actionList.map { it.id } else emptyList()
        private val control = InteractionControl(
            viewId.substringAfterLast('/'),
            text,
            label,
            hint,
            info.isEditable,
        )

        val protectedField = info.isPassword || (info.isEditable && CREDENTIALS.containsMatchIn(control.description))
        val androidSensitive = info.isAccessibilityDataSensitive
        val privateIdentifier = PRIVATE_IDENTIFIER.matches(text) || isPhoneAddress(text) || isPhoneAddress(label)
        val sensitive = protectedField || androidSensitive || privateIdentifier
        val isObservable = !sensitive && (text.isNotBlank() || label.isNotBlank() ||
            actionIds.any(OBSERVABLE_ACTIONS::contains))
        val rangeSignature = info.rangeInfo?.let { listOf(it.min, it.current, it.max) }
        val identity = NodeIdentity(path, info.uniqueId, viewId, role, info.packageName?.toString(), info)
        private val nodeState = listOf(text, label, hint, bounds, actionIds, info.isEnabled, info.isSelected,
            info.isEditable, info.isFocused, rangeSignature, sensitive)
        val signature = listOf(identity, nodeState)

        fun sameNativeNode(other: ScreenNode): Boolean = identity.sameNativeSource(other.identity)

        fun sameReadSource(other: ScreenNode): Boolean = sameNativeNode(other) && nodeState == other.nodeState

        fun sameApprovedTarget(other: ScreenNode): Boolean = sameNativeNode(other) && text == other.text &&
            label == other.label && hint == other.hint && actionIds == other.actionIds && sensitive == other.sensitive &&
            info.isEnabled == other.info.isEnabled && info.isSelected == other.info.isSelected &&
            info.isEditable == other.info.isEditable && rangeSignature == other.rangeSignature

        fun messageNode(state: WindowState) = MessageNode(
            path = path,
            bounds = bounds.asMessageBounds(),
            resourceName = control.resourceName.takeIf { viewId.startsWith("${state.appPackage}:id/") }.orEmpty(),
            role = role,
            text = text,
            label = description,
            hint = hint,
            enabled = info.isEnabled,
            editable = info.isEditable && AccessibilityNodeInfo.ACTION_SET_TEXT in actionIds,
            clickable = info.isClickable && AccessibilityNodeInfo.ACTION_CLICK in actionIds,
            heading = info.isHeading,
            collection = info.collectionInfo != null || role in LIST_ROLES,
            scrollable = info.isScrollable || actionIds.any(SCROLL_ACTIONS::contains),
            eligible = !protectedField && !androidSensitive && identity.appPackage == state.appPackage &&
                info.windowId == state.windowId && info.isVisibleToUser,
        )

        fun isProtectedSettingsHeading(appPackage: String): Boolean = appPackage == "com.android.settings" &&
            (info.isHeading || viewId.endsWith("/collapsing_toolbar_title")) &&
            isProtectedSettingsTitle("$text $label")

        fun controlLabel(): String = label.ifBlank { text }
        fun isClockCommit(type: String): Boolean = isClockCommitControl(type, control)

        fun interactionHandoffReason(type: String, state: WindowState): InteractionHandoffReason? {
            if (type in CLICK_TYPES && state.nodes.any { node ->
                (path == node.path || node.path.isBelow(path)) && node.messageNode(state).sendControl
            }) return InteractionHandoffReason.MESSAGE_CONTROL
            return interactionHandoffReason(type, control) {
                state.nodes.filter { child ->
                    child.path.isBelow(path) && !child.sensitive
                }.map { child ->
                    InteractionDescendant(
                        child.path, "${child.text} ${child.label}",
                        AccessibilityNodeInfo.ACTION_CLICK in child.actionIds,
                    )
                }
            }
        }

        @Suppress("DEPRECATION") // getChecked() is only available starting with API 36.
        fun toJson(index: Int, windowBounds: Rect): JSONObject = JSONObject()
            .put("id", index.toString())
            .put("text", text.take(200))
            .put("label", label.take(180))
            .put("role", role)
            .put("bounds", JSONArray(listOf(
                bounds.left - windowBounds.left, bounds.top - windowBounds.top,
                bounds.right - windowBounds.left, bounds.bottom - windowBounds.top,
            )))
            .put("selected", info.isSelected)
            .put("checkable", info.isCheckable)
            .put("checked", info.isChecked)
            .put("checkState", if (info.isCheckable) {
                if (Build.VERSION.SDK_INT >= 36) when (info.checked) {
                    AccessibilityNodeInfo.CHECKED_STATE_TRUE -> "checked"
                    AccessibilityNodeInfo.CHECKED_STATE_FALSE -> "unchecked"
                    else -> "partial"
                } else if (info.isChecked) "checked" else "unchecked"
            } else null)
            .put("enabled", info.isEnabled)
            .put("actions", JSONArray().apply {
                if (AccessibilityNodeInfo.ACTION_CLICK in actionIds) put("click")
                if (AccessibilityNodeInfo.ACTION_LONG_CLICK in actionIds) put("long_press")
                if (AccessibilityNodeInfo.ACTION_SET_TEXT in actionIds) put("set_text")
                if (AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in actionIds) put("scroll_forward")
                if (AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in actionIds) put("scroll_backward")
                if (SCROLL_DOWN in actionIds) put("scroll_down")
                if (SCROLL_UP in actionIds) put("scroll_up")
                if (SCROLL_LEFT in actionIds) put("scroll_left")
                if (SCROLL_RIGHT in actionIds) put("scroll_right")
                if (SHOW_ON_SCREEN in actionIds) put("show_on_screen")
                if (EXPAND in actionIds) put("expand")
                if (COLLAPSE in actionIds) put("collapse")
                if (info.isEditable && AccessibilityNodeInfo.ACTION_FOCUS in actionIds) put("focus")
                if (info.isEditable && AccessibilityNodeInfo.ACTION_SET_SELECTION in actionIds) put("set_selection")
                if (AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id in actionIds) put("set_progress")
            })
            .apply {
                info.rangeInfo?.let { range ->
                    put("range", JSONArray(listOf(range.min, range.current, range.max)))
                }
            }
    }
}

private fun result(ok: Boolean, reason: String) = JSONObject().put("ok", ok).put("reason", reason)
private fun interactionDenied(reason: String, recovery: InteractionRecovery) = recovery.addTo(result(false, reason))
private fun failedProposal(reason: String) = MessageProposal(null, result(false, reason))
private fun deadlineAfter(timeout: Long) = SystemClock.elapsedRealtime() + timeout
private fun Rect.asMessageBounds() = MessageBounds(left, top, right, bottom)

private val SCROLL_DOWN = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
private val SCROLL_UP = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
private val SCROLL_LEFT = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
private val SCROLL_RIGHT = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
private val SHOW_ON_SCREEN = AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id
private val EXPAND = AccessibilityNodeInfo.AccessibilityAction.ACTION_EXPAND.id
private val COLLAPSE = AccessibilityNodeInfo.AccessibilityAction.ACTION_COLLAPSE.id
private const val MESSAGE_APPROVAL_TTL = 180_000L
private const val STOP_WINDOW_TITLE = "AgenticDroid stop control"
private val CLICK_TYPES = setOf("click", "tap", "long_press", "expand", "collapse")
private val LIST_ROLES = setOf("ListView", "RecyclerView", "GridView")
private val SCROLL_ACTIONS = setOf(
    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
    SCROLL_UP, SCROLL_DOWN, SCROLL_LEFT, SCROLL_RIGHT,
)
private val OBSERVABLE_ACTIONS = setOf(
    AccessibilityNodeInfo.ACTION_CLICK,
    AccessibilityNodeInfo.ACTION_LONG_CLICK,
    AccessibilityNodeInfo.ACTION_SET_TEXT,
    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
    AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
    SCROLL_DOWN,
    SCROLL_UP,
    SCROLL_LEFT,
    SCROLL_RIGHT,
    SHOW_ON_SCREEN,
    EXPAND,
    COLLAPSE,
)
private val PROTECTED_PACKAGES = setOf(
    "com.android.systemui", "com.android.keyguard", "com.android.documentsui", "com.google.android.documentsui",
    "com.samsung.android.packageinstaller", "com.android.vending",
)

private val CREDENTIALS = Regex(
    """\b(password|passcode|pin|otp|verification code|security code|credit card|parola|şifre|doğrulama kodu|güvenlik kodu|kredi kartı)\b""",
    RegexOption.IGNORE_CASE,
)
private val PRIVATE_IDENTIFIER = Regex("""\+?[\d() .-]{7,22}""")
