package com.agenticdroid

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.agenticdroid.phone.PhoneService
import com.agenticdroid.phone.AndroidDailyActions
import com.agenticdroid.phone.AppSourceRejection
import com.agenticdroid.phone.BankAppPolicy
import com.agenticdroid.phone.ClockRequest
import com.agenticdroid.phone.DailyActionWindow
import com.agenticdroid.phone.InteractionRecovery
import com.agenticdroid.phone.LocalContactResolution
import com.agenticdroid.phone.LocalContactResolution.Failure
import com.agenticdroid.phone.NativeCalendar
import com.agenticdroid.phone.NativeCalendarWrite
import com.agenticdroid.phone.NativeCall
import com.agenticdroid.phone.NativeClock
import com.agenticdroid.phone.NativeContentSearch
import com.agenticdroid.phone.NativeConversation
import com.agenticdroid.phone.NativeSettings
import com.agenticdroid.phone.VideoCallDispatch
import com.agenticdroid.phone.ScopedMessageView
import com.agenticdroid.phone.groundedContactMention
import com.agenticdroid.phone.hasHiddenControls
import com.agenticdroid.phone.literalCallNumber
import com.agenticdroid.phone.resolveLocalContact
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Base64
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.math.roundToInt

data class AgentState(
    val active: Boolean = false,
    val status: String = "Hazır",
    val pending: AgentPrompt? = null,
    val result: String? = null,
    val terminalReason: AgentTerminalReason? = null,
    val resultId: Long? = null,
    val taskId: Long? = null,
    val deviceWorkStarted: Boolean = false,
    val taskDialogue: TaskDialogue? = null,
    val voiceFollowUp: Boolean = false,
    val spokenResult: String? = null,
    val requestedConfirmation: Boolean = false,
    val privateResult: Boolean = false,
    val yieldVoiceAfterResult: Boolean = false,
    val followUpInPanel: Boolean = false,
)

data class TaskDialogue(val waiting: Boolean = false, val answer: String? = null)

enum class PromptKind { QUESTION, CONFIRM, HANDOFF }

enum class AgentTerminalReason {
    VERIFIED, OBSERVED, DISPATCHED, UNVERIFIED, STOPPED, NO_PROGRESS, LOCAL_DEADLINE, PROVIDER_TIMEOUT,
    GATEWAY_FAILURE, ANDROID_FAILURE, START_REJECTED,
    REPLIED, CONVERSATION_ENDED,
}

data class AgentPrompt(
    val id: Long,
    val kind: PromptKind,
    val title: String,
    val details: String,
    val keepSurfaceOnApproval: Boolean = false,
    val spokenConfirmation: String? = null,
    val privateSpeech: Boolean = false,
)

object AgentController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(AgentState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null
    private var activeTask: Task? = null
    private var pending: CompletableDeferred<String>? = null
    private var nextPrompt = 0L
    private var nextResult = 0L
    private var generation = 0L
    private var activeSurface = TaskSurface.MAIN
    private var criticalTask: Long? = null
    private var pausedTask: PausedTask? = null
    private var interactionEpoch = 0L

    private class StalePlan : Exception()
    private class BankAppAccessDenied : Exception()
    private class PausedTask(val run: Long, val previousStatus: String) {
        val resumed = CompletableDeferred<Unit>()
        var question: Job? = null
    }

    internal fun start(
        context: Context, command: String, url: String, sessionCode: String, surface: TaskSurface = TaskSurface.MAIN,
        conversationContext: JSONArray? = null,
        beforeDeviceWork: (() -> Unit)? = null,
        voiceSession: Boolean = false,
    ) {
        val binding = TaskScreenBinding { PhoneService.binding }
        val app = context.applicationContext
        fun screen() = binding.current()?.service
        val debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val gateway = ModelGateway.create(
            url, sessionCode.trim(), debug, deviceControl = screen() != null, voiceSession = voiceSession, nativeControl = true,
            preferredName = accountAddress(context),
            routinesAvailable = {
                com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid?.let { uid ->
                    val mode = familyDeviceMode(context.applicationContext, uid)
                    mode?.needsPair == true || (mode == FamilyMode.FAMILY && GuardianRoutineTarget.hasSelection(context, uid))
                } == true
            },
        )
        startTask(context, command, surface, conversationContext, beforeDeviceWork, currentPhone = ::screen,
            decide = gateway?.let { api -> { payload ->
                val available = screen() != null
                api.decide(payload, available, if (available) null else MissingScreen.forTask(app))
            } })
    }

    internal fun startTask(
        context: Context, command: String, surface: TaskSurface, conversationContext: JSONArray? = null,
        beforeDeviceWork: (() -> Unit)? = null, phone: PhoneService? = PhoneService.instance,
        placeCarrierCall: (Context, NativeCall.Target, () -> Boolean) -> NativeCall.Dispatch = NativeCall::place,
        currentPhone: () -> PhoneService? = { phone?.takeIf { PhoneService.instance === it } },
        decide: (suspend (JSONObject) -> ModelDecision)?,
    ) {
        if (job?.isCompleted == false) return
        if (command.isBlank() || command.length > 1000) {
            rejectStart("1–1000 karakterlik bir komut girin.")
            return
        }
        if (decide == null) {
            rejectStart("HTTPS sunucu adresini ve oturum kodunu kontrol edin.")
            return
        }
        val app = context.applicationContext
        val debug = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val run = ++generation
        activeSurface = surface
        mutableState.value = AgentState(active = true, status = "Görev başladı", taskId = run)
        job = scope.launch(start = CoroutineStart.LAZY) {
            val task = Task(app, currentPhone, decide, command.trim(), surface, run, conversationContext, beforeDeviceWork, placeCarrierCall)
            activeTask = task
            val terminal = try {
                task.run()
            } catch (e: CancellationException) {
                throw e
            } catch (e: GatewayException) {
                Outcome(e.message ?: "Sunucu isteği tamamlanamadı.", reason = e.reason)
            } catch (e: Exception) {
                if (debug) {
                    val origin = e.stackTrace.firstOrNull { it.className.startsWith("com.agenticdroid.") }
                    Log.w("AgenticDroid", "Android task failure: ${e.javaClass.simpleName} at ${origin?.fileName}:${origin?.lineNumber}")
                }
                Outcome("Telefon işlemi tamamlayamadı. Yeni bir görev başlatabilirsiniz.", reason = AgentTerminalReason.ANDROID_FAILURE)
            } finally {
                if (generation == run) {
                    activeTask = null
                    clearPause()
                    pending = null
                    criticalTask = null
                    currentPhone()?.apply {
                        clearMessageState()
                        invalidateObservation()
                        hideStop()
                    }
                    job = null
                }
            }
            // A result observer can start the next voice turn synchronously.
            if (generation != run) return@launch
            val outcome = task.withFamilyAlertNotice(task.reportClockSequence(terminal))
            val deviceTurn = mutableState.value.deviceWorkStarted
            publishResult(
                "Görev sona erdi", outcome.message, outcome.reason, voiceFollowUp = outcome.voiceFollowUp,
                spokenResult = outcome.spokenResult, yieldVoiceAfterResult = outcome.yieldVoiceAfterResult,
                privateResult = outcome.privateResult,
                followUpInPanel = outcome.followUpInPanel,
            )
            if (generation == run && deviceTurn && outcome.presentResult &&
                (surface == TaskSurface.SYSTEM || !outcome.keepTargetVisible)
            ) {
                showTaskSurface(currentPhone() ?: app, surface)
            }
        }
        job?.start()
    }

    private fun rejectStart(message: String) {
        publishResult("Hazır", message, AgentTerminalReason.START_REJECTED, taskId = null)
    }

    private fun publishResult(
        status: String, message: String?, reason: AgentTerminalReason, taskId: Long? = mutableState.value.taskId,
        voiceFollowUp: Boolean = false, spokenResult: String? = null, yieldVoiceAfterResult: Boolean = false,
        privateResult: Boolean = false, followUpInPanel: Boolean = false,
    ) {
        val previous = mutableState.value
        val sameTask = taskId != null && previous.taskId == taskId
        mutableState.value = AgentState(
            status = status, result = message, terminalReason = reason, resultId = ++nextResult, taskId = taskId,
            voiceFollowUp = voiceFollowUp, spokenResult = spokenResult, yieldVoiceAfterResult = yieldVoiceAfterResult,
            requestedConfirmation = sameTask && previous.requestedConfirmation,
            deviceWorkStarted = sameTask && (previous.deviceWorkStarted ||
                reason in setOf(AgentTerminalReason.OBSERVED, AgentTerminalReason.DISPATCHED, AgentTerminalReason.VERIFIED)),
            privateResult = privateResult,
            followUpInPanel = sameTask && followUpInPanel,
        )
    }

    fun stop() = stop(presentSurface = true)

    internal fun stopOnVisiblePanel() = stop(presentSurface = false)

    internal fun clearAccountState() {
        stopOnVisiblePanel()
        mutableState.value = AgentState()
    }

    private fun stop(presentSurface: Boolean) {
        val running = job?.takeUnless { it.isCancelled || it.isCompleted } ?: return
        val stoppedTask = mutableState.value.taskId
        val cancelled = Outcome(
            "Görev durduruldu. Daha önce yapılan işlemler telefonda kalabilir.",
            reason = AgentTerminalReason.STOPPED,
        )
        val outcome = activeTask?.reportClockSequence(cancelled) ?: cancelled
        activeTask = null
        generation++
        clearPause()
        criticalTask = null
        pending?.cancel()
        pending = null
        running.cancel()
        PhoneService.instance?.apply {
            clearMessageState()
            invalidateObservation()
            runCatching { hideStop() }
        }
        publishResult(
            status = "Durduruldu",
            message = outcome.message,
            reason = AgentTerminalReason.STOPPED,
            taskId = stoppedTask,
            spokenResult = outcome.spokenResult,
        )
        if (presentSurface && activeSurface == TaskSurface.SYSTEM) {
            PhoneService.instance?.let { showTaskSurface(it, activeSurface) }
        }
    }

    fun answer(requestId: Long, value: String) {
        val prompt = mutableState.value.pending?.takeIf { it.id == requestId } ?: return
        val allowed = when (prompt.kind) {
            PromptKind.CONFIRM -> value == "approve" || value == "decline"
            PromptKind.HANDOFF -> value == "resume" || value == "decline"
            PromptKind.QUESTION -> value.isNotBlank() && value.length <= 1_000
        }
        if (allowed) pending?.complete(value)
    }

    internal fun pauseForQuestion(taskId: Long): Boolean {
        val state = mutableState.value
        if (!state.active || state.taskId != taskId || state.pending != null || pausedTask != null ||
            criticalTask == taskId || job?.isActive != true
        ) return false
        pausedTask = PausedTask(taskId, state.status)
        interactionEpoch++
        PhoneService.instance?.invalidateObservation()
        mutableState.value = state.copy(status = "Görev duraklatıldı", taskDialogue = TaskDialogue())
        return true
    }

    private fun accountAddress(context: Context): () -> String? {
        val app = context.applicationContext
        val auth = com.google.firebase.auth.FirebaseAuth.getInstance()
        val uid = auth.currentUser?.uid
        return { auth.currentUser?.takeIf { it.uid == uid }?.let { addressName(app, it) } }
    }

    internal fun askDuringTask(context: Context, taskId: Long, question: String, url: String, sessionCode: String) {
        val pause = pausedTask?.takeIf { it.run == taskId } ?: return
        val text = question.trim()
        if (text.isEmpty() || text.length > 1_000 || pause.question?.isActive == true) return
        val debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val gateway = ModelGateway.create(url, sessionCode, debug, deviceControl = false, preferredName = accountAddress(context)) ?: return
        mutableState.value = mutableState.value.copy(taskDialogue = TaskDialogue(waiting = true))
        pause.question = scope.launch {
            val answer = try {
                val status = JSONObject().put("name", "paused_task_status").put("arguments", JSONObject())
                    .put("result", JSONObject().put("phase", pause.previousStatus))
                val payload = JSONObject().put("command", text).put("history", JSONArray(listOf(status)))
                    .put("observation", JSONObject.NULL)
                val reply = withTimeoutOrNull(20_000) { gateway.decide(payload) }
                when (reply?.name) {
                    "reply" -> decisionText(reply.arguments, "text")
                    "ask_user" -> decisionText(reply.arguments, "question")
                    "close_conversation" -> decisionText(reply.arguments, "farewell")
                    else -> null
                }
            } catch (_: GatewayException) {
                null
            }
            if (pausedTask === pause && mutableState.value.taskId == taskId) {
                mutableState.value = mutableState.value.copy(taskDialogue = TaskDialogue(
                    answer = answer ?: "Yanıt alınamadı. Göreve devam edebilir veya görevi durdurabilirsiniz.",
                ))
            }
        }
    }

    internal fun resumeAfterQuestion(taskId: Long): Boolean {
        val pause = pausedTask?.takeIf { it.run == taskId } ?: return false
        pausedTask = null
        pause.question?.cancel()
        mutableState.value = mutableState.value.copy(status = "Görev devam ediyor", taskDialogue = null)
        pause.resumed.complete(Unit)
        return true
    }

    private fun clearPause() {
        val pause = pausedTask ?: return
        pausedTask = null
        pause.question?.cancel()
        pause.resumed.cancel()
    }

    private suspend fun prompt(
        context: Context, surface: TaskSurface, deadline: TaskDeadline,
        kind: PromptKind, title: String, details: String, expiresAt: Long? = null,
        keepSurfaceOnApproval: Boolean = false,
        spokenConfirmation: String? = null,
        privateSpeech: Boolean = false,
        completedOnDevice: (suspend () -> Boolean)? = null,
    ): String {
        deadline.check()
        val response = CompletableDeferred<String>()
        pending = response
        mutableState.value = mutableState.value.copy(
            status = "Yanıtınız bekleniyor",
            pending = AgentPrompt(++nextPrompt, kind, title, details, keepSurfaceOnApproval, spokenConfirmation, privateSpeech),
            requestedConfirmation = kind == PromptKind.CONFIRM || mutableState.value.requestedConfirmation,
        )
        if (mutableState.value.deviceWorkStarted && !showTaskSurface(context, surface)) {
            response.cancel()
            pending = null
            resumeTask()
            return "decline"
        }
        val timeout = expiresAt?.let { it - SystemClock.elapsedRealtime() } ?: 180_000L
        val answer = deadline.waitForUser {
            withTimeoutOrNull(timeout) {
                coroutineScope {
                    val monitor = completedOnDevice?.let { observed ->
                        launch {
                            while (response.isActive) {
                                delay(1_500)
                                if (observed()) response.complete("resume")
                            }
                        }
                    }
                    try { response.await() } finally { monitor?.cancel() }
                }
            }
        } ?: "decline"
        pending = null
        resumeTask()
        return answer
    }

    private fun resumeTask() {
        mutableState.value = mutableState.value.copy(pending = null, status = "Görev devam ediyor")
    }

    private fun showTaskSurface(context: Context, surface: TaskSurface): Boolean = runCatching {
        if (context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return false
        val intent = when (surface) {
            TaskSurface.MAIN -> Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            TaskSurface.SYSTEM -> AssistantActivity.presentationIntent(context)
        }
        context.startActivity(intent)
    }.isSuccess

    private data class Outcome(
        val message: String,
        val keepTargetVisible: Boolean = false,
        val reason: AgentTerminalReason = AgentTerminalReason.UNVERIFIED,
        val presentResult: Boolean = true,
        val voiceFollowUp: Boolean = false,
        val spokenResult: String? = null,
        val yieldVoiceAfterResult: Boolean = keepTargetVisible,
        val privateResult: Boolean = false,
        val followUpInPanel: Boolean = false,
    )

    private class Task(
        private val app: Context,
        private val currentPhone: () -> PhoneService?,
        private val decide: suspend (JSONObject) -> ModelDecision,
        private val command: String,
        private val surface: TaskSurface,
        private val run: Long,
        conversationContext: JSONArray?,
        private var beforeDeviceWork: (() -> Unit)?,
        private val placeCarrierCall: (Context, NativeCall.Target, () -> Boolean) -> NativeCall.Dispatch,
    ) {
        private val livePhone get() = currentPhone()
        private val phone get() = livePhone ?: throw GatewayException(
            MissingScreen.forTask(app).guidance, AgentTerminalReason.ANDROID_FAILURE,
        )
        private var observation: JSONObject? = null
        private data class ConversationScope(
            val appPackage: String,
            val contact: LocalContactResolution.Unique,
            val requestedName: String,
            val grounding: String,
            val draft: String,
        )
        private var familyAlert: FamilyAlertSession? = null
        private var familyAlertUsed = false
        private var familyHelpUsed = false
        private var familyAlertNotice: String? = null
        private var conversationScope: ConversationScope? = null
        private var routineCheckIn: RoutineCheckInCandidate? = null
        private var routineWrite: RoutineWriteSession? = null
        private var scopedMessageView: ScopedMessageView? = null
        private var modelTreeObservationId: String? = null
        private var image: String? = null
        private var observationProgress: ObservationProgress? = null
        private val history = mutableListOf<JSONObject>()
        private val earlierVoiceTurns = conversationContext?.takeIf { it.length() in 1..3 }?.let {
            JSONObject().put("name", "prior_voice_turns").put("arguments", JSONObject())
                .put("result", JSONObject().put("turns", JSONArray(it.toString())))
        }
        private var fontAtStart: Double? = null
        private val taskId = UUID.randomUUID().toString()
        private var handedOff = false
        private var stoppedByUser = false
        private var effectOutcome: Outcome? = null
        private var messageEvidenceMissing = false
        private var latestClarification: String? = null
        private var acted = false
        private var planEpoch = 0L
        private var deviceWorkStarted = false
        private var revisitedChangedScreen = false
        private data class StoreRequest(val store: String, val query: String)
        private var pendingStoreRequest: StoreRequest? = null
        private data class SettingEvidence(val setting: String, val effective: Double, val changed: Boolean)
        private val settingReceipts = LinkedHashMap<String, SettingEvidence>()
        private val clockSequence = ClockSequence()
        private val sequenceAppsOpened = LinkedHashMap<String, String>()
        private val progress = TaskProgress()
        private val deadline = TaskDeadline(BuildConfig.AGENT_TASK_TIMEOUT_SECONDS * 1_000L, SystemClock::elapsedRealtime)
        private val debug = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        private var observationCount = 0
        private var explicitObservationCount = 0
        private var observationMs = 0L
        private var androidWaitMs = 0L
        private var androidActionMs = 0L
        private var gatewayRoundTripMs = 0L
        private var gatewayMeasuredMs = 0L
        private var upstreamMeasuredMs = 0L
        private var serverTimedCalls = 0
        private var timedPhoneRoundTripMs = 0L
        private var requestCount = 0
        private var imageRequestCount = 0

        suspend fun run(): Outcome {
            val started = SystemClock.elapsedRealtime()
            try {
                return runTask()
            } catch (_: BankAppAccessDenied) {
                return Outcome(BankAppPolicy.USER_MESSAGE, reason = AgentTerminalReason.UNVERIFIED, voiceFollowUp = true)
            } catch (_: TaskDeadlineReached) {
                coroutineContext.ensureActive()
                return unfinished(
                    AgentTerminalReason.LOCAL_DEADLINE,
                    "Görev için ayrılan süre doldu. Son durumu telefondan kontrol edebilirsiniz.",
                )
            } finally {
                if (debug) {
                    Log.d(
                        "AgenticDroid",
                        "Timing: task_ms=${SystemClock.elapsedRealtime() - started} requests=$requestCount image_requests=$imageRequestCount " +
                            "gateway_rtt_ms=$gatewayRoundTripMs timed_requests=$serverTimedCalls " +
                            "gateway_ms=$gatewayMeasuredMs upstream_ms=$upstreamMeasuredMs " +
                            "phone_gateway_remainder_ms=${(timedPhoneRoundTripMs - gatewayMeasuredMs).coerceAtLeast(0)} " +
                            "observations=$observationCount explicit_observations=$explicitObservationCount " +
                            "observation_ms=$observationMs android_action_ms=$androidActionMs android_wait_ms=$androidWaitMs",
                    )
                }
            }
        }

        fun withFamilyAlertNotice(outcome: Outcome): Outcome {
            if (!familyAlertUsed) return outcome
            val notice = familyAlertNotice
            return outcome.copy(message = notice?.let { outcome.message + "\n\n" + it } ?: outcome.message,
                spokenResult = outcome.spokenResult ?: outcome.message, privateResult = true)
        }
        fun reportClockSequence(outcome: Outcome): Outcome {
            if (!clockSequence.enabled) return outcome
            val settings = settingReceipts.values.filter { it.changed }.associateBy { it.setting }.values.mapNotNull {
                describeSettingEvidence(it)?.let { value -> "${value.removeSuffix(".")} olarak doğrulandı." }
            }
            val known = settings + clockSequence.dispatchedSteps() +
                sequenceAppsOpened.values.map { "$it uygulaması açıldı ve ekranda görüldü." }
            if (known.isEmpty()) return outcome
            val reason = if (clockSequence.hasDispatches && outcome.reason in setOf(
                    AgentTerminalReason.VERIFIED, AgentTerminalReason.OBSERVED, AgentTerminalReason.REPLIED,
                )
            ) AgentTerminalReason.UNVERIFIED else outcome.reason
            return outcome.copy(
                reason = reason,
                message = (known + listOf(outcome.message).filter(String::isNotBlank)).joinToString("\n"),
                spokenResult = (known + listOf(outcome.spokenResult ?: outcome.message).filter(String::isNotBlank))
                    .joinToString(" "),
            )
        }

        private suspend fun runTask(): Outcome {
            var requestedFreshEvidence = false
            coroutineScope {
                val checkIn = async { RoutineCheckIn.prepare(app) }
                val link = verifiedPairedOwnerLink(app)
                routineWrite = link?.let { RoutineWriteSession(it) } ?: GuardianRoutineTarget.session(app)
                familyAlert = link?.let { NativeFamilyAlert.prepare(app, it) }
                routineCheckIn = checkIn.await()
            }
            checkRunning()
            val account = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid
            if (account != null && familyDeviceMode(app, account) == FamilyMode.FAMILY && routineWrite == null)
                return Outcome("Aile bağlantısını doğrulayamadım. Aile panelinden yakınını seçip tekrar dene.")
            while (true) {
                checkRunning()
                val deviceActionsStarted = deviceWorkStarted || clockSequence.hasDispatches
                mutableState.value = AgentState(
                    active = true,
                    status = if (deviceActionsStarted) "Sonraki adım belirleniyor" else "Yanıt hazırlanıyor",
                    taskId = run,
                    deviceWorkStarted = deviceActionsStarted,
                )
                planEpoch = interactionEpoch
                val started = SystemClock.elapsedRealtime()
                val decision = nextDecision()
                checkRunning()
                if (deviceWorkStarted && livePhone?.hasBankForeground() == true) throw BankAppAccessDenied()
                if (planEpoch != interactionEpoch) {
                    refreshInterruptedPlan()
                    continue
                }
                image = null
                val args = decision.arguments
                if (decision.name == "open_app" && isBankTarget(args.optString("app"))) throw BankAppAccessDenied()
                val needsGui = decision.name in GUI_TOOLS ||
                    decision.name == "open_android_action" && args.optString("action") !in NATIVE_WINDOW_ACTIONS ||
                    (decision.name == "propose_action" && args.optString("kind") == "send_message")
                if (needsGui) {
                    if (livePhone == null) return Outcome(
                        MissingScreen.forTask(app).guidance,
                        reason = AgentTerminalReason.UNVERIFIED,
                    )
                    beginDeviceWork()
                }
                val result = try {
                    val actionResult = if (recheckBeforeStopping(decision)) {
                        result(false, "screen_content_changed_review_current_observation")
                    } else if (conversationScope != null && !allowedInConversationScope(decision)) {
                        result(false, "use_verified_conversation_controls")
                    } else {
                        applyDecision(decision, requestedFreshEvidence)?.let { return it }
                        executeDecision(decision)
                    }
                    if (decision.name == "finish" || decision.name == "reply") requestedFreshEvidence = true
                    actionResult
                } catch (_: StalePlan) {
                    refreshInterruptedPlan()
                    continue
                }
                if (result.optString("reason") == BankAppPolicy.REASON || result.optString("status") == BankAppPolicy.REASON) {
                    throw BankAppAccessDenied()
                }
                if (debug) {
                    val action = args.optString("type").takeIf {
                        decision.name == "interact" && it in INTERACTION_TYPES
                    }
                    Log.d(
                        "AgenticDroid",
                        "Tool: ${action ?: decision.name}, accepted: ${result.optBoolean("ok")}, " +
                            "reason: ${result.optString("reason")}, elapsed: ${SystemClock.elapsedRealtime() - started} ms",
                    )
                }
                if (effectOutcome != null) return checkNotNull(effectOutcome)
                checkRunning()
                if (stoppedByUser) return Outcome("Göreve devam edilmedi.", true, AgentTerminalReason.STOPPED)
                history += decisionHistory(decision, result)
                if (isStagnant(decision, result)) break
            }
            return unfinished(
                AgentTerminalReason.NO_PROGRESS,
                "Görev ilerlemeyince durduruldu. Son durumu telefondan kontrol edebilirsiniz.",
            )
        }

        private suspend fun applyDecision(decision: ModelDecision, requestedFreshEvidence: Boolean): Outcome? {
            return when (decision.name) {
                    "routine_read" -> {
                        if (decision.arguments.optString("view") == "next") return null
                        val read = NativeRoutines.read(app)
                        checkRunning()
                        if (planEpoch != interactionEpoch) throw StalePlan()
                        Outcome(read.message,
                            reason = if (read.observed) AgentTerminalReason.OBSERVED else AgentTerminalReason.UNVERIFIED,
                            voiceFollowUp = read.observed, spokenResult = read.message, privateResult = read.observed)
                    }
                    "calendar_read" -> {
                        val read = androidAction { NativeCalendar.read(app, decision.arguments) }
                        checkRunning()
                        if (planEpoch != interactionEpoch) throw StalePlan()
                        val observed = read.status == NativeCalendar.Status.OBSERVED
                        Outcome(
                            read.message,
                            reason = if (observed) AgentTerminalReason.OBSERVED else AgentTerminalReason.UNVERIFIED,
                            voiceFollowUp = true,
                            spokenResult = read.message,
                        )
                    }
                    "reply" -> {
                        val text = decisionText(decision.arguments, "text")
                        if (text == null) return Outcome("Asistanın yanıtı okunamadı.")
                        if (!acted && !handedOff) {
                            val reads = settingReceipts.values.distinctBy { it.setting }
                            if (reads.isNotEmpty() && observation == null) {
                                val observed = reads.mapNotNull { readSettingEvidence(it) }
                                if (observed.size == reads.size) {
                                    return Outcome(observed.joinToString(" "), reason = AgentTerminalReason.OBSERVED)
                                }
                                return Outcome("Sistem ayarının son değerini doğrulayamadım.")
                            }
                            return Outcome(
                                text, reason = AgentTerminalReason.REPLIED,
                                voiceFollowUp = true,
                            )
                        }
                        if (requestedFreshEvidence) Outcome(
                            "Görev sırasında telefonda adımlar uygulandı. Son etkiyi doğrulayamadım.",
                        ) else null
                    }
                    "close_conversation" -> {
                        val farewell = if (acted || handedOff) {
                            "Görüşmek üzere. Görevin son etkisini doğrulayamadım."
                        } else {
                            decisionText(decision.arguments, "farewell") ?: "Görüşmek üzere."
                        }
                        return Outcome(farewell, reason = AgentTerminalReason.CONVERSATION_ENDED)
                    }
                    "finish" -> if (conversationScope != null) finishConversationScope() else finish(decision.arguments).takeIf {
                        decision.arguments.optString("status") != "complete" ||
                            it.reason != AgentTerminalReason.UNVERIFIED || requestedFreshEvidence
                    }
                    else -> null
            }
        }

        private suspend fun executeDecision(decision: ModelDecision): JSONObject {
            val args = decision.arguments
            return when (decision.name) {
                    "routine_read" -> nextRoutine()
                    "family_alert" -> familyAlert(args)
                    "request_family_help" -> requestFamilyHelp(args)
                    "routine_write" -> writeRoutine(args)
                    "routine_check_in" -> checkIn(args)
                    "routine_record" -> recordCheckIn(args)
                    "reply" -> result(false, "finish_with_device_evidence_after_action")
                    "observe" -> observe(args.optString("mode"))
                    "list_apps" -> listApps(args.optString("query"))
                    "open_app" -> openApp(args)
                    "open_settings" -> openSettings(args.optString("page"))
                    "open_android_action" -> openAndroidAction(args)
                    "android_setting" -> androidSetting(args)
                    "interact" -> interact(args)
                    "wait_for" -> waitFor(args)
                    "ask_user" -> ask(args.optString("question"))
                    "handoff" -> handoff(args.optString("instruction"))
                    "propose_action" -> proposeAction(args)
                    "finish" -> result(false, "completion_evidence_not_verified")
                        .put("next", "observe_current_state_or_report_partial")
                    else -> result(false, "unknown_tool")
            }
        }

        private suspend fun refreshInterruptedPlan() {
            observation = null
            image = null
            if (deviceWorkStarted && livePhone != null) refresh()
        }

        private suspend fun recheckBeforeStopping(decision: ModelDecision): Boolean {
            if (revisitedChangedScreen || !deviceWorkStarted || livePhone == null || conversationScope != null) return false
            if (decision.name != "handoff" && !(decision.name == "finish" && decision.arguments.optString("status") != "complete")) return false
            val before = observation ?: return false
            val previousNodes = before.optJSONArray("nodes") ?: return false
            val after = refresh() ?: return false
            if (after.optString("package") != before.optString("package") || after.optInt("windowId") != before.optInt("windowId")) return false
            val currentNodes = after.optJSONArray("nodes") ?: return false
            if (currentNodes.length() == 0 || previousNodes.toString() == currentNodes.toString()) return false
            revisitedChangedScreen = true
            return true
        }

        private fun unfinished(reason: AgentTerminalReason, message: String): Outcome =
            effectOutcome ?: Outcome(message, reason = reason)

        private suspend fun beginDeviceWork(captureInitialScreen: Boolean = true) {
            if (deviceWorkStarted) return
            checkRunning()
            deviceWorkStarted = true
            mutableState.value = mutableState.value.copy(deviceWorkStarted = true)
            beforeDeviceWork?.invoke()
            beforeDeviceWork = null
            livePhone?.apply {
                clearMessageState()
                showStop(::stop)
                fontAtStart = readFontScale()
            }
            if (captureInitialScreen && livePhone != null) awaitTarget()
        }

        private var retriedConnection = false

        private suspend fun nextDecision(): ModelDecision = try {
            modelDecision(decisionRequest())
        } catch (failure: GatewayException) {
            if (!failure.retryableTransport || retriedConnection) throw failure
            retriedConnection = true
            mutableState.value = mutableState.value.copy(status = "Bağlantı yeniden deneniyor")
            deadline.run { delay(1_500) }
            checkRunning()
            if (deviceWorkStarted && livePhone != null) refresh()
            modelDecision(decisionRequest())
        }

        private fun decisionRequest(): JSONObject {
            observation?.put("availableModes", availableModes())
            val context = listOfNotNull(earlierVoiceTurns) + history.takeLast(if (earlierVoiceTurns == null) 18 else 17)
            return JSONObject().put("command", command)
                .apply {
                    if (familyAlert?.riskEnabled == true && !familyAlertUsed) put("family_alert_available", true)
                    if (familyAlert != null && !familyHelpUsed) put("family_help_available", true)
                    if (routineWrite != null) {
                        put("routine_write_available", true)
                        put("routine_today", LocalDate.now(routineZone).toString())
                        if (routineWrite?.guardian == true) {
                            put("routine_role", "guardian")
                            put("recent_routine", routineWrite?.link?.let(RecentRoutine::get) != null)
                        }
                    }
                    val candidate = routineCheckIn
                    val phase = candidate?.token?.phase
                    if (candidate != null && phase != null && !acted && !handedOff) {
                        put("routine_context", JSONObject().put("ref", candidate.token.ref).put("phase", phase))
                    }
                }
                .put("history", JSONArray(context))
                .put("observation", observation ?: JSONObject.NULL)
                .put("image", image ?: JSONObject.NULL)
        }

        private fun decisionHistory(decision: ModelDecision, outcome: JSONObject): JSONObject {
            val scope = conversationScope
            val publishedResult = if (scope == null) outcome else {
                result(outcome.optBoolean("ok"), outcome.optString("reason")).apply {
                    if (decision.name == "interact") InteractionRecovery.from(outcome)?.addTo(this)
                    if (outcome.optString("recipientEvidence") == "open_recipient_details_and_return") {
                        put("recipientEvidence", "open_recipient_details_and_return")
                    }
                    if (outcome.optString("reason") == "verified_conversation_visible") {
                        put("requestedDraft", scope.draft)
                    }
                }
            }
            val arguments = if (scope == null) decision.arguments else JSONObject()
            return JSONObject().put("name", decision.name).put("arguments", arguments).put("result", publishedResult)
        }

        private fun allowedInConversationScope(decision: ModelDecision): Boolean {
            val scope = conversationScope ?: return true
            val args = decision.arguments
            if (decision.name in setOf("observe", "finish", "close_conversation")) return true
            val view = scopedMessageView ?: return false
            if (args.optString("observationId") != view.observation.optString("id")) return false
            fun matches(key: String, expected: String?): Boolean = expected != null && args.optString(key) == expected
            return when (decision.name) {
                "interact" -> when (args.optString("type")) {
                    "set_text" -> matches("nodeId", view.composerId) && args.optString("text") == scope.draft
                    "click" -> matches("nodeId", view.profileClickId)
                    "back" -> view.inProfile
                    else -> false
                }
                "propose_action" -> args.optString("kind") == "send_message" &&
                    matches("controlId", view.sendId) && matches("recipientId", view.recipientId) &&
                    matches("contentId", view.composerId)
                else -> false
            }
        }

        private suspend fun finishConversationScope(): Outcome {
            val scope = checkNotNull(conversationScope)
            val current = refresh()
            val draft = scopedMessageView?.composerId?.let { id -> current?.let { findNode(it, id) } }
            val ready = draft?.optString("text") == scope.draft
            val message = if (ready) "Taslak hazır. Mesaj gönderilmedi." else "Mesaj gönderilmedi."
            return Outcome(
                message, reason = if (ready) AgentTerminalReason.OBSERVED else AgentTerminalReason.UNVERIFIED,
                spokenResult = message, voiceFollowUp = true,
            )
        }

        private suspend fun modelDecision(request: JSONObject): ModelDecision {
            val started = SystemClock.elapsedRealtime()
            requestCount++
            if (!request.isNull("image")) imageRequestCount++
            try {
                return deadline.run { decide(request) }.also { decision ->
                    modelTreeObservationId = request.optJSONObject("observation")
                        ?.takeIf { it.has("nodes") }?.opt("id") as? String
                    val timing = decision.serverTiming
                    if (timing.gatewayMs != null && timing.upstreamMs != null) {
                        serverTimedCalls++
                        gatewayMeasuredMs += timing.gatewayMs
                        upstreamMeasuredMs += timing.upstreamMs
                        timedPhoneRoundTripMs += SystemClock.elapsedRealtime() - started
                    }
                }
            } finally {
                gatewayRoundTripMs += SystemClock.elapsedRealtime() - started
            }
        }

        private suspend fun checkRunning() {
            coroutineContext.ensureActive()
            val pause = pausedTask?.takeIf { it.run == run }
            if (pause != null) {
                val resumed = deadline.waitForUser { withTimeoutOrNull(90_000) { pause.resumed.await() } }
                if (resumed == null) throw GatewayException("Bekleyen görev sona erdi.", AgentTerminalReason.STOPPED)
                observation = null
                image = null
                livePhone?.invalidateObservation()
            }
            if (app.getSystemService(KeyguardManager::class.java).isKeyguardLocked) throw GatewayException(
                "Telefon kilitlendiği için görev durduruldu.", AgentTerminalReason.STOPPED,
            )
            deadline.check()
        }

        private suspend fun refresh(mode: String = "tree", explicit: Boolean = false): JSONObject? {
            val started = SystemClock.elapsedRealtime()
            observationCount++
            if (explicit) explicitObservationCount++
            try {
                val scope = conversationScope
                val raw = deadline.run { phone.observe(if (scope == null) mode else "tree") }
                if (raw?.optString("reason") == BankAppPolicy.REASON) {
                    observation = null
                    image = null
                    scopedMessageView = null
                    throw BankAppAccessDenied()
                }
                scopedMessageView = scope?.let {
                    val id = raw?.takeIf { current -> current.optString("package") == scope.appPackage }
                        ?.opt("id") as? String
                    id?.let { phone.scopedMessageView(it, scope.contact.displayName, scope.draft, scope.requestedName) }
                }
                val snapshot = if (scope == null) raw else scopedMessageView?.observation
                image = snapshot?.remove("image") as? String
                snapshot?.remove("imageSensitivitySource")
                snapshot?.put("fontScale", readFontScale())
                fontAtStart?.let { snapshot?.put("taskStartFontScale", it) }
                observation = snapshot
                val imageDigest = image?.let {
                    Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(it.toByteArray()))
                }
                observationProgress = progress.observe(progressScreen(), snapshot?.has("nodes") == true, imageDigest, explicit)
                return snapshot
            } finally {
                observationMs += SystemClock.elapsedRealtime() - started
            }
        }

        private suspend fun waitForAndroid(durationMs: Long) {
            val started = SystemClock.elapsedRealtime()
            try {
                deadline.run { delay(durationMs) }
            } finally {
                androidWaitMs += SystemClock.elapsedRealtime() - started
            }
        }

        private suspend fun <T> androidAction(action: suspend () -> T): T {
            checkRunning()
            if (planEpoch != interactionEpoch) throw StalePlan()
            if (deviceWorkStarted && livePhone?.hasBankForeground() == true) throw BankAppAccessDenied()
            val started = SystemClock.elapsedRealtime()
            try {
                return deadline.run(action)
            } finally {
                androidActionMs += SystemClock.elapsedRealtime() - started
            }
        }

        private suspend fun awaitTarget(exactPackage: String? = null, requireObservationId: Boolean = false): JSONObject? =
            withTimeoutOrNull(4_000) {
                do {
                    checkRunning()
                    waitForAndroid(150)
                    val current = refresh()
                    val currentPackage = current?.optString("package")
                    if (current != null && (exactPackage == null || exactPackage == currentPackage) &&
                        (!requireObservationId || !current.isNull("id"))) {
                        return@withTimeoutOrNull current
                    }
                } while (true)
                @Suppress("UNREACHABLE_CODE")
                null
            }

        private suspend fun observe(mode: String): JSONObject {
            if (mode !in setOf("tree", "image", "both")) return result(false, "unknown_observation_mode")
            // Fetch the complement atomically with the tree, under a single current observation ID.
            val captureMode = if (mode == "image" && observation?.has("nodes") == true) "both" else mode
            val snapshot = refresh(captureMode, explicit = true)
            val treeAvailable = (snapshot?.optJSONArray("nodes")?.length() ?: 0) > 0
            val imageUnavailableReason = snapshot?.optString("imageUnavailableReason")?.takeIf(String::isNotEmpty)
            if (debug && mode != "tree" && image == null) {
                Log.d("AgenticDroid", "Observation: mode=$mode tree_available=$treeAvailable " +
                    "image_failure=${imageUnavailableReason ?: "window_unavailable"}")
            }
            val outcome = when {
                snapshot == null -> result(false, "window_unavailable")
                snapshot.isNull("id") -> result(false, snapshot.optString("reason", "window_unavailable"))
                image == null && mode == "both" && treeAvailable -> result(true, "tree_only")
                image == null && mode != "tree" -> result(false, "image_unavailable")
                else -> result(true, "observed")
            }
            snapshot?.opt("id")?.takeUnless { it == JSONObject.NULL }?.let { outcome.put("observationId", it) }
            imageUnavailableReason?.let { outcome.put("imageUnavailableReason", it) }
            return outcome.put("availableModes", availableModes()).apply {
                observationProgress?.let {
                    put("treeComparison", it.tree.wireValue)
                    put("imageComparison", it.image.wireValue)
                    put("sameScreenReads", it.sameScreenReads)
                }
            }
        }

        private fun availableModes() = JSONArray().apply {
            val hasTree = observation?.has("nodes") == true
            val hasImage = image != null
            if (hasTree) put("tree")
            if (hasImage) put("image")
            if (hasTree && hasImage) put("both")
        }

        private suspend fun interact(args: JSONObject): JSONObject {
            val type = args.optString("type")
            if (type !in INTERACTION_TYPES) {
                return result(false, "unsupported_interaction")
            }
            val observationId = args.optString("observationId")
            if (observationId.isEmpty()) return result(false, "observation_required")
            val scaleBefore = readFontScale()
            val observedScale = observation?.takeIf { it.optString("id") == observationId }
                ?.optDouble("fontScale")?.takeIf { it.isFinite() }
            if (observedScale != null && scaleBefore != observedScale) {
                val current = refresh()
                return result(false, "state_changed_since_observation")
                    .put("fontScaleBefore", observedScale)
                    .put("fontScaleAfter", current?.optDouble("fontScale") ?: scaleBefore)
                    .put("observationId", current?.optString("id") ?: JSONObject.NULL)
            }
            val executed = androidAction { phone.execute(observationId, args, taskId) }
            if (executed.optString("reason") == BankAppPolicy.REASON) throw BankAppAccessDenied()
            checkRunning()
            val needsFreshTarget = executed.optString("reason") in CHANGED_TARGET_REASONS
            if (executed.optBoolean("ok")) {
                acted = true
                waitForAndroid(650)
            } else if (needsFreshTarget) {
                waitForAndroid(150)
            }
            val current = refresh(if (needsFreshTarget && type == "tap") "both" else "tree")
            if (needsFreshTarget) executed.put("observationId", current?.opt("id") ?: JSONObject.NULL)
            val scaleAfter = current?.optDouble("fontScale") ?: readFontScale()
            if (scaleBefore != scaleAfter) {
                executed.put("fontScaleBefore", scaleBefore).put("fontScaleAfter", scaleAfter)
            }
            return executed
        }

        private suspend fun waitFor(args: JSONObject): JSONObject {
            val initial = observation?.takeUnless { it.isNull("id") }
                ?: return result(false, "window_unavailable")
            if (initial.optString("id") != args.optString("observationId")) {
                return result(false, "stale_observation")
            }
            val condition = args.optString("condition")
            val text = args.optString("text").trim()
            if (condition !in setOf("window_change", "node_visible", "node_hidden") ||
                (condition != "window_change" && text.isEmpty())
            ) return result(false, "invalid_condition")

            val timeout = args.optLong("timeoutMs", 2_000).coerceIn(1, 5_000)
            val started = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - started < timeout) {
                checkRunning()
                val current = refresh()?.takeUnless { it.isNull("id") }
                if (current != null && matchesWaitCondition(initial, current, condition, text)) {
                    return result(true, "condition_met").put("observationId", current.optString("id"))
                }
                val remaining = timeout - (SystemClock.elapsedRealtime() - started)
                if (remaining > 0) waitForAndroid(minOf(remaining, 250))
            }
            return result(false, "condition_not_met")
        }

        private fun matchesWaitCondition(initial: JSONObject, current: JSONObject, condition: String, text: String): Boolean {
            val sameWindow = current.optInt("windowId") == initial.optInt("windowId") &&
                current.optString("package") == initial.optString("package")
            if (condition == "window_change") return !sameWindow
            if (!sameWindow) return false
            val nodes = current.optJSONArray("nodes") ?: return false
            val visible = (0 until nodes.length()).asSequence().mapNotNull(nodes::optJSONObject).any {
                text == it.optString("text").trim() || text == it.optString("label").trim()
            }
            return if (condition == "node_visible") visible else !current.optBoolean("truncated") && !visible
        }

        private data class Launchable(val packageName: String, val activityName: String, val label: String, val bankApp: Boolean)

        private fun apps(): List<Launchable> {
            val packages = app.packageManager
            val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            return packages.queryIntentActivities(launch, PackageManager.ResolveInfoFlags.of(0))
                .map { route ->
                    val activity = route.activityInfo
                    val label = route.loadLabel(packages).toString()
                    val bankApp = BankAppPolicy.isBankActivity(packages, route)
                    Launchable(activity.packageName, activity.name, label, bankApp)
                }
                .filter { it.packageName != app.packageName }
                .distinctBy { it.packageName }
                .sortedBy { it.label }
        }

        private fun listApps(query: String): JSONObject {
            val term = query.trim()
            if (isBankTarget(term)) throw BankAppAccessDenied()
            val apps = apps()
            val discovered = apps.filter {
                it.label.contains(term, ignoreCase = true) || it.packageName.contains(term, ignoreCase = true)
            }
            val matches = discovered.filterNot { it.bankApp }
                .sortedByDescending { it.label.equals(term, ignoreCase = true) || it.packageName.equals(term, ignoreCase = true) }
            if (term.isNotEmpty() && matches.isEmpty() && discovered.isNotEmpty()) throw BankAppAccessDenied()
            return result(true, "launchable_apps").put("moreMatches", matches.size > 12)
                .put("apps", JSONArray(matches.take(12).map { JSONObject().put("app", it.label).put("package", it.packageName) }))
                .apply {
                    if (matches.isEmpty() && term.isNotBlank()) {
                        val store = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://search").buildUpon()
                            .appendQueryParameter("q", term).build())
                        val resolved = app.packageManager.resolveActivity(store, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
                        val storeApp = apps.singleOrNull { !it.bankApp && it.packageName == resolved?.activityInfo?.packageName }
                        if (storeApp != null) put("storeSearch", JSONObject().put("action", "search_content")
                            .put("app", storeApp.packageName).put("query", term))
                    }
                }
        }

        private suspend fun openApp(args: JSONObject): JSONObject {
            val name = args.optString("app")
            val target = findLaunchable(name) ?: return result(false, "app_not_unique_or_unavailable")
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(target.packageName, target.activityName)
            val source = args.optJSONObject("source")
            if (source == null && args.has("source")) return result(false, "source_text_unavailable")

            var sourceText: String? = null
            val launched = launch(intent) {
                if (source != null) sourceText = appSourceText(source, target.packageName)
                source == null || sourceText != null
            }
            if (launched == null) {
                if (source == null || sourceText != null) return result(false, "launch_unavailable")
                refresh()
                return result(false, "source_text_unavailable")
            }
            val visible = awaitTarget(target.packageName)
            acted = acted || visible != null
            if (visible != null && clockSequence.enabled) sequenceAppsOpened[target.packageName] = target.label
            return result(visible != null, if (visible == null) "app_not_visible" else "app_open").apply {
                if (visible != null && !visible.isNull("id")) sourceText?.let { put("sourceText", it) }
            }
        }

        private fun isBankTarget(name: String): Boolean = BankAppPolicy.isBankName(name) || BankAppPolicy.isBankPackage(name)

        private fun findLaunchable(name: String): Launchable? {
            if (isBankTarget(name)) throw BankAppAccessDenied()
            val matches = apps().filter { it.packageName == name || it.label.equals(name, ignoreCase = true) }
            if (matches.any { it.bankApp }) throw BankAppAccessDenied()
            return matches.singleOrNull()
        }

        private fun appSourceText(source: JSONObject, targetPackage: String): String? {
            fun reject(reason: AppSourceRejection): Nothing? {
                if (debug) Log.d("AgenticDroid", "App source rejected: ${reason.name}")
                return null
            }
            val observationId = source.opt("observationId") as? String
                ?: return reject(AppSourceRejection.INVALID_REFERENCE)
            val nodeId = source.opt("nodeId") as? String ?: return reject(AppSourceRejection.INVALID_REFERENCE)
            if (observationId != modelTreeObservationId) return reject(AppSourceRejection.TREE_NOT_SENT)
            val snapshot = observation?.takeIf { it.opt("id") == observationId }
                ?: return reject(AppSourceRejection.TREE_NO_LONGER_CURRENT)
            if (snapshot.optString("package") == targetPackage) return reject(AppSourceRejection.SAME_PACKAGE)
            val text = (findNode(snapshot, nodeId)?.opt("text") as? String)
                ?.takeIf { it.isNotBlank() } ?: return reject(AppSourceRejection.SERIALIZED_TEXT_MISSING)
            phone.appSourceRejection(observationId, nodeId, text)?.let { return reject(it) }
            return text
        }

        private suspend fun openSettings(page: String): JSONObject {
            val action = when (page) {
                "display" -> Settings.ACTION_DISPLAY_SETTINGS
                "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
                "sound" -> Settings.ACTION_SOUND_SETTINGS
                "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
                else -> return result(false, "unsupported_settings_page")
            }
            val intent = Intent(action)
            val target = intent.resolveActivity(app.packageManager)?.packageName
            launch(intent) ?: return result(false, "settings_unavailable")
            waitForAndroid(350)
            val visible = awaitTarget(target)
            acted = acted || visible != null
            return result(visible != null, if (visible == null) "settings_not_visible" else "settings_open")
        }

        private suspend fun launch(intent: Intent, beforeLaunch: () -> Boolean = { true }): Unit? = androidAction {
            if (BankAppPolicy.isBlockedIntent(app.packageManager, intent)) throw BankAppAccessDenied()
            if (!beforeLaunch()) return@androidAction null
            runCatching {
                phone.clearMessageState()
                app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.getOrNull()
        }

        private suspend fun openAndroidAction(args: JSONObject): JSONObject {
            checkRunning()
            val action = args.optString("action")
            if (action == "settings") return openSettings(args.optString("page"))
            if (action in NATIVE_WINDOW_ACTIONS) return openNativeWindow(action, args)
            val before = refresh().dailyActionWindow()
            val opened = androidAction {
                AndroidDailyActions.open(app, args) {
                    PhoneService.instance === phone && !app.getSystemService(KeyguardManager::class.java).isKeyguardLocked
                }
            }
            if (opened.optBoolean("ok")) {
                acted = true
                phone.clearMessageState()
                phone.invalidateObservation()
                val visible = awaitDailyActionTransition(before)
                opened.put("visibleApp", visible?.appPackage ?: JSONObject.NULL)
                    .put("windowChanged", visible != null)
                    .put("foregroundChanged", visible != null && visible.appPackage != before?.appPackage)
                visible?.let { opened.put("observationId", it.observationId) }
            }
            return opened
        }

        private suspend fun openNativeWindow(action: String, args: JSONObject): JSONObject {
            if (action == "open_conversation") return openConversation(args)
            val target = if (action in NativeContentSearch.actions) {
                val appName = args.optString("app")
                findLaunchable(appName)
                    ?: return result(false, "app_not_unique_or_unavailable")
            } else null
            val before = observation.dailyActionWindow()
            beginDeviceWork(captureInitialScreen = false)
            val opened = androidAction {
                val canLaunch = {
                    generation == run && pausedTask == null &&
                        !app.getSystemService(KeyguardManager::class.java).isKeyguardLocked
                }
                if (target != null) {
                    NativeContentSearch.open(app, action, target.packageName, args.optString("query"), canLaunch)
                } else {
                    AndroidDailyActions.open(app, args, canLaunch)
                }
            }
            if (!opened.optBoolean("ok")) return opened
            pendingStoreRequest = target?.takeIf { opened.optBoolean("installationControlledByStore") }?.let {
                StoreRequest(it.packageName, args.optString("query").trim())
            }
            acted = true
            livePhone?.let {
                it.clearMessageState()
                it.invalidateObservation()
                observation = null
                image = null
                val visible = if (target != null) awaitTarget(target.packageName).dailyActionWindow()
                    else awaitDailyActionTransition(before)
                visible?.let { current ->
                    opened.put("visibleApp", current.appPackage).put("observationId", current.observationId)
                }
            }
            return opened
        }

        private suspend fun openConversation(args: JSONObject): JSONObject {
            if (livePhone == null) return result(false, "conversation_accessibility_required")
            val packageName = findLaunchable(args.optString("app"))?.packageName
                ?: return result(false, "app_not_unique_or_unavailable")
            if (!NativeConversation.supports(packageName)) return result(false, "conversation_route_unavailable")
            val draft = args.optString("draft")
            if (draft.isBlank() || draft.length > 240 || hasHiddenControls(draft, allowMultiline = true)) {
                return result(false, "invalid_message_draft")
            }
            val name = args.optString("contact_name")
            val grounding = latestClarification?.takeIf { groundedContactMention(name, listOf(it)) != null } ?: command
            val contact = androidAction { resolveLocalContact(app, name, listOf(grounding)) }
            if (contact !is LocalContactResolution.Unique) return result(false, "local_contact_${contact.status}")
            checkRunning()
            if (planEpoch != interactionEpoch) throw StalePlan()
            conversationScope = ConversationScope(packageName, contact, name, grounding, draft)
            history.clear()
            observation = null
            image = null
            modelTreeObservationId = null
            beginDeviceWork(captureInitialScreen = false)
            val launched = androidAction {
                NativeConversation.open(app, packageName, contact) {
                    generation == run && pausedTask == null &&
                        !app.getSystemService(KeyguardManager::class.java).isKeyguardLocked
                }
            }
            acted = acted || launched
            if (launched && awaitTarget(packageName) != null) return result(true, "verified_conversation_visible")
            effectOutcome = Outcome(
                "Doğru sohbeti ve yazma alanını doğrulayamadım. Mesaj gönderilmedi.",
                spokenResult = "Sohbeti doğrulayamadım. Mesaj göndermedim.",
                voiceFollowUp = true,
            )
            return result(false, "conversation_scope_unavailable")
        }

        private suspend fun awaitDailyActionTransition(before: DailyActionWindow?): DailyActionWindow? {
            if (before == null) {
                waitForAndroid(350)
                refresh()
                return null
            }
            return withTimeoutOrNull(2_000) {
                var visible: DailyActionWindow?
                do {
                    checkRunning()
                    waitForAndroid(150)
                    visible = before.transitionTo(refresh().dailyActionWindow())
                } while (visible == null)
                visible
            }
        }

        private fun JSONObject?.dailyActionWindow(): DailyActionWindow? {
            val observationId = this?.opt("id") as? String ?: return null
            val appPackage = opt("package") as? String ?: return null
            val windowId = opt("windowId") as? Int ?: return null
            return DailyActionWindow(observationId, appPackage, windowId)
        }

        private suspend fun androidSetting(args: JSONObject): JSONObject {
            val answer = androidAction {
                NativeSettings.execute(app, args) {
                    generation == run && pausedTask == null &&
                        !app.getSystemService(KeyguardManager::class.java).isKeyguardLocked
                }
            }
            val after = answer.optDouble("after")
            val setting = args.optString("setting")
            if (answer.optBoolean("attempted")) {
                acted = true
                if (!answer.optBoolean("ok")) {
                    effectOutcome = Outcome("Ayar değişikliği istendi. Son değeri doğrulayamadım, telefondaki ayarı kontrol edebilirsiniz.")
                    return answer
                }
            }
            if (answer.optBoolean("ok") && after.isFinite()) {
                val receipt = UUID.randomUUID().toString()
                val changed = answer.optBoolean("verifiedChanged")
                while (settingReceipts.size >= 6) settingReceipts.remove(settingReceipts.keys.first())
                settingReceipts[receipt] = SettingEvidence(setting, after, changed)
                acted = acted || changed
                answer.put("receipt", receipt)
                if (changed && deviceWorkStarted) refresh()
            }
            return answer
        }

        private suspend fun readSettingEvidence(receipt: SettingEvidence): String? {
            val read = androidAction { NativeSettings.execute(app, JSONObject().put("setting", receipt.setting)) { false } }
            if (!read.optBoolean("ok") || read.optDouble("after") != receipt.effective) return null
            return describeSettingEvidence(receipt)
        }

        private fun describeSettingEvidence(receipt: SettingEvidence): String? {
            val percent = (receipt.effective * if (receipt.setting == "font_scale") 100 else 1).roundToInt()
            val name = when (receipt.setting) {
                "font_scale" -> "Sistem yazı ölçeği"
                "media_volume" -> "Medya sesi"
                "brightness" -> "Sistem parlaklık ayarı"
                else -> return null
            }
            return "$name %$percent."
        }

        private suspend fun familyAlert(args: JSONObject): JSONObject {
            val session = familyAlert?.takeIf { it.riskEnabled } ?: return result(false, "family_alert_unavailable")
            if (familyAlertUsed) return result(false, "family_alert_already_attempted")
            familyAlertUsed = true
            val quote = args.optString("quote")
            if (!familyAlertQuote(command, quote)) return result(false, "family_alert_invalid_quote")
            checkRunning()
            if (planEpoch != interactionEpoch) throw StalePlan()
            val saved = NativeFamilyAlert.record(app, session, command, quote)
            checkRunning()
            if (planEpoch != interactionEpoch) throw StalePlan()
            familyAlertNotice = if (saved) null
                else "Aile paylaşımının kaydedilip kaydedilmediğini doğrulayamadım."
            return result(saved, if (saved) "family_alert_saved" else "family_alert_unverified")
        }

        private suspend fun requestFamilyHelp(args: JSONObject): JSONObject {
            val session = familyAlert ?: return result(false, "family_help_unavailable")
            if (familyHelpUsed) return result(false, "family_help_already_attempted")
            val proposal = FamilyHelpProposal.fromCommand(session, command, args.optString("quote"))
                ?: return result(false, "family_help_invalid_quote")
            val clarification = history.lastOrNull()?.takeIf { it.optString("name") == "ask_user" }
            val linked = linkedFamilyChoice(clarification?.optJSONObject("arguments")?.optString("question"), latestClarification)
            familyHelpUsed = true
            familyAlertUsed = true
            return runDeviceAction(
                review = if (proposal.explicitDestination || linked) null else LocalReview(
                    "Mesaj eşleşmiş aile üyene mi gitsin?", proposal.details,
                    "Eşleşmiş aile üyene şu mesajı iletmemi istiyor musun? ${proposal.quote}"),
                requested = "Yardım isteği aile paneline kaydedildi.",
                unavailable = "Yardım isteğinin aile paneline kaydedildiğini doğrulayamadım.",
                spokenRequested = "Yardım isteğini aile paneline kaydettim.",
                spokenUnavailable = "Yardım isteğinin kaydedildiğini doğrulayamadım.",
            ) { approvalIsCurrent ->
                val authorized = { approvalIsCurrent() && planEpoch == interactionEpoch }
                when {
                    !authorized() -> NativeDispatch.CANCELLED
                    NativeFamilyAlert.recordHelp(app, proposal, command, authorized) -> NativeDispatch.VERIFIED
                    else -> NativeDispatch.UNAVAILABLE
                }
            }
        }

        private suspend fun writeRoutine(args: JSONObject): JSONObject {
            val session = routineWrite ?: return result(false, "routine_write_unavailable")
            val request = routineWriteRequest(args) ?: return result(false, "invalid_arguments")
            val userAnswers = history.takeLast(if (earlierVoiceTurns == null) 18 else 17).mapNotNull { entry ->
                if (entry.optString("name") != "ask_user") return@mapNotNull null
                val reply = entry.optJSONObject("result") ?: return@mapNotNull null
                (reply.opt("answer") as? String)?.takeIf { reply.optBoolean("ok") }
            }
            val evidence = (listOf(command) + userAnswers).joinToString("\n")
            val prepared = androidAction { NativeRoutineWriter.propose(app, session, evidence, request) }
            checkRunning()
            if (planEpoch != interactionEpoch) throw StalePlan()
            val proposal = when (prepared) {
                is RoutineWriteResolution.Ready -> prepared.proposal
                is RoutineWriteResolution.Rejected -> return result(false, prepared.reason.code)
            }
            val adding = proposal.before == null
            val saved = if (proposal.session.guardian) {
                val time = routineTime(proposal.after.minute)
                if (adding) "“${proposal.after.title}” rutinini saat $time için ekledim."
                else "“${proposal.after.title}” rutinini güncelledim. Saati $time."
            } else if (adding) "Rutin planınıza eklendi." else "Rutin planınız güncellendi."
            val unverified = "Rutin planının kaydedildiğini doğrulayamadım. Rutinlerim ekranından kontrol edebilirsiniz."
            // A pronoun carries no medical information to the model. Use the verified revision's local
            // classification for a schedule-only edit; changing its title or instructions is reassessed.
            val priorSensitivity = proposal.beforeFields?.get("healthRelated") as? Boolean
                ?: RecentRoutine.sensitive(session.link, proposal.before)
            val existingScheduleOnly = proposal.before != null && request.title == null && request.detail == null
            val sensitive = medicalRoutine(evidence) ||
                (if (existingScheduleOnly && priorSensitivity != null) priorSensitivity else request.healthRelated) ||
                priorSensitivity == true ||
                listOfNotNull(proposal.before, proposal.after).any { medicalRoutine(it.title + " " + it.detail) }
            val needsReview = sensitive
            return runDeviceAction(
                review = if (needsReview) LocalReview(if (adding) "Rutin eklensin mi?" else "Rutin güncellensin mi?",
                    proposal.details, proposal.spokenReview) else null,
                requested = saved,
                unavailable = unverified,
                followUpInPanel = session.guardian && adding && !needsReview,
                privateVerifiedResult = session.guardian,
                spokenRequested = saved,
                spokenUnavailable = unverified,
            ) { approvalIsCurrent ->
                val authorized = { approvalIsCurrent() && planEpoch == interactionEpoch }
                when {
                    !authorized() -> NativeDispatch.CANCELLED
                    NativeRoutineWriter.commit(app, proposal, sensitive, authorized) -> {
                        if (session.guardian) RecentRoutine.remember(session.link, proposal.after, sensitive)
                        NativeDispatch.VERIFIED
                    }
                    else -> NativeDispatch.UNAVAILABLE
                }
            }
        }

        private fun routineWriteRequest(args: JSONObject): RoutineWriteRequest? {
            val values = args.keys().asSequence().associateWith { args.opt(it) }
            if (values.any { (field, value) ->
                    when (field) {
                        "operation", "targetTitle", "title", "detail", "recipient" -> value !is String
                        "useRecent", "healthRelated" -> value !is Boolean
                        "minute", "days" -> value !is Int
                        "onDay" -> value !is Int && value !is Long
                        else -> true
                    }
                }
            ) return null
            return RoutineWriteRequest(
                operation = values["operation"] as? String ?: return null,
                targetTitle = values["targetTitle"] as? String,
                title = values["title"] as? String,
                detail = values["detail"] as? String,
                minute = values["minute"] as? Int,
                days = values["days"] as? Int,
                onDay = (values["onDay"] as? Number)?.toLong(),
                useRecent = values["useRecent"] == true,
                recipient = values["recipient"] as? String,
                healthRelated = values["healthRelated"] != false,
            )
        }

        private suspend fun nextRoutine(): JSONObject {
            val read = NativeRoutines.read(app, next = true)
            checkRunning()
            if (planEpoch != interactionEpoch) throw StalePlan()
            val next = read.next
            if (next == null) {
                effectOutcome = Outcome(read.message, reason = if (read.observed) AgentTerminalReason.OBSERVED
                    else AgentTerminalReason.UNVERIFIED, spokenResult = read.message, privateResult = true)
                return result(read.observed, "routine_lookup_finished")
            }
            routineCheckIn?.token?.revoke()
            routineCheckIn = next
            return checkIn(JSONObject().put("ref", next.token.ref).put("reply", "Sıradaki rutinin"))
        }

        private suspend fun checkIn(args: JSONObject): JSONObject {
            val candidate = routineCheckIn ?: return result(false, "routine_unavailable")
            val reply = decisionText(args, "reply") ?: return result(false, "invalid_reply")
            if (acted || handedOff || !candidate.token.beginQuestion(args.optString("ref"))) {
                candidate.token.revoke()
                return result(false, "routine_unavailable")
            }
            if (!RoutineCheckIn.verify(app, candidate)) {
                candidate.token.revoke()
                checkRunning()
                if (planEpoch != interactionEpoch) throw StalePlan()
                routineCheckIn = RoutineCheckIn.prepare(app, exclude = candidate.occurrence)
                return result(false, "routine_unavailable")
            }
            checkRunning()
            if (planEpoch != interactionEpoch) { candidate.token.revoke(); throw StalePlan() }
            val routine = candidate.verified?.second ?: return result(false, "routine_unavailable")
            if (!candidate.onDemand && !RoutineCheckIn.claim(candidate)) { candidate.token.revoke(); return result(false, "routine_unavailable") }
            val effective = RoutineReminder.snoozedUntil(app, candidate.occurrence)?.atZone(routineZone)
            val at = effective?.let { routineTime(it.hour * 60 + it.minute) } ?: routineTime(routine.minute)
            val details = if (candidate.onDemand) "${routine.title}, saat $at. Tamamladın mı, ertelemek mi istersin?"
                else "$reply\n\n$at ${routine.title}. Tamamladın mı?"
            val answer = prompt(livePhone ?: app, surface, deadline, PromptKind.QUESTION,
                if (candidate.onDemand) "Sıradaki rutinin" else "Rutininin zamanı", details, privateSpeech = true)
            checkRunning()
            if (planEpoch != interactionEpoch) { candidate.token.revoke(); throw StalePlan() }
            candidate.token.answer(answer)
            return if (candidate.token.phase == "answered") result(true, "user_response").put("answer", answer)
            else result(false, "routine_dismissed")
        }

        private suspend fun recordCheckIn(args: JSONObject): JSONObject {
            val candidate = routineCheckIn ?: return result(false, "routine_unavailable")
            val status = args.optString("status")
            if (!candidate.token.consume(args.optString("ref"), status, args.optString("quote"))) {
                return result(false, "routine_authorization_expired")
            }
            checkRunning()
            if (planEpoch != interactionEpoch) throw StalePlan()
            val snooze = if (status == "snooze_10m") RoutineCheckIn.snooze(app, candidate) else null
            val saved = if (snooze != null) snooze == RoutineSnoozeResult.SCHEDULED else RoutineCheckIn.record(app, candidate, status)
            checkRunning()
            if (planEpoch != interactionEpoch) throw StalePlan()
            val message = when {
                snooze == RoutineSnoozeResult.SCHEDULED -> "On dakika erteledim."
                snooze == RoutineSnoozeResult.LOCAL_ONLY -> "Hatırlatmayı on dakika erteledim. Aile paneline iletildiğini doğrulayamadım."
                snooze == RoutineSnoozeResult.NOTIFICATIONS_DISABLED -> "Ertelemem için Yaren bildirimlerini açman gerekiyor."
                snooze == RoutineSnoozeResult.DAY_END -> "Bugünkü rutini yarına taşıyamıyorum."
                saved -> "Yanıtını kaydettim."
                else -> "Değişikliği doğrulayamadım."
            }
            effectOutcome = Outcome(message, reason = if (saved) AgentTerminalReason.VERIFIED else AgentTerminalReason.UNVERIFIED,
                voiceFollowUp = saved, spokenResult = message)
            return result(saved, if (saved) "routine_response_saved" else "routine_response_unverified")
        }
        private suspend fun ask(question: String): JSONObject {
            if (question.isBlank()) return result(false, "question_required")
            val answer = prompt(livePhone ?: app, surface, deadline, PromptKind.QUESTION, "Bir bilgi gerekiyor", question.take(300))
            if (answer == "decline") {
                stoppedByUser = true
            } else {
                latestClarification = answer
                if (deviceWorkStarted && livePhone != null) awaitTarget()
            }
            return result(answer != "decline", "user_response").put("answer", answer.take(1000))
        }

        private suspend fun handoff(instruction: String): JSONObject {
            if (messageEvidenceMissing) {
                effectOutcome = Outcome("Gönderim için gerekli ekran kanıtı eksik. Ajan mesaj göndermedi.")
                return result(false, "message_evidence_missing")
            }
            phone.clearMessageState()
            val store = pendingStoreRequest?.takeIf {
                it.query.isNotEmpty() && observation?.optString("package") == it.store
            }
            fun exactMatches(target: StoreRequest) = apps().count {
                !it.bankApp && (it.label.equals(target.query, ignoreCase = true) ||
                    it.packageName.equals(target.query, ignoreCase = true))
            }
            val waitForInstall = store?.takeIf { withContext(Dispatchers.IO) { exactMatches(it) == 0 } }
            val answer = prompt(phone, surface, deadline, PromptKind.HANDOFF, "Bu adım sizin kontrolünüzde",
                instruction.take(300), completedOnDevice = waitForInstall?.let { target ->
                    suspend {
                        generation == run && !app.getSystemService(KeyguardManager::class.java).isKeyguardLocked &&
                            withContext(Dispatchers.IO) { exactMatches(target) == 1 }
                    }
                })
            pendingStoreRequest = null
            handedOff = true
            if (answer != "resume") {
                stoppedByUser = true
                return result(false, "user_handoff").put("resumed", false)
            }
            val current = awaitTarget(requireObservationId = true)
            if (current == null) {
                return result(false, "window_unavailable").put("resumed", false)
            }
            return result(true, "user_handoff").put("resumed", true).put("observationId", current.getString("id"))
        }

        private suspend fun proposeAction(args: JSONObject): JSONObject {
            checkRunning()
            criticalTask = run
            return try {
                when (args.optString("kind")) {
                    "send_message" -> proposeMessage(args)
                    "app_video_call" -> proposeVideoCall(args)
                    "carrier_call" -> proposeCall(args)
                    "set_alarm" -> proposeClock(args, "alarm")
                    "set_timer" -> proposeClock(args, "timer")
                    "calendar_event" -> proposeCalendar(args)
                    else -> result(false, "unsupported_effect")
                }
            } finally {
                if (criticalTask == run) criticalTask = null
            }
        }

        private suspend fun proposeVideoCall(args: JSONObject): JSONObject {
            val service = livePhone ?: return result(false, "conversation_accessibility_required")
            val name = args.optString("contact_name")
            val appName = args.optString("app")
            val target = apps().singleOrNull {
                if (appName.isBlank()) NativeConversation.supports(it.packageName)
                else it.packageName == appName || it.label.equals(appName, ignoreCase = true)
            } ?: return result(false, "video_app_missing_or_ambiguous")
            if (target.bankApp) throw BankAppAccessDenied()
            var grounding = latestClarification ?: command
            var spokenName = NativeCall.lookupName(name, grounding, NativeCall.Mode.VIDEO, target.label)
            var match = androidAction { resolveLocalContact(app, spokenName, listOf(grounding)) }
            if (match == Failure.AMBIGUOUS || match == Failure.NOT_FOUND || match == Failure.QUERY_NOT_GROUNDED) {
                val answer = prompt(app, surface, deadline, PromptKind.QUESTION, "Kimi arayayım?",
                    if (match == Failure.AMBIGUOUS) "Bu adda birden fazla kişi var. Hangisini arayayım?" else "Kişinin rehberdeki adını söyler misin?")
                if (answer == "decline") {
                    stoppedByUser = true
                    return result(false, "recipient_selection_cancelled")
                }
                checkRunning()
                spokenName = NativeCall.contactChoice(answer, NativeCall.Mode.VIDEO, target.label)
                grounding = answer
                match = androidAction { resolveLocalContact(app, spokenName, listOf(grounding)) }
            }
            val contact = match as? LocalContactResolution.Unique ?: return result(false, "local_contact_${match.status}")
            val requestedName = contact.displayName.takeIf { groundedContactMention(it, listOf(grounding)) != null } ?: spokenName
            val explicitlyRequested = NativeCall.isDirectRequest(command, requestedName, "", contact.number,
                NativeCall.Mode.VIDEO, target.label, grounding.takeIf { it != command })
            if (!explicitlyRequested) return result(false, "call_request_not_grounded")
            beginDeviceWork(captureInitialScreen = false)
            var review = service.prepareVideoCall(taskId, target.packageName, contact, openedByAddress = false)
            if (review == null) {
                if (!NativeConversation.supports(target.packageName)) return result(false, "select_verified_conversation")
                val opened = androidAction {
                    NativeConversation.open(app, target.packageName, contact) {
                        generation == run && pausedTask == null && livePhone === service &&
                            !app.getSystemService(KeyguardManager::class.java).isKeyguardLocked
                    }
                }
                if (opened) withTimeoutOrNull(5_000) {
                    while (review == null) {
                        checkRunning()
                        review = service.prepareVideoCall(taskId, target.packageName, contact, openedByAddress = true)
                        if (review == null) delay(100)
                    }
                }
            }
            val action = review ?: run {
                effectOutcome = Outcome("Kişiyi ve görüntülü arama düğmesini birlikte doğrulayamadım. Arama başlatılmadı.")
                return result(false, "video_control_unverified")
            }
            return runDeviceAction(
                review = null,
                requested = "Görüntülü arama isteği ${target.label} uygulamasına iletildi. Bağlantı henüz doğrulanmadı.",
                verified = "${target.label} üzerinde ${contact.displayName} için görüntülü arama ekranı açıldı.",
                spokenRequested = "Görüntülü arama isteğini gönderdim.",
                unavailable = "Kişi veya arama düğmesi yeniden doğrulanamadı. Arama başlatılmadı.",
                spokenUnavailable = "Arama hedefini doğrulayamadım.",
                leaveVisible = true,
            ) { canDispatch ->
                if (livePhone !== service || resolveLocalContact(app, spokenName, listOf(grounding)) != contact) {
                    NativeDispatch.UNAVAILABLE
                } else when (action.start(canDispatch)) {
                    VideoCallDispatch.CALL_SCREEN -> NativeDispatch.VERIFIED
                    VideoCallDispatch.REQUESTED -> NativeDispatch.REQUESTED
                    VideoCallDispatch.UNAVAILABLE -> NativeDispatch.UNAVAILABLE
                    VideoCallDispatch.CANCELLED -> NativeDispatch.CANCELLED
                    VideoCallDispatch.UNCERTAIN -> NativeDispatch.FAILED
                }
            }
        }

        private suspend fun proposeCall(args: JSONObject): JSONObject {
            val mode = when (args.optString("mode")) {
                "voice" -> NativeCall.Mode.VOICE
                "video" -> NativeCall.Mode.VIDEO
                else -> return result(false, "invalid_call_mode")
            }
            var name = (args.opt("contact_name") as? String)?.trim()
            var number = args.opt("phone_number") as? String
            if ((name == null) == (number == null)) return result(false, "invalid_call_target")
            var userInput = latestClarification ?: command
            var contact: LocalContactResolution.Unique? = null
            if (name != null && mode == NativeCall.Mode.VOICE) {
                val requestedName = NativeCall.lookupName(name, userInput, mode)
                name = requestedName
                var resolution = androidAction { resolveLocalContact(app, requestedName, listOf(userInput)) }
                val question = when (resolution) {
                    Failure.AMBIGUOUS -> "Rehberde bu ada uyan birden fazla kişi var. Aramak istediğiniz kişinin tam adını söyleyin veya yazın."
                    Failure.NOT_FOUND -> "Rehberde bu adı bulamadım. Kişinin rehberdeki tam adını söyleyin veya yazın."
                    Failure.QUERY_NOT_GROUNDED -> "Aramak istediğiniz kişinin rehberdeki adını söyleyin veya yazın."
                    Failure.MULTIPLE_NUMBERS -> "Bu kişinin rehberde birden fazla numarası var. Aramak istediğiniz numarayı söyleyin veya yazın."
                    else -> null
                }
                if (question != null) {
                    val answer = prompt(livePhone ?: app, surface, deadline, PromptKind.QUESTION, "Aramak istediğiniz kişi", question)
                    if (answer == "decline") {
                        stoppedByUser = true
                        return result(false, "recipient_selection_cancelled")
                    }
                    checkRunning()
                    userInput = answer
                    val value = answer.trim().trimEnd('.', '!', '?').trimEnd()
                    number = literalCallNumber(answer, value)
                    if (number == null) {
                        val choice = NativeCall.contactChoice(answer, mode)
                        name = choice
                        resolution = androidAction { resolveLocalContact(app, choice, listOf(answer)) }
                        if (resolution is Failure) {
                            effectOutcome = Outcome(
                                "Verdiğiniz bilgiden tek bir arama hedefi doğrulayamadım. Arama başlatılmadı.",
                            )
                        }
                    }
                }
                if (number == null) {
                    contact = resolution as? LocalContactResolution.Unique
                        ?: return result(false, "local_contact_${resolution.status}")
                }
            }
            val approvedContact = contact
            val approvedName = name
            val approvedInput = userInput
            val preparation = if (contact != null) {
                NativeCall.prepareVerifiedLocalContact(app, contact.number)
            } else {
                NativeCall.prepare(app, approvedInput, number.orEmpty(), mode)
            }
            val target = when (preparation) {
                is NativeCall.Preparation.Ready -> preparation.target
                is NativeCall.Preparation.Unavailable -> {
                    val message = when (preparation.reason) {
                        NativeCall.UnavailableReason.PERMISSION_REQUIRED -> "Yaren’e telefon araması izni verin ve tekrar deneyin."
                        NativeCall.UnavailableReason.CARRIER_UNAVAILABLE -> "Şu anda aramayı başlatabileceğim bir varsayılan ses hattı yok."
                        NativeCall.UnavailableReason.EMERGENCY_NUMBER -> "Acil aramayı telefonun arama ekranından başlatın."
                        else -> null
                    }
                    if (message != null) effectOutcome = Outcome(message)
                    return result(false, preparation.reason.name.lowercase())
                }
            }
            val requestedName = contact?.displayName?.takeIf { groundedContactMention(it, listOf(approvedInput)) != null } ?: approvedName.orEmpty()
            val request = NativeCall.assessRequest(command, requestedName, number.orEmpty(), target.number,
                mode = mode, clarification = approvedInput.takeIf { it != command })
            if (request == NativeCall.Request.NOT_REQUESTED) return result(false, "call_request_not_grounded")
            return runDeviceAction(
                review = if (request == NativeCall.Request.DIRECT) null else LocalReview("Bu numara ek ücretli olabilir. Aransın mı?",
                    listOfNotNull("Sesli operatör araması", contact?.displayName, target.number).joinToString("\n"),
                    "${contact?.displayName?.let { "$it için " }.orEmpty()}${target.number} numarasını arayayım mı? Ek ücret olabilir."),
                requested = "Sesli arama isteğini Android’e ilettim. Bağlantı durumunu arama ekranından kontrol edebilirsiniz.",
                unavailable = "Telefon hattı ya da izinler yeniden doğrulanamadı. Arama başlatma isteği iletilmedi.",
                spokenRequested = "Arama isteğini ilettim.",
                spokenUnavailable = "Arama isteğini iletemedim.",
                leaveVisible = true,
            ) { canDispatch ->
                if (approvedContact != null &&
                    resolveLocalContact(app, checkNotNull(approvedName), listOf(approvedInput)) != approvedContact
                ) {
                    NativeDispatch.UNAVAILABLE
                } else {
                    NativeDispatch.valueOf(placeCarrierCall(app, target, canDispatch).name)
                }
            }
        }

        private suspend fun proposeClock(args: JSONObject, action: String): JSONObject {
            val continueTask = when (args.opt("continue_task")) {
                null, false -> false
                true -> true
                else -> return result(false, "invalid_arguments")
            }
            val fields = args.keys().asSequence().filterNot { it == "kind" || it == "continue_task" }
                .associateWith { args.opt(it).takeUnless { value -> value === JSONObject.NULL } } + ("action" to action)
            val request = ClockRequest.parse(fields) ?: return result(false, "invalid_arguments")
            if (continueTask) clockSequence.enable()
            if (clockSequence.hasDispatched(request)) return result(false, "clock_request_already_dispatched")
                .put("resultVerified", false)
            val target = NativeClock.prepare(app, request) ?: return result(false, "handler_unavailable")
            return startClock(request, target, continueTask)
        }

        private suspend fun startClock(request: ClockRequest, target: NativeClock.Target, continueTask: Boolean): JSONObject {
            val label = if (request is ClockRequest.Alarm) "Alarm" else "Sayaç"
            mutableState.value = mutableState.value.copy(deviceWorkStarted = true)
            val dispatched = androidAction {
                NativeClock.place(app, target) {
                    generation == run && pausedTask == null &&
                        !app.getSystemService(KeyguardManager::class.java).isKeyguardLocked
                }.also {
                    if (it == NativeClock.Dispatch.REQUESTED) recordClockDispatch(request)
                }
            }
            if (dispatched == NativeClock.Dispatch.REQUESTED && continueTask) {
                return result(true, "requested").put("canContinue", true).put("resultVerified", false)
            }
            val message = when (dispatched) {
                NativeClock.Dispatch.REQUESTED -> "$label isteğini Saat uygulamasına ilettim."
                NativeClock.Dispatch.UNAVAILABLE -> "$label isteğini Saat uygulamasına iletemedim."
                NativeClock.Dispatch.CANCELLED -> "$label isteği durduruldu."
                NativeClock.Dispatch.FAILED -> "$label sonucunu doğrulayamadım."
            }
            effectOutcome = Outcome(
                message,
                reason = if (dispatched == NativeClock.Dispatch.REQUESTED) AgentTerminalReason.DISPATCHED
                    else AgentTerminalReason.UNVERIFIED,
                spokenResult = if (dispatched == NativeClock.Dispatch.REQUESTED) request.spokenDispatch else message,
            )
            return result(dispatched == NativeClock.Dispatch.REQUESTED, dispatched.name.lowercase())
                .put("resultVerified", false)
        }

        private fun recordClockDispatch(request: ClockRequest) {
            clockSequence.recordDispatch(request)
            acted = true
            observation = null
            image = null
            modelTreeObservationId = null
            livePhone?.invalidateObservation()
        }

        private suspend fun proposeCalendar(args: JSONObject): JSONObject {
            val fields = JSONObject(args.toString()).apply { remove("kind") }
            val named = fields.remove("calendar_name") as? String
            if (named != null && !listOfNotNull(command, latestClarification).any { routinePhraseIsSpoken(it, named, true) }) {
                return result(false, "calendar_name_not_grounded")
            }
            suspend fun prepare(name: String?) = androidAction {
                calendarIo { signal, _ -> NativeCalendarWrite.prepare(app, fields, signal, name) }
            }
            var prepared = prepare(named)
            if (prepared == NativeCalendarWrite.Preparation.Unavailable(NativeCalendarWrite.Reason.MULTIPLE_CALENDARS)) {
                val choice = prompt(livePhone ?: app, surface, deadline, PromptKind.QUESTION, "Hangi takvime ekleyeyim?",
                    "Takvimin adını veya kullanmak istediğin takvim hesabını söyleyebilirsin.", privateSpeech = true)
                if (choice == "decline") { stoppedByUser = true; return result(false, "calendar_selection_cancelled") }
                checkRunning()
                prepared = prepare(choice.trim().trimEnd('.', '?', '!'))
            }
            checkRunning()
            if (planEpoch != interactionEpoch) throw StalePlan()
            val target = when (prepared) {
                is NativeCalendarWrite.Preparation.Ready -> prepared.target
                is NativeCalendarWrite.Preparation.Unavailable -> {
                    val message = when (prepared.reason) {
                        NativeCalendarWrite.Reason.PERMISSION_REQUIRED ->
                            "Takvime etkinlik eklemek için Yaren ayarlarından takvim izinlerini verebilirsiniz."
                        NativeCalendarWrite.Reason.MULTIPLE_CALENDARS ->
                            "Birden fazla uygun takvim var. Etkinliğin hangi takvime ekleneceğini doğrulayamadım."
                        NativeCalendarWrite.Reason.UNAVAILABLE -> "Yazılabilir bir takvim bulunamadı."
                        NativeCalendarWrite.Reason.INVALID_ARGUMENTS -> null
                    }
                    if (message != null) effectOutcome = Outcome(message, voiceFollowUp = true, spokenResult = message)
                    return result(false, prepared.reason.name.lowercase())
                }
            }
            return runDeviceAction(
                review = null,
                requested = "Etkinlik takvime eklendi ve yeni kayıt doğrulandı.",
                unavailable = "Seçilen takvim tekrar doğrulanamadı. Etkinlik eklenmedi.",
                spokenRequested = "Takvim etkinliğini ekledim.",
                spokenUnavailable = "Takvim değişti. Etkinliği eklemedim.",
            ) { canDispatch ->
                calendarIo { signal, isActive ->
                    when (NativeCalendarWrite.place(app, target, signal) { isActive() && canDispatch() }) {
                        NativeCalendarWrite.Dispatch.VERIFIED -> NativeDispatch.VERIFIED
                        NativeCalendarWrite.Dispatch.UNAVAILABLE -> NativeDispatch.UNAVAILABLE
                        NativeCalendarWrite.Dispatch.CANCELLED -> NativeDispatch.CANCELLED
                        NativeCalendarWrite.Dispatch.UNCERTAIN -> NativeDispatch.FAILED
                    }
                }
            }
        }

        private suspend fun <T> calendarIo(operation: (CancellationSignal, () -> Boolean) -> T): T =
            withContext(Dispatchers.IO) {
                suspendCancellableCoroutine { continuation ->
                    val signal = CancellationSignal()
                    continuation.invokeOnCancellation { signal.cancel() }
                    if (continuation.isActive) continuation.resume(operation(signal) { continuation.isActive })
                }
            }

        private enum class NativeDispatch { REQUESTED, VERIFIED, UNAVAILABLE, CANCELLED, FAILED }

        private data class LocalReview(val title: String, val details: String, val spoken: String? = null)

        private suspend fun runDeviceAction(
            review: LocalReview?,
            requested: String,
            unavailable: String,
            spokenRequested: String,
            spokenUnavailable: String,
            leaveVisible: Boolean = false,
            verified: String = requested,
            afterRequested: (() -> Unit)? = null,
            followUpInPanel: Boolean = false,
            privateVerifiedResult: Boolean = false,
            dispatch: suspend (() -> Boolean) -> NativeDispatch,
        ): JSONObject {
            val reviewExpiresAt = SystemClock.elapsedRealtime() + 120_000
            val answer = review?.let {
                prompt(livePhone ?: app, surface, deadline, PromptKind.CONFIRM, it.title, it.details, reviewExpiresAt,
                    keepSurfaceOnApproval = true, spokenConfirmation = it.spoken)
            }
            if (review != null && answer != "approve") {
                effectOutcome = Outcome(
                    "İşlem onaylanmadı.", reason = AgentTerminalReason.STOPPED,
                    voiceFollowUp = true, spokenResult = "İşlemi yapmadım.",
                )
                return result(false, "effect_not_approved")
            }
            val expiresAt = minOf(reviewExpiresAt, SystemClock.elapsedRealtime() + 30_000)
            mutableState.value = mutableState.value.copy(deviceWorkStarted = true)
            val sent = androidAction {
                dispatch {
                    generation == run && pausedTask == null && SystemClock.elapsedRealtime() < expiresAt &&
                        !app.getSystemService(KeyguardManager::class.java).isKeyguardLocked
                }.also {
                    if (it == NativeDispatch.REQUESTED) afterRequested?.invoke()
                }
            }
            if (sent == NativeDispatch.REQUESTED && afterRequested != null) {
                return result(true, "requested").put("canContinue", true).put("resultVerified", false)
            }
            effectOutcome = when (sent) {
                NativeDispatch.REQUESTED -> Outcome(
                    requested, reason = AgentTerminalReason.DISPATCHED, keepTargetVisible = leaveVisible,
                    presentResult = !leaveVisible, spokenResult = spokenRequested, yieldVoiceAfterResult = leaveVisible,
                )
                NativeDispatch.VERIFIED -> Outcome(
                    verified, reason = AgentTerminalReason.VERIFIED, keepTargetVisible = leaveVisible,
                    presentResult = !leaveVisible && !followUpInPanel, voiceFollowUp = !leaveVisible, spokenResult = spokenRequested,
                    followUpInPanel = followUpInPanel,
                    privateResult = privateVerifiedResult,
                    yieldVoiceAfterResult = leaveVisible,
                )
                NativeDispatch.UNAVAILABLE -> Outcome(unavailable, spokenResult = spokenUnavailable)
                NativeDispatch.CANCELLED -> Outcome(
                    "İşlem onayı artık geçerli olmadığı için istek iletilmedi.",
                    spokenResult = "Onay artık geçerli değil. İşlemi yapmadım.",
                )
                NativeDispatch.FAILED -> Outcome(
                    "Android’den kesin bir yanıt alınamadı. Son durumu telefondan kontrol edebilirsiniz.",
                    spokenResult = "Sonucu doğrulayamadım. Telefonu kontrol edebilirsiniz.",
                    yieldVoiceAfterResult = leaveVisible,
                )
            }
            return result(sent == NativeDispatch.REQUESTED || sent == NativeDispatch.VERIFIED, sent.name.lowercase())
        }

        private suspend fun proposeMessage(args: JSONObject): JSONObject {
            val scoped = conversationScope
            val grounding = scoped?.let { "$command\n${it.contact.displayName}" } ?: command
            val proposal = androidAction {
                phone.proposeMessage(
                    taskId, grounding, args.optString("observationId"),
                    args.optString("controlId"), args.optString("recipientId"), args.optString("contentId"),
                )
            }
            val approval = proposal.approval ?: run {
                messageEvidenceMissing = true
                return proposal.result
            }
            messageEvidenceMissing = false
            val appName = apps().firstOrNull { it.packageName == approval.appPackage }?.label
                ?.lineSequence()?.firstOrNull()?.trim()?.take(100)
            val label = listOfNotNull(appName?.takeIf(String::isNotBlank), approval.appPackage).distinct().joinToString(". ")
            val recipient = listOfNotNull(approval.recipient, approval.recipientDetails).distinct().joinToString(". ")
            if (surface == TaskSurface.MAIN) phone.hideStop()
            val answer = prompt(
                phone, surface, deadline, PromptKind.CONFIRM, "Mesaj gönderilsin mi?",
                "Uygulama $label\nAlıcı $recipient\n\nMesaj\n${approval.text}",
                expiresAt = approval.expiresAtElapsedMs,
                spokenConfirmation = "${approval.recipient} adlı kişiye şu mesajı göndereyim mi? ${approval.text}",
            )
            if (answer != "approve") {
                phone.clearMessageState()
                effectOutcome = Outcome(
                    "Gönderim onaylanmadı. Ajan mesaj göndermedi.", reason = AgentTerminalReason.STOPPED,
                    voiceFollowUp = true, spokenResult = "Mesajı göndermedim.",
                )
                return result(false, "send_not_approved")
            }
            checkRunning()
            phone.showStop(::stop)
            val returned = withTimeoutOrNull(4_000) {
                while (!phone.isMessageSurfaceReady(taskId, approval)) {
                    checkRunning()
                    if (!phone.hasMessageApproval(taskId, approval)) return@withTimeoutOrNull false
                    waitForAndroid(150)
                }
                true
            } ?: false
            if (!returned) {
                val reason = if (phone.hasMessageApproval(taskId, approval)) "approved_window_unavailable"
                    else "message_approval_invalidated"
                phone.clearMessageState()
                effectOutcome = Outcome(
                    "Gönderim ekranı yeniden doğrulanamadı. Mesaj gönderilmedi.",
                    spokenResult = "Alıcıyı veya gönderim ekranını doğrulayamadım. Mesajı göndermedim.",
                )
                return result(false, reason)
            }
            if (scoped != null && androidAction {
                    resolveLocalContact(app, scoped.requestedName, listOf(scoped.grounding))
                } != scoped.contact
            ) {
                phone.clearMessageState()
                effectOutcome = Outcome(
                    "Rehber eşleşmesi değiştiği için mesaj gönderilmedi.",
                    spokenResult = "Alıcı değişti. Mesajı göndermedim.",
                )
                return result(false, "local_contact_changed")
            }
            val outcome = androidAction { phone.commitMessage(taskId, approval) }
            effectOutcome = when {
                outcome.optBoolean("verifiedSent") -> Outcome(
                    "Uygulamada giden mesaj doğrulandı.", reason = AgentTerminalReason.VERIFIED,
                    spokenResult = "Mesajın gönderildiğini uygulamada gördüm.",
                )
                outcome.optBoolean("attempted") -> Outcome(
                    "Gönderim denendi. Sonucu uygulamada doğrulayamadım.",
                    spokenResult = "Mesajın gönderilip gönderilmediğini doğrulayamadım.",
                )
                else -> Outcome(
                    "Onaylanan gönderim hedefi veya içerik yeniden doğrulanamadı. Mesaj gönderilmedi.",
                    spokenResult = "Alıcıyı veya mesajı doğrulayamadım. Mesajı göndermedim.",
                )
            }
            return outcome
        }

        private suspend fun finish(args: JSONObject): Outcome {
            val summary = args.optString("summary").take(400).ifBlank { "Görev sona erdi." }
            val evidence = args.optJSONObject("evidence")
            val receipt = evidence?.takeIf { it.optString("kind") == "android_setting" }
                ?.let { settingReceipts[it.optString("receipt")] }
            val observed = if (args.optString("status") != "complete" || evidence == null) null
                else if (receipt != null) readSettingEvidence(receipt)
                else if (deviceWorkStarted) verify(evidence)
                else null
            val reason = if (observed != null && receipt?.changed == true && !handedOff) AgentTerminalReason.VERIFIED
                else finishReason(evidence?.optString("kind"), observed != null, handedOff)
            if (clockSequence.enabled) {
                val opened = evidence?.takeIf { it.optString("kind") == "foreground_app" }
                    ?.optString("value") in sequenceAppsOpened
                val verified = observed?.takeUnless { receipt?.changed == true || opened }
                val message = when {
                    handedOff -> listOfNotNull("Görevin bir adımını size devrettim.", verified).joinToString(" ")
                    observed == null -> "Görevin tamamını doğrulayamadım."
                    else -> verified.orEmpty()
                }
                return Outcome(message, reason = reason)
            }
            return Outcome(
                describeAgentResult(observed, summary, handedOff, args.optString("status") == "complete"),
                reason = reason,
                spokenResult = when {
                    handedOff -> "Görevin bir adımını size devrettim."
                    observed == null -> "Sonucu doğrulayamadım."
                    evidence?.optString("kind") == "foreground_app" -> {
                        val appLabel = apps().firstOrNull { it.packageName == evidence.optString("value") }?.label
                        appLabel?.let { "$it açık." } ?: "Uygulama açık."
                    }
                    evidence?.optString("kind") == "node_text" -> "Ekranda ${evidence.optString("value")} yazıyor."
                    else -> observed
                },
            )
        }

        private suspend fun verify(evidence: JSONObject): String? {
            val prior = observation?.takeUnless { it.isNull("id") } ?: return null
            if (evidence.optString("observationId") != prior.optString("id")) return null
            if (evidence.optString("kind") == "font_scale") {
                if (!acted && !handedOff) return null
                val start = fontAtStart ?: return null
                val scale = readFontScale()
                val matchesDirection = when (evidence.optString("direction")) {
                    "increase" -> scale > start
                    "decrease" -> scale < start
                    else -> false
                }
                if (!matchesDirection || scale != prior.optDouble("fontScale")) return null
                return "Sistem yazı ölçeği %${(start * 100).roundToInt()} değerinden %${(scale * 100).roundToInt()} değerine değişti."
            }
            val current = refresh()?.takeUnless { it.isNull("id") } ?: return null
            if (current.optString("package") != prior.optString("package") ||
                current.optInt("windowId") != prior.optInt("windowId")
            ) return null
            return when (evidence.optString("kind")) {
                "foreground_app" -> {
                    val packageName = current.optString("package")
                    if (packageName != evidence.optString("value")) return null
                    val label = apps().firstOrNull { it.packageName == packageName }?.label ?: packageName
                    "Açık uygulama: $label."
                }
                "node_text", "node_state" -> {
                    val id = evidence.optString("nodeId")
                    val oldNode = findNode(prior, id) ?: return null
                    val node = findNode(current, id) ?: return null
                    val value = evidence.optString("value")
                    if (value.isBlank() || oldNode.toString() != node.toString() ||
                        value !in setOf(node.optString("text"), node.optString("label"))
                    ) return null
                    if (evidence.optString("kind") == "node_text") return "Ekranda doğrulanan öğe: $value."
                    when (evidence.optString("state")) {
                        "selected" -> if (node.optBoolean("selected")) "Seçili öğe: $value." else null
                        "checked" -> if (node.optString("checkState") == "checked") {
                            "İşaretli öğe: $value."
                        } else null
                        "unchecked" -> if (node.optString("checkState") == "unchecked") {
                            "İşaretsiz öğe: $value."
                        } else null
                        else -> null
                    }
                }
                else -> null
            }
        }

        private fun readFontScale(): Double = Settings.System.getFloat(
            app.contentResolver, Settings.System.FONT_SCALE, app.resources.configuration.fontScale,
        ).toDouble()

        private fun findNode(snapshot: JSONObject, id: String): JSONObject? {
            val nodes = snapshot.optJSONArray("nodes") ?: return null
            return (0 until nodes.length()).asSequence().mapNotNull(nodes::optJSONObject)
                .firstOrNull { it.optString("id") == id }
        }

        private fun progressScreen(): ProgressScreen? = observation?.takeUnless { it.isNull("id") }?.let {
            ProgressScreen(
                windowId = it.optInt("windowId"), app = it.optString("package"),
                treeHash = livePhone?.observedTreeHash(it.optString("id")), fontScale = it.optDouble("fontScale"),
                width = it.optInt("width"), height = it.optInt("height"), truncated = it.optBoolean("truncated"),
            )
        }

        private fun isStagnant(decision: ModelDecision, result: JSONObject): Boolean {
            if (decision.name == "observe" && result.has("sameScreenReads")) return observationProgress?.stagnant == true
            val args = decision.arguments
            val step = ProgressStep(
                decision.name, args.keys().asSequence().filter { it != "observationId" }.associateWith(args::get),
                result.optString("reason"),
            )
            return progress.record(progressScreen(), step)
        }
    }

    private val INTERACTION_TYPES = setOf(
        "click", "long_press", "set_text", "set_progress", "scroll", "show_on_screen", "expand", "collapse",
        "focus", "set_selection", "tap", "back", "home", "recents",
    )
    private val GUI_TOOLS = setOf(
        "observe", "open_app", "open_settings", "interact", "wait_for", "handoff",
    )
    private val NATIVE_WINDOW_ACTIONS = NativeContentSearch.actions + setOf("map_search", "open_conversation")
    private val CHANGED_TARGET_REASONS = setOf("stale_observation", "window_unavailable", "window_changed", "stale_visual_target", "target_changed", "target_obscured")


    private fun result(ok: Boolean, reason: String) = JSONObject().put("ok", ok).put("reason", reason)

    private fun decisionText(args: JSONObject, key: String): String? =
        (args.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 1_800 }

}

internal class ClockSequence {
    private val requested = mutableSetOf<ClockRequest>()
    var enabled = false
        private set
    val hasDispatches: Boolean get() = requested.isNotEmpty()

    fun enable() { enabled = true }

    fun hasDispatched(request: ClockRequest): Boolean = request in requested

    fun recordDispatch(request: ClockRequest) { requested += request }

    fun dispatchedSteps(): List<String> = requested.map {
        when (it) {
            is ClockRequest.Alarm ->
                "Alarm kurma isteği Saat uygulamasına iletildi (${it.displayValue}). Alarmın kurulduğu doğrulanmadı."
            is ClockRequest.Timer ->
                "Sayaç başlatma isteği Saat uygulamasına iletildi (${it.displayValue}). Sayacın çalıştığı doğrulanmadı."
        }
    }
}

internal fun finishReason(evidenceKind: String?, matched: Boolean, handedOff: Boolean): AgentTerminalReason = when {
    !matched -> AgentTerminalReason.UNVERIFIED
    evidenceKind == "font_scale" && !handedOff -> AgentTerminalReason.VERIFIED
    else -> AgentTerminalReason.OBSERVED
}

internal fun describeAgentResult(observed: String?, summary: String, handedOff: Boolean, claimedComplete: Boolean = true): String {
    val status = when {
        handedOff -> "Bir adımı size bıraktım."
        observed == null -> "Sonucu doğrulayamadım."
        else -> null
    }
    val explanation = summary.takeUnless { it == observed || (observed == null && claimedComplete) }
    return listOfNotNull(status, observed, explanation).joinToString(" ")
}
