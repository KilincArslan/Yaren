package com.agenticdroid

import android.Manifest
import android.app.KeyguardManager
import android.app.StatusBarManager
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import com.google.firebase.auth.FirebaseAuth
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.MotionEvent
import android.view.autofill.AutofillManager
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.lifecycleScope
import com.agenticdroid.assistant.AssistantTileService
import com.agenticdroid.assistant.WakeWordState
import com.agenticdroid.phone.PhoneService
import com.agenticdroid.ui.AgentScreen
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AssistantHostActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && intent.action == Intent.ACTION_MAIN &&
            !AgentController.state.value.active && family?.mode == null && !WelcomeActivity.seen(this)
        ) {
            startActivity(Intent(this, WelcomeActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        RoutinePushRegistration.request(applicationContext)
    }

    @Composable
    internal override fun Render(
        assistant: AssistantUiState,
        assistantActions: AssistantUiActions,
        settings: SettingsUiState,
        settingsActions: SettingsUiActions,
    ) {
        val device = family ?: return
        androidx.compose.runtime.key(device.uid, device.mode) {
            val link = device.paired
            if (link != null) {
                LifecycleStartEffect(link.owner, link.room) {
                    val registration = RoutineReminder.observe(applicationContext, link)
                    onStopOrDispose { registration.remove() }
                }
            }
            val notificationStatus = if (link != null && device.mode?.needsPair == true) {
                rememberRoutineNotificationStatus(this).value
            } else null
            AgentScreen(
                assistant, assistantActions, settings.copy(routineNotifications = notificationStatus),
                settingsActions.copy(onManageRoutineNotifications = { openRoutineNotificationSettings(this) }),
                onConversationVisible = ::mainConversationVisible,
                routines = if (device.mode?.needsPair == true) ({ FamilyHome(device) }) else null,
                account = {
                    FamilyAccountOptions(device)
                    ReplayWelcome()
                    auth.currentUser?.takeIf { it.uid == device.uid }?.let { AccountSettings(it, ::signOut) }
                },
            )
        }
    }
}

abstract class AssistantHostActivity : ComponentActivity() {
    protected val auth by lazy { FirebaseAuth.getInstance() }
    private var accountUid by mutableStateOf<String?>(null)
    private var signOutInProgress = false
    internal var family by mutableStateOf<FamilyDevice?>(null)
        private set
    private val accountListener = FirebaseAuth.AuthStateListener { current ->
        val next = current.currentUser?.uid
        if (accountUid != null && accountUid != next) {
            cancelVoiceOwnerCheck()
            yieldAudio()
            voiceConversation.clear()
            AgentController.clearAccountState()
            form.command = ""
            form.notice = null
            form.taskQuestion = null
            form.confirmationVoiceFeedback = null
            if (taskSurface == TaskSurface.SYSTEM) finish()
        }
        val changedAccount = accountUid != next
        accountUid = next
        if (family?.uid != next) family = next?.let { FamilyDevice(this, it) }
        if (taskSurface == TaskSurface.MAIN && changedAccount) RoutinePushRegistration.request(applicationContext)
    }

    protected fun signOut() {
        RecentRoutine.clear()
        if (signOutInProgress) return
        signOutInProgress = true
        val owner = auth.currentUser?.uid
        RoutinePushRegistration.beginSignOut(applicationContext, owner)
        lifecycleScope.launch {
            try {
                RoutinePushRegistration.revokeBeforeSignOut(applicationContext, owner)
            } finally {
                auth.signOut()
                RoutinePushRegistration.endSignOut(applicationContext)
                signOutInProgress = false
            }
            try { CredentialManager.create(this@AssistantHostActivity).clearCredentialState(ClearCredentialStateRequest()) }
            catch (_: androidx.credentials.exceptions.ClearCredentialException) { /* Firebase session already closed. */ }
        }
    }
    internal open val taskSurface = TaskSurface.MAIN
    private lateinit var form: AgentForm
    private lateinit var voice: TurkishVoice
    private val configuration by lazy { AssistantConfiguration(applicationContext) }
    private val debug: Boolean get() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private var foreground by mutableStateOf(false)
    private var windowFocused by mutableStateOf(false)
    private var ignoredResultId by mutableStateOf<Long?>(null)
    private var accessibilitySetup by mutableStateOf(AccessibilitySetup.CONNECTING)
    private var contactsAccess by mutableStateOf(ContactsAccess.NOT_GRANTED)
    private var calendarAccess by mutableStateOf(CalendarAccess.NOT_GRANTED)
    private var calendarWriteAccess by mutableStateOf(CalendarAccess.NOT_GRANTED)
    private var carrierCallAccess by mutableStateOf<CarrierCallAccess?>(null)
    private var canWriteSystemSettings by mutableStateOf(false)
    private var isDefaultAssistant by mutableStateOf(false)
    private var bindingSince: Long? = null
    private var microphoneTarget: InputTarget? = null
    private var microphonePermissionTarget: InputTarget? = null
    private var permittedMicrophoneTarget: InputTarget? = null
    private var recognition: Job? = null
    private var voiceConnectionPreparation: Job? = null
    private var followUp: Job? = null
    private var followUpTarget: InputTarget? = null
    private var voiceSubmission: Job? = null
    private var voiceSubmissionGeneration = 0L
    private val panel = Any()
    private var leavingForVoiceTask = false
    private var localConfirmationTaskId: Long? = null
    private class VoiceOwnerCheck(val task: Long, val prompt: AgentPrompt, val uid: String) {
        val cancel = CancellationSignal()
        var authenticatedAt: Long? = null
    }
    private var voiceOwnerCheck: VoiceOwnerCheck? = null
    private var voiceDraft by mutableStateOf(false)
    private var pendingDictation: Pair<AssistantEntry, Long>? = null
    private var mainConversationShowing = false
    private var openCommandEditor by mutableStateOf(false)
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val audioModeListener = AudioManager.OnModeChangedListener { mode ->
        if (callOwnsAudio(mode)) yieldToCall()
    }
    private val wakePermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        setWakeWordEnabledWithPermission()
    }

    private val microphonePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val target = microphonePermissionTarget ?: return@registerForActivityResult
        microphonePermissionTarget = null
        if (microphoneTarget !== target || !matchesCurrentInput(target)) return@registerForActivityResult
        if (granted) {
            permittedMicrophoneTarget = target
            startPermittedListeningIfReady()
        } else {
            microphoneTarget = null
            reportInputError(target, if (target.isConfirmation) {
                "Mikrofon izni verilmedi. Ekrandaki onay düğmelerini kullanabilirsiniz."
            } else {
                "Mikrofon izni verilmedi. Yazılı giriş kullanabilirsiniz."
            })
        }
    }

    private val contactsPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        contactsAccess = when {
            granted -> ContactsAccess.GRANTED
            shouldShowRequestPermissionRationale(Manifest.permission.READ_CONTACTS) -> ContactsAccess.NOT_GRANTED
            else -> ContactsAccess.SYSTEM_SETTINGS
        }
    }

    private val carrierCallPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val missing = missingCarrierCallPermissions()
        carrierCallAccess = when {
            missing.isEmpty() -> CarrierCallAccess.GRANTED
            missing.any(::shouldShowRequestPermissionRationale) -> CarrierCallAccess.NOT_GRANTED
            else -> CarrierCallAccess.SYSTEM_SETTINGS
        }
    }

    private val calendarPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        calendarAccess = calendarPermissionResult(Manifest.permission.READ_CALENDAR, granted)
    }

    private val calendarWritePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        calendarWriteAccess = calendarPermissionResult(Manifest.permission.WRITE_CALENDAR, granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (taskSurface == TaskSurface.SYSTEM) registerVoiceConversationInterruptions(applicationContext)
        form = ViewModelProvider(this)[AgentForm::class.java]
        if (savedInstanceState == null) {
            updateAnnouncementContext(intent)
        } else {
            // A recreated activity has its original launch intent; that is not a new invocation.
            ignoredResultId = form.ignoredResultOnRecreation
            val taskId = AgentController.state.value.taskId
            if (taskSurface == TaskSurface.SYSTEM && taskId != null && taskId == form.voiceTaskOnRecreation) {
                voiceConversation.adopt(panel, taskId)
            }
            form.voiceTaskOnRecreation = null
        }
        trackYarenWindow()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (!form.configurationLoaded) {
            form.configurationLoaded = true
            loadConfiguration()
        }
        voice = TurkishVoice(this) { ModelGateway.create(form.bridgeUrl.trim(), form.sessionCode.trim(), debug) }
        accountUid = auth.currentUser?.uid
        family = accountUid?.let { FamilyDevice(this, it) }
        auth.addAuthStateListener(accountListener)
        setContent {
            if (accountUid == null) {
                LoginPanel(this, if (taskSurface == TaskSurface.SYSTEM) ({
                    startActivity(Intent(this, MainActivity::class.java))
                    finish()
                }) else null)
                return@setContent
            }
            if (taskSurface == TaskSurface.MAIN) AccountProfileEffect(accountUid ?: return@setContent)
            val device = family ?: return@setContent
            androidx.compose.runtime.key(device) {
                androidx.compose.runtime.DisposableEffect(device, device.mode) {
                    val listener = if (device.mode?.needsPair == true) device.observe() else null
                    onDispose { listener?.remove() }
                }
            }
            if (taskSurface == TaskSurface.MAIN) {
                LaunchedEffect(device, device.mode, device.checked, device.paired?.room) {
                    if (device.mode?.needsPair != true || device.checked) {
                        RoutinePushRegistration.request(applicationContext)
                    }
                }
            }
            if (!canUseAssistant(device)) {
                if (taskSurface == TaskSurface.MAIN) {
                    androidx.compose.runtime.key(device) {
                        var setup by androidx.compose.runtime.remember { mutableStateOf<FamilyLink?>(null) }
                        val selected = setup
                        if (selected == null) FamilyEntry(device, this, ::signOut) { link ->
                            if (configuration.connection() == null) setup = link
                            else device.openRoutineConversation(this, link)
                        } else CepFamilyTheme {
                            androidx.activity.compose.BackHandler { setup = null }
                            CepFamilyPage("Sesli asistan bağlantısı", onBack = { setup = null }) {
                                com.agenticdroid.ui.CepConnection(
                                    SettingsUiState(gatewayUrl = form.bridgeUrl, sessionCode = form.sessionCode), settingsActions,
                                ) {
                                    setup = null
                                    device.openRoutineConversation(this@AssistantHostActivity, selected)
                                }
                            }
                        }
                    }
                } else {
                    FamilyOpenApp {
                        startActivity(Intent(this, MainActivity::class.java))
                        finish()
                    }
                }
                return@setContent
            }
            LaunchedEffect(device, device.assistantAllowed, foreground, windowFocused) {
                startInvokedDictationIfReady()
            }
            val state by AgentController.state.collectAsState()
            val wakeWordEnabled by configuration.wakeWordChanges.collectAsState(initial = configuration.wakeWordEnabled)
            val edgeShortcutEnabled by configuration.edgeShortcutChanges.collectAsState(initial = configuration.edgeShortcutEnabled)
            val wakeError by WakeWordState.error.collectAsState()
            LaunchedEffect(state.pending?.id) {
                window.setHideOverlayWindows(state.pending?.kind == PromptKind.CONFIRM)
                if (voiceOwnerCheck?.prompt?.id != state.pending?.id) cancelVoiceOwnerCheck()
            }
            LaunchedEffect(foreground, form.deviceHandoffTaskId) {
                if (foreground && !isChangingConfigurations && !isFinishing && !isDestroyed &&
                    form.takeDeviceHandoff(AgentController.state.value)
                ) {
                    returnToPhone(preserveVoiceConversation = voiceConversation.isOwnedBy(panel))
                }
            }
            LaunchedEffect(form.farewell, state.resultId, foreground, windowFocused) {
                val farewell = form.farewell ?: return@LaunchedEffect
                if (taskSurface != TaskSurface.SYSTEM || !canUseUi() ||
                    !farewell.isCurrent(state, ignoredResultId)
                ) return@LaunchedEffect
                if (form.speakResponses) voice.playbackActive.awaitSpeechCompletion(SPEECH_COMPLETION_TIMEOUT_MS)
                if (canUseUi() && form.farewell == farewell &&
                    farewell.isCurrent(AgentController.state.value, ignoredResultId)
                ) {
                    form.farewell = null
                    finish()
                }
            }
            LaunchedEffect(state.active, state.pending, state.taskId, state.resultId) {
                val target = microphoneTarget
                if (target != null && !matchesCurrentInput(target)) cancelVoiceInput()
            }
            LaunchedEffect(state.taskId, state.taskDialogue != null) {
                if (state.taskDialogue == null || form.taskQuestion?.first != state.taskId) {
                    form.taskQuestion = null
                }
            }
            LaunchedEffect(foreground) {
                while (foreground) {
                    delay(500)
                    refreshAccessibilitySetup()
                }
            }
            LaunchedEffect(
                foreground, windowFocused, form.speakResponses, form.continueVoiceConversation,
                voice.waitingForSpeechEngine, voice.listening, state.pending, state.resultId, ignoredResultId,
            ) {
                presentVoiceState()
            }

            Render(
                assistant = assistantState(state).let { view ->
                    if (taskSurface == TaskSurface.MAIN && view.notice == null && wakeError != null)
                        view.copy(notice = wakeError) else view
                },
                assistantActions = assistantActions,
                settings = SettingsUiState(
                    accessibility = accessibilitySetup,
                    contacts = contactsAccess,
                    speakResponses = form.speakResponses,
                    showConnection = form.showConnection,
                    gatewayUrl = form.bridgeUrl,
                    sessionCode = form.sessionCode,
                    isDefaultAssistant = isDefaultAssistant,
                    wakeWordEnabled = wakeWordEnabled,
                    edgeShortcutEnabled = edgeShortcutEnabled,
                    continueVoiceConversation = form.continueVoiceConversation,
                    carrierCallAccess = carrierCallAccess,
                    canWriteSystemSettings = canWriteSystemSettings,
                    calendarAccess = calendarAccess,
                    calendarWriteAccess = calendarWriteAccess,
                ),
                settingsActions = settingsActions,
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        updateAnnouncementContext(intent)
    }

    private fun updateAnnouncementContext(intent: Intent) {
        val state = AgentController.state.value
        val invocation = intent.action == AssistantActivity.ACTION_INVOKE &&
            !(taskSurface == TaskSurface.SYSTEM && state.active && voiceConversation.adopt(panel, state.taskId))
        ignoredResultId = if (invocation) state.resultId else null
        if (invocation) announcements.ignoreResult(state.resultId)
        if (taskSurface == TaskSurface.SYSTEM) {
            leavingForVoiceTask = false
            if (invocation) {
                localConfirmationTaskId = null
                voiceConversation.clear()
                voiceDraft = false
                if (::voice.isInitialized) {
                    cancelFollowUp()
                    cancelVoiceInput()
                    voice.stopSpeaking()
                }
            } else {
                voiceConversation.adopt(panel, state.taskId)
            }
        }
        val entryName = intent.getStringExtra(AssistantActivity.EXTRA_ENTRY)
        val entry = AssistantEntry.entries.firstOrNull { it.name == entryName } ?: AssistantEntry.PANEL
        intent.removeExtra(AssistantActivity.EXTRA_ENTRY)
        openCommandEditor = taskSurface == TaskSurface.SYSTEM && invocation && entry == AssistantEntry.KEYBOARD && !state.active
        val openedPersonalApp = taskSurface == TaskSurface.MAIN && intent.action == Intent.ACTION_MAIN &&
            intent.hasCategory(Intent.CATEGORY_LAUNCHER)
        val startsListening = (taskSurface == TaskSurface.SYSTEM && invocation || openedPersonalApp) &&
            entry.startsDictation(configuration.wakeWordEnabled)
        pendingDictation = if (startsListening) entry to SystemClock.elapsedRealtime() else null
        if (foreground) startInvokedDictationIfReady()
    }

    @Composable
    internal abstract fun Render(
        assistant: AssistantUiState,
        assistantActions: AssistantUiActions,
        settings: SettingsUiState,
        settingsActions: SettingsUiActions,
    )

    private val assistantActions = AssistantUiActions(
        onEditCommand = {
            openCommandEditor = false
            if (canUseUi() && !AgentController.state.value.active) {
                pendingDictation = null
                cancelAutomaticListening()
                cancelVoiceInput()
                voiceDraft = false
            }
        },
        onCommandChange = {
            cancelAutomaticListening()
            voiceDraft = false
            form.command = it.take(COMMAND_LIMIT)
        },
        onStart = ::runTask,
        onStop = ::stopTask,
        onStopAndListen = ::stopTaskAndListen,
        onPauseForQuestion = ::pauseForQuestion,
        onTaskQuestionChange = { taskId, text ->
            if (currentRunningTask(taskId)?.taskDialogue != null) {
                form.taskQuestion = taskId to text.take(REPLY_LIMIT)
            }
        },
        onAskDuringTask = ::askDuringTask,
        onResumeTask = ::resumeTask,
        onToggleListening = { id ->
            val prompt = AgentController.state.value.pending
            if (prompt?.id == id) toggleListening(prompt)
        },
        onReplyChange = { id, text ->
            val prompt = AgentController.state.value.pending
            if (foreground && prompt?.id == id && prompt.kind == PromptKind.QUESTION) {
                cancelAutomaticListening()
                form.setReply(id, text.take(REPLY_LIMIT))
            }
        },
        onEditReply = { id ->
            if (canUseUi() && AgentController.state.value.pending?.let { it.id == id && it.kind == PromptKind.QUESTION } == true) {
                form.typedReplyId = id
                cancelAutomaticListening()
                cancelVoiceInput()
            }
        },
        onRespond = ::respondFromUi,
        onReturnToPhone = { id ->
            val prompt = AgentController.state.value.pending
            if (foreground && prompt?.id == id && prompt.kind == PromptKind.HANDOFF) returnToPhone()
        },
        onSpeakResult = {
            if (canUseUi() && !callOwnsAudio(audio.mode)) {
                cancelAutomaticListening()
                AgentController.state.value.let { state -> spokenResult(state)?.let { speakResult(state, it) } }
            }
        },
    )

    private val settingsActions = SettingsUiActions(
        onOpenAccessibilitySettings = ::openAccessibilitySettings,
        onRequestContactsAccess = ::grantContactsAccess,
        onRequestCarrierCallAccess = ::grantCarrierCallAccess,
        onRequestCalendarAccess = ::grantCalendarAccess,
        onRequestCalendarWriteAccess = ::grantCalendarWriteAccess,
        onManageSystemSettingsAccess = ::manageSystemSettingsAccess,
        onSpeakResponsesChange = {
            form.speakResponses = it
            configuration.speakResponses = it
            if (!it) voice.stopSpeaking()
        },
        onContinueVoiceConversationChange = {
            form.continueVoiceConversation = it
            configuration.continueVoiceConversation = it
            if (!it) {
                voiceConversation.clear()
                cancelAutomaticListening()
            }
        },
        onShowConnectionChange = { show -> form.showConnection = show },
        onSaveConnection = { rawUrl, rawCode ->
            val url = rawUrl.trim()
            val code = rawCode.trim()
            if (ModelGateway.create(url, code, debug) == null || !configuration.saveConnection(url, code)) {
                false
            } else {
                cancelVoiceConnectionPreparation()
                form.bridgeUrl = url
                form.sessionCode = code
                form.showConnection = false
                true
            }
        },
        onOpenDefaultAssistantSettings = ::openDefaultAssistantSettings,
        onRequestAssistantTile = ::requestAssistantTile,
        onWakeWordChange = ::toggleWakeWord,
        onEdgeShortcutChange = { configuration.edgeShortcutEnabled = it },
    )

    private fun toggleWakeWord(enabled: Boolean) {
        WakeWordState.error.value = null
        if (!enabled) {
            configuration.wakeWordEnabled = false
            return
        }
        val missing = arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) setWakeWordEnabledWithPermission()
        else wakePermissions.launch(missing.toTypedArray())
    }

    private fun setWakeWordEnabledWithPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            form.notice = "Hey Yaren için mikrofon izni gerekiyor."
            return
        }
        if (!getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
            form.notice = "Hey Yaren için önce Yaren’i varsayılan asistan olarak seçin."
            return
        }
        form.notice = null
        configuration.wakeWordEnabled = true
    }

    private fun assistantState(state: AgentState): AssistantUiState {
        val prompt = state.pending
        val result = state.result
        val phase = when {
            prompt != null -> AssistantPhase.AwaitingUser(
                AssistantPrompt(prompt.id, when (prompt.kind) {
                    PromptKind.QUESTION -> AssistantPromptKind.QUESTION
                    PromptKind.CONFIRM -> AssistantPromptKind.CONFIRM
                    PromptKind.HANDOFF -> AssistantPromptKind.HANDOFF
                }, prompt.title, prompt.details),
            )
            result != null && (ignoredResultId == null || state.resultId != ignoredResultId) -> AssistantPhase.Finished(result, when (state.terminalReason) {
                AgentTerminalReason.VERIFIED -> AssistantOutcome.VERIFIED
                AgentTerminalReason.OBSERVED -> AssistantOutcome.OBSERVED
                AgentTerminalReason.DISPATCHED -> AssistantOutcome.DISPATCHED
                AgentTerminalReason.REPLIED -> AssistantOutcome.REPLIED
                AgentTerminalReason.CONVERSATION_ENDED -> AssistantOutcome.CONVERSATION_ENDED
                AgentTerminalReason.STOPPED -> AssistantOutcome.STOPPED
                AgentTerminalReason.UNVERIFIED, AgentTerminalReason.NO_PROGRESS,
                AgentTerminalReason.LOCAL_DEADLINE, null -> AssistantOutcome.UNVERIFIED
                else -> AssistantOutcome.FAILED
            })
            state.active -> AssistantPhase.Running
            else -> AssistantPhase.Ready
        }
        val configured = taskSurface == TaskSurface.MAIN || ModelGateway.create(form.bridgeUrl, form.sessionCode, debug) != null
        return AssistantUiState(
            phase = phase,
            status = state.status,
            command = form.command,
            acceptsCommands = !state.active && configured,
            reply = prompt?.let { form.replyFor(it.id) }.orEmpty(),
            inputPhase = voice.inputPhase,
            inputLevels = voice.inputLevels,
            transcriptPreview = voice.transcriptPreview,
            hasSpokenCommand = voiceDraft,
            openCommandEditor = openCommandEditor && !state.active,
            speechReady = voice.speechReady,
            notice = form.notice ?: if (taskSurface == TaskSurface.SYSTEM && !state.active && !configured)
                "Yaren’de Ayarlar → Bağlantı bölümünden erişim kodunu gir." else null,
            confirmationVoiceFeedback = form.confirmationVoiceFeedback?.takeIf { it.first == prompt?.id }?.second,
            canInterruptWithVoice = taskSurface == TaskSurface.SYSTEM &&
                state.active && prompt == null && state.taskDialogue == null,
            runningTaskId = state.taskId?.takeIf { state.active && prompt == null },
            taskDialogue = state.taskDialogue?.takeIf { state.active && prompt == null }?.let {
                AssistantTaskDialogue(
                    question = form.taskQuestion?.takeIf { draft -> draft.first == state.taskId }?.second.orEmpty(),
                    waiting = it.waiting,
                    answer = it.answer,
                )
            },
        )
    }

    private fun respondFromUi(id: Long, reply: AssistantReply) {
        val prompt = AgentController.state.value.pending ?: return
        if (!canUseUi() || prompt.id != id) return
        val value = when (prompt.kind) {
            PromptKind.QUESTION -> (reply as? AssistantReply.Answer)?.text?.trim()?.take(REPLY_LIMIT)
                ?.takeIf { it.isNotEmpty() }
            PromptKind.CONFIRM -> when (reply) {
                AssistantReply.Approve -> "approve"
                AssistantReply.Decline -> "decline"
                AssistantReply.Revise -> return revisePrompt(prompt)
                else -> null
            }
            PromptKind.HANDOFF -> when (reply) {
                AssistantReply.Resume -> "resume"
                AssistantReply.Decline -> "decline"
                else -> null
            }
        } ?: return
        answerPrompt(prompt, value)
    }

    override fun onResume() {
        super.onResume()
        if (taskSurface == TaskSurface.SYSTEM) loadConfiguration()
        else {
            isDefaultAssistant = getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_ASSISTANT)
            canWriteSystemSettings = Settings.System.canWrite(this)
            calendarAccess = currentCalendarAccess(Manifest.permission.READ_CALENDAR, calendarAccess)
            calendarWriteAccess = currentCalendarAccess(Manifest.permission.WRITE_CALENDAR, calendarWriteAccess)
        }
        bindingSince = null
        refreshAccessibilitySetup()
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            contactsAccess = ContactsAccess.GRANTED
        } else if (contactsAccess == ContactsAccess.GRANTED) {
            contactsAccess = ContactsAccess.NOT_GRANTED
        }
        if (taskSurface == TaskSurface.MAIN &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING) &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION)
        ) {
            carrierCallAccess = when {
                missingCarrierCallPermissions().isEmpty() -> CarrierCallAccess.GRANTED
                carrierCallAccess == CarrierCallAccess.SYSTEM_SETTINGS -> CarrierCallAccess.SYSTEM_SETTINGS
                else -> CarrierCallAccess.NOT_GRANTED
            }
        }
        foreground = true
        windowFocused = hasWindowFocus()
        finishVoiceOwnerCheck()
        startPermittedListeningIfReady()
        startInvokedDictationIfReady()
        presentVoiceState()
    }

    override fun onStart() {
        super.onStart()
        audio.addOnModeChangedListener(mainExecutor, audioModeListener)
        if (callOwnsAudio(audio.mode)) yieldToCall()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        windowFocused = hasFocus
        if (hasFocus) {
            finishVoiceOwnerCheck()
            startPermittedListeningIfReady()
            startInvokedDictationIfReady()
            presentVoiceState()
        } else if (::voice.isInitialized) {
            yieldAudio()
        }
    }

    private fun startInvokedDictationIfReady() {
        val (entry, startedAt) = pendingDictation ?: return
        if (!canUseUi() || taskSurface == TaskSurface.MAIN && !mainConversationShowing) return
        pendingDictation = null
        if (SystemClock.elapsedRealtime() - startedAt > 5_000 ||
            !entry.startsDictation(configuration.wakeWordEnabled) ||
            AgentController.state.value.active || callOwnsAudio(audio.mode)
        ) return
        form.command = ""
        toggleListening(null)
    }

    internal fun mainConversationVisible(visible: Boolean) {
        mainConversationShowing = visible
        if (visible) startInvokedDictationIfReady()
        else if (::voice.isInitialized) {
            cancelAutomaticListening()
            cancelVoiceInput()
        }
    }

    private fun loadConfiguration() {
        form.speakResponses = configuration.speakResponses
        form.continueVoiceConversation = configuration.continueVoiceConversation
        configuration.connection()?.let { (url, code) ->
            form.bridgeUrl = url
            form.sessionCode = code
            form.showConnection = false
        }
    }

    override fun onPause() {
        foreground = false
        yieldAudio()
        super.onPause()
    }

    override fun onStop() {
        if (isFinishing || isChangingConfigurations || deviceLocked() || voiceOwnerCheck?.authenticatedAt != null) cancelVoiceOwnerCheck()
        audio.removeOnModeChangedListener(audioModeListener)
        if (!isChangingConfigurations) {
            form.farewell = null
            voiceConversation.discardStartedFollowUp(panel, AgentController.state.value)
        }
        if (microphonePermissionTarget == null && permittedMicrophoneTarget == null) cancelVoiceInput()
        val taskId = AgentController.state.value.taskId
        if (isChangingConfigurations && voiceConversation.isOwnedBy(panel)) form.voiceTaskOnRecreation = taskId
        form.ignoredResultOnRecreation = ignoredResultId
        val returningFromConfirmation = !isFinishing && taskId != null && localConfirmationTaskId == taskId
        if (!leavingForVoiceTask && !returningFromConfirmation && !isChangingConfigurations) {
            voiceConversation.clearIfOwnedBy(panel)
        }
        super.onStop()
    }

    override fun onDestroy() {
        auth.removeAuthStateListener(accountListener)
        cancelVoiceOwnerCheck()
        cancelVoiceInput()
        voice.close()
        super.onDestroy()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val confirming = AgentController.state.value.pending?.kind == PromptKind.CONFIRM
        val obscured = MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
        if (confirming && event.flags and obscured != 0) {
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    private fun refreshAccessibilitySetup() {
        if (PhoneService.instance != null) {
            bindingSince = null
            accessibilitySetup = AccessibilitySetup.CONNECTED
            return
        }

        // The enabled-service manager list contains bound services. Read the user's setting
        // to distinguish a service waiting to bind from one that the user has turned off.
        val enabled = screenServiceEnabled(this)
        if (enabled == null) {
            bindingSince = null
            accessibilitySetup = AccessibilitySetup.UNKNOWN
            return
        }
        if (!enabled) {
            bindingSince = null
            accessibilitySetup = AccessibilitySetup.DISABLED
            return
        }

        val now = SystemClock.elapsedRealtime()
        val started = bindingSince ?: now.also { bindingSince = it }
        accessibilitySetup = if (now - started < 1_500L) {
            AccessibilitySetup.CONNECTING
        } else {
            AccessibilitySetup.DISCONNECTED
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            form.notice = "Telefonun ayarlarından Erişilebilirlik bölümünü açın."
        }
    }

    private fun openDefaultAssistantSettings() {
        if (taskSurface != TaskSurface.MAIN || !canUseUi()) return
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            form.notice = "Android ayarlarında Varsayılan uygulamalar bölümünü açın."
        }
    }

    private fun requestAssistantTile() {
        if (taskSurface != TaskSurface.MAIN || !canUseUi()) return
        val statusBar = getSystemService(StatusBarManager::class.java)
        statusBar.requestAddTileService(
            ComponentName(this, AssistantTileService::class.java),
            applicationInfo.loadLabel(packageManager),
            Icon.createWithResource(this, R.drawable.ic_assistant_tile),
            mainExecutor,
        ) { result ->
            form.notice = when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "Yaren Hızlı Ayarlar’da hazır."
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> null
                else -> "Yaren’i Hızlı Ayarlar’ın düzenleme ekranından ekleyebilirsin."
            }
        }
    }

    private fun grantContactsAccess() {
        if (!foreground || AgentController.state.value.active) return
        when (contactsAccess) {
            ContactsAccess.GRANTED -> Unit
            ContactsAccess.NOT_GRANTED -> contactsPermission.launch(Manifest.permission.READ_CONTACTS)
            ContactsAccess.SYSTEM_SETTINGS -> openAppPermissionSettings()
        }
    }

    private fun missingCarrierCallPermissions(): List<String> =
        listOf(Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    private fun grantCalendarAccess() {
        if (taskSurface != TaskSurface.MAIN || !canUseUi() || AgentController.state.value.active) return
        when (calendarAccess) {
            CalendarAccess.GRANTED -> Unit
            CalendarAccess.NOT_GRANTED -> calendarPermission.launch(Manifest.permission.READ_CALENDAR)
            CalendarAccess.SYSTEM_SETTINGS -> openAppPermissionSettings()
        }
    }

    private fun grantCalendarWriteAccess() {
        if (taskSurface != TaskSurface.MAIN || !canUseUi() || AgentController.state.value.active ||
            checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED
        ) return
        when (calendarWriteAccess) {
            CalendarAccess.GRANTED -> Unit
            CalendarAccess.NOT_GRANTED -> calendarWritePermission.launch(Manifest.permission.WRITE_CALENDAR)
            CalendarAccess.SYSTEM_SETTINGS -> openAppPermissionSettings()
        }
    }

    private fun currentCalendarAccess(permission: String, previous: CalendarAccess): CalendarAccess = when {
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED -> CalendarAccess.GRANTED
        previous == CalendarAccess.SYSTEM_SETTINGS -> CalendarAccess.SYSTEM_SETTINGS
        else -> CalendarAccess.NOT_GRANTED
    }

    private fun calendarPermissionResult(permission: String, granted: Boolean): CalendarAccess = when {
        granted -> CalendarAccess.GRANTED
        shouldShowRequestPermissionRationale(permission) -> CalendarAccess.NOT_GRANTED
        else -> CalendarAccess.SYSTEM_SETTINGS
    }

    private fun grantCarrierCallAccess() {
        if (taskSurface != TaskSurface.MAIN || !canUseUi() || AgentController.state.value.active) return
        when (carrierCallAccess) {
            CarrierCallAccess.NOT_GRANTED -> {
                val missing = missingCarrierCallPermissions()
                if (missing.isNotEmpty()) carrierCallPermissions.launch(missing.toTypedArray())
                else carrierCallAccess = CarrierCallAccess.GRANTED
            }
            CarrierCallAccess.SYSTEM_SETTINGS -> openAppPermissionSettings()
            CarrierCallAccess.GRANTED, null -> Unit
        }
    }

    private fun openAppPermissionSettings() {
        val settings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        try {
            startActivity(settings)
        } catch (_: ActivityNotFoundException) {
            form.notice = "Yaren’in izinlerini telefonun uygulama ayarlarından açabilirsin."
        }
    }

    private fun manageSystemSettingsAccess() {
        if (taskSurface != TaskSurface.MAIN || !canUseUi() || AgentController.state.value.active) return
        val settings = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.fromParts("package", packageName, null))
        try {
            startActivity(settings)
        } catch (_: ActivityNotFoundException) {
            form.notice = "Telefon ayarlarında ‘Sistem ayarlarını değiştirme’ iznini açabilirsiniz."
        }
    }

    private fun runTask() {
        val command = form.command.trim()
        if (!canUseUi() || command.isEmpty() || AgentController.state.value.active || voice.listening) return
        val url = form.bridgeUrl.trim()
        val session = form.sessionCode.trim()
        if (ModelGateway.create(url, session, debug) == null) {
            form.showConnection = true
            form.notice = "Ayarlar → Bağlantı bölümündeki erişim kodunu kontrol et."
            return
        }

        form.notice = null
        form.showConnection = false
        if (taskSurface == TaskSurface.MAIN) saveConnection(url, session)
        getSystemService(AutofillManager::class.java)?.cancel()
        cancelFollowUp()
        cancelVoiceInput()
        voice.stopSpeaking()
        val spoken = voiceDraft
        val continueConversation = spoken && handsFreeEnabled()
        val context = if (continueConversation) {
            voiceConversation.priorTurns(panel).takeIf { it.isNotEmpty() }?.let { turns ->
                JSONArray().apply {
                    for (turn in turns) {
                        put(JSONObject().put("user", turn.user).put("assistant", turn.assistant))
                    }
                }
            }
        } else {
            voiceConversation.clear()
            null
        }
        voiceDraft = false
        // The task may first need the target app after Android has recreated this activity.
        val taskForm = form
        AgentController.start(
            applicationContext, command, url, session, taskSurface, conversationContext = context,
            beforeDeviceWork = { taskForm.deviceHandoffTaskId = AgentController.state.value.taskId },
            voiceSession = spoken,
        )
        if (taskSurface == TaskSurface.SYSTEM && AgentController.state.value.active) form.command = ""
        if (AgentController.state.value.active) {
            val taskId = AgentController.state.value.taskId
            if (taskId == null) {
                voiceConversation.clear()
            } else {
                voiceConversation.begin(panel, taskId, command, listenAfterResult = continueConversation)
                scheduleVoiceConversationExpiry()
            }
        }
    }

    private fun saveConnection(url: String, code: String) {
        if (!configuration.saveConnection(url, code)) {
            form.notice = "Bağlantı bilgisi bu telefona kaydedilemedi."
        }
    }

    private fun stopTask() {
        clearCurrentVoiceInput()
        AgentController.stop()
    }

    private fun stopTaskAndListen() {
        val running = AgentController.state.value
        val taskId = running.taskId ?: return
        if (taskSurface != TaskSurface.SYSTEM || !canUseUi() || callOwnsAudio(audio.mode) ||
            !running.active || running.pending != null || running.taskDialogue != null
        ) return
        clearCurrentVoiceInput()
        AgentController.stopOnVisiblePanel()
        val stopped = AgentController.state.value
        if (!canUseUi() || stopped.active || stopped.taskId != taskId ||
            stopped.terminalReason != AgentTerminalReason.STOPPED
        ) return
        form.command = ""
        voiceDraft = false
        toggleListening(null)
    }

    private fun clearCurrentVoiceInput() {
        localConfirmationTaskId = null
        form.taskQuestion = null
        voiceConversation.clear()
        cancelFollowUp()
        cancelVoiceInput()
        voice.stopSpeaking()
    }

    private fun currentRunningTask(taskId: Long): AgentState? = AgentController.state.value.takeIf {
        canUseUi() && it.active && it.taskId == taskId && it.pending == null
    }

    private fun pauseForQuestion(taskId: Long) {
        val state = currentRunningTask(taskId) ?: return
        if (state.taskDialogue != null || !AgentController.pauseForQuestion(taskId)) return
        form.notice = null
        form.taskQuestion = null
        yieldAudio()
    }

    private fun askDuringTask(taskId: Long) {
        val dialogue = currentRunningTask(taskId)?.taskDialogue ?: return
        if (dialogue.waiting) return
        val question = form.taskQuestion?.takeIf { it.first == taskId }?.second?.trim().orEmpty()
        if (question.isBlank()) return
        val url = form.bridgeUrl.trim()
        val session = form.sessionCode.trim()
        if (ModelGateway.create(url, session, debug) == null) {
            form.notice = "Ayarlar → Bağlantı bölümündeki erişim kodunu kontrol et."
            return
        }
        form.notice = null
        form.taskQuestion = null
        AgentController.askDuringTask(applicationContext, taskId, question, url, session)
    }

    private fun resumeTask(taskId: Long) {
        val state = currentRunningTask(taskId) ?: return
        val dialogue = state.taskDialogue ?: return
        if (dialogue.waiting) return
        if (state.deviceWorkStarted) {
            returnToPhone(preserveVoiceConversation = voiceConversation.isOwnedBy(panel))
        }
        if (AgentController.resumeAfterQuestion(taskId)) {
            form.notice = null
            form.taskQuestion = null
        }
    }

    private fun answerPrompt(prompt: AgentPrompt, value: String) {
        if (!canUseUi() || !isCurrentPrompt(prompt.id)) return
        cancelVoiceOwnerCheck()
        cancelFollowUp()
        cancelVoiceInput()
        voice.stopSpeaking()
        form.notice = null
        val returnsToPhone = when (prompt.kind) {
            PromptKind.QUESTION -> value.isNotBlank() && AgentController.state.value.deviceWorkStarted
            PromptKind.CONFIRM -> value == "approve" && !prompt.keepSurfaceOnApproval
            PromptKind.HANDOFF -> value == "resume"
        }
        if (prompt.kind == PromptKind.HANDOFF) voiceConversation.clearIfOwnedBy(panel)
        if (prompt.kind == PromptKind.CONFIRM && voiceConversation.isOwnedBy(panel)) {
            // The panel can pause briefly when Android returns or presents the result.
            localConfirmationTaskId = AgentController.state.value.taskId
        }
        if (returnsToPhone) returnToPhone(
            preserveVoiceConversation = voiceConversation.isOwnedBy(panel)
        )
        AgentController.answer(prompt.id, value)
    }

    private fun returnToPhone(preserveVoiceConversation: Boolean = false) {
        leavingForVoiceTask = preserveVoiceConversation
        if (!preserveVoiceConversation) voiceConversation.clearIfOwnedBy(panel)
        getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(window.decorView.windowToken, 0)
        dismissForTask()
    }

    internal open fun dismissForTask() {
        moveTaskToBack(true)
    }

    internal fun deviceLocked(): Boolean = getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun speakResult(state: AgentState, text: String): Boolean {
        if (voice.speak(text, state.needsPrivateSpeech())) return true
        return state.privateResult && voice.speak("Sonucu ekranda gösterdim.")
    }

    private fun canUseAssistant(device: FamilyDevice): Boolean =
        device.assistantAllowed || (taskSurface == TaskSurface.SYSTEM && device.mode == FamilyMode.FAMILY &&
            GuardianRoutineTarget.hasSelection(this, device.uid))

    private fun canUseUi(): Boolean =
        family?.let(::canUseAssistant) == true && accountUid != null && accountUid == auth.currentUser?.uid && foreground && !isFinishing && hasWindowFocus() &&
            getSystemService(PowerManager::class.java).isInteractive && !deviceLocked()

    private fun toggleListening(prompt: AgentPrompt?) {
        val state = AgentController.state.value
        val target = InputTarget(
            prompt, state.taskId, state.resultId,
            submitHandsFree = prompt == null || prompt.kind == PromptKind.QUESTION,
        )
        if (!canUseUi() || !matchesCurrentInput(target)) return
        if (prompt?.kind == PromptKind.QUESTION) form.typedReplyId = null
        cancelFollowUp()
        voiceConversation.discardFollowUp(panel)
        if (microphoneTarget?.let { it.prompt == prompt } == true) {
            if (voice.inputPhase == SpeechInputPhase.LISTENING) voice.finishListening()
            else if (microphonePermissionTarget == null) cancelVoiceInput()
            return
        }
        if (microphonePermissionTarget != null) return
        cancelVoiceInput()
        microphoneTarget = target
        form.notice = null
        form.confirmationVoiceFeedback = null
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startListening(target)
        } else {
            microphonePermissionTarget = target
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startPermittedListeningIfReady() {
        val target = permittedMicrophoneTarget ?: return
        if (!canUseUi()) return
        permittedMicrophoneTarget = null
        startListening(target)
    }

    private fun startListening(target: InputTarget) {
        if (!isCurrentInput(target)) return
        val microphoneRequestedAt = SystemClock.elapsedRealtime()
        recognition = lifecycleScope.launch {
            if (voice.speaking) {
                voice.stopSpeaking()
                delay(SPEECH_SETTLE_MS)
            }
            val microphoneFree = withTimeoutOrNull(WAKE_MICROPHONE_TIMEOUT_MS) {
                WakeWordState.microphoneInUse.first { !it }
                true
            } == true
            if (!isCurrentInput(target)) return@launch
            if (target.isAutomatic && !voiceConversation.hasPendingFollowUp(panel, AgentController.state.value)) {
                microphoneTarget = null
                return@launch
            }
            if (!microphoneFree || callOwnsAudio(audio.mode)) {
                completeAutomaticTurn(target)
                microphoneTarget = null
                reportInputError(target, if (target.isConfirmation)
                    "Mikrofon kullanılamıyor. Ekrandaki onay veya ret düğmesini kullanabilirsiniz."
                else "Mikrofon kullanılamıyor. Yeniden deneyebilir veya yazabilirsiniz.")
                return@launch
            }
            if (debug && !target.isConfirmation) {
                val elapsed = SystemClock.elapsedRealtime() - microphoneRequestedAt
                Log.d("AgenticDroid", "Voice turn: wake_microphone_released_ms=$elapsed")
            }
            if (target.submitHandsFree && target.prompt == null && handsFreeEnabled()) {
                val gateway = ModelGateway.create(form.bridgeUrl.trim(), form.sessionCode.trim(), debug)
                if (gateway != null) {
                    voiceConnectionPreparation = lifecycleScope.launch { gateway.prepareVoiceConnection() }
                }
            }
            voice.listen(
                confirmation = target.isConfirmation,
                onReady = {
                    if (target.isAutomatic && isCurrentInput(target)) {
                        voiceConversation.markFollowUpStarted(panel, AgentController.state.value)
                    }
                },
                onTranscript = { text ->
                    if (isCurrentInput(target)) {
                        completeAutomaticTurn(target)
                        microphoneTarget = null
                        val prompt = target.prompt
                        when (prompt?.kind) {
                            null -> {
                                form.command = text.take(COMMAND_LIMIT)
                                voiceDraft = true
                                scheduleVoiceSubmission(target, form.command)
                            }
                            PromptKind.QUESTION -> {
                                val reply = text.take(REPLY_LIMIT)
                                form.setReply(prompt.id, reply)
                                scheduleVoiceSubmission(target, reply)
                            }
                            PromptKind.CONFIRM -> handleSpokenConfirmation(target, prompt, text)
                            PromptKind.HANDOFF -> Unit
                        }
                    }
                },
                onError = { error ->
                    if (isCurrentInput(target)) {
                        completeAutomaticTurn(target)
                        microphoneTarget = null
                        cancelVoiceConnectionPreparation()
                        reportInputError(target, error)
                    }
                },
            )
            if (target.isAutomatic || target.submitHandsFree || target.isConfirmation) enforceRecognitionTimeout(target)
        }
    }

    private suspend fun enforceRecognitionTimeout(target: InputTarget) {
        if (microphoneTarget !== target) return
        val started = withTimeoutOrNull(RECOGNIZER_START_TIMEOUT_MS) {
            snapshotFlow { voice.inputPhase }.first { it != SpeechInputPhase.STARTING }
        } != null
        if (microphoneTarget !== target) return
        if (started) {
            val duration = recognitionListenLimitMs(target.isAutomatic, target.isConfirmation)
            withTimeoutOrNull(duration) {
                snapshotFlow { voice.inputPhase }.first { it != SpeechInputPhase.LISTENING }
            }
            if (microphoneTarget !== target) return
            if (voice.inputPhase == SpeechInputPhase.LISTENING) voice.finishListening()
            withTimeoutOrNull(RECOGNIZER_RESULT_TIMEOUT_MS) {
                snapshotFlow { voice.inputPhase }.first { it == SpeechInputPhase.IDLE }
            }
        }
        if (microphoneTarget !== target) return
        completeAutomaticTurn(target)
        cancelVoiceInput()
        if (canUseUi()) {
            val reason = if (started) "Dinleme sona erdi." else "Konuşma tanıma hazır olmadı."
            val recovery = if (target.isConfirmation) "Yeniden deneyebilir veya ekrandaki onay ve ret düğmelerini kullanabilirsiniz."
            else "Yeniden deneyebilir veya yazabilirsiniz."
            reportInputError(target, "$reason $recovery")
        }
    }

    private fun completeAutomaticTurn(target: InputTarget) {
        if (target.isAutomatic && matchesCurrentInput(target)) {
            voiceConversation.completeFollowUp(panel, AgentController.state.value)
        }
    }

    private fun handleSpokenConfirmation(target: InputTarget, prompt: AgentPrompt, text: String) {
        when (spokenConfirmation(text)) {
            SpokenConfirmation.APPROVE -> {
                if (!matchesCurrentInput(target) || !canUseUi() || voice.speaking || callOwnsAudio(audio.mode)) return
                // Opening this card's microphone is an intentional local action. An automatically
                // opened microphone can pick up anyone, so bind its answer to Android user presence.
                if (target.isAutomatic) verifyVoiceOwner(target, prompt) else answerPrompt(prompt, "approve")
            }
            SpokenConfirmation.DECLINE -> answerPrompt(prompt, "decline")
            SpokenConfirmation.REVISE -> revisePrompt(prompt)
            null -> showConfirmationVoiceFeedback(
                target, "Onay yanıtını anlayamadım. Yeniden deneyebilir veya ekrandaki düğmeleri kullanabilirsiniz."
            )
        }
    }

    private fun verifyVoiceOwner(target: InputTarget, prompt: AgentPrompt) {
        val task = target.taskId ?: return
        val uid = accountUid ?: return
        if (voiceOwnerCheck != null) return
        val methods = BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        val manager = getSystemService(BiometricManager::class.java)
        if (manager?.canAuthenticate(methods) != BiometricManager.BIOMETRIC_SUCCESS) {
            showConfirmationVoiceFeedback(target, "Sesli onay için bu kartın mikrofonunu açabilir veya onay düğmesini kullanabilirsin.")
            return
        }
        val check = VoiceOwnerCheck(task, prompt, uid)
        voiceOwnerCheck = check
        try {
            BiometricPrompt.Builder(this).setTitle("Yaren · Sesli onay")
                .setSubtitle(prompt.title).setAllowedAuthenticators(methods).setConfirmationRequired(false).build()
                .authenticate(check.cancel, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (voiceOwnerCheck !== check) return
                        check.authenticatedAt = SystemClock.elapsedRealtime()
                        finishVoiceOwnerCheck()
                    }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        if (voiceOwnerCheck !== check) return
                        voiceOwnerCheck = null
                        if (isCurrentPrompt(prompt.id)) showConfirmationVoiceFeedback(target, "Kimlik doğrulaması tamamlanmadı. İşlem bekliyor.")
                    }
                })
        } catch (_: RuntimeException) {
            cancelVoiceOwnerCheck()
            showConfirmationVoiceFeedback(target, "Android doğrulaması açılamadı. Karttaki mikrofonu veya onay düğmesini kullanabilirsin.")
        }
    }

    private fun finishVoiceOwnerCheck() {
        val check = voiceOwnerCheck ?: return
        val verifiedAt = check.authenticatedAt ?: return
        if (!canUseUi()) return
        val state = AgentController.state.value
        val current = SystemClock.elapsedRealtime() - verifiedAt in 0..3_000 && state.active &&
            state.taskId == check.task && state.pending === check.prompt &&
            auth.currentUser?.uid == check.uid && !voice.speaking && !callOwnsAudio(audio.mode)
        cancelVoiceOwnerCheck()
        if (current) answerPrompt(check.prompt, "approve")
    }

    private fun cancelVoiceOwnerCheck() {
        val check = voiceOwnerCheck ?: return
        voiceOwnerCheck = null
        check.cancel.cancel()
    }

    private fun showConfirmationVoiceFeedback(target: InputTarget, message: String) {
        target.prompt?.let { form.confirmationVoiceFeedback = it.id to message }
    }

    private fun revisePrompt(prompt: AgentPrompt) {
        answerPrompt(prompt, "decline")
        form.notice = "Yeni isteğinizi baştan yazabilir veya söyleyebilirsiniz."
    }

    private fun reportInputError(target: InputTarget, message: String) {
        if (target.isConfirmation) showConfirmationVoiceFeedback(target, message)
        else form.notice = message
    }

    private fun yieldAudio() {
        if (voice.speechToken != null && voice.speechToken == announcementSpeechToken) {
            announcements.interrupt(AgentController.state.value)
        }
        announcementSpeechToken = null
        cancelFollowUp(keepFarewell = true)
        if (microphonePermissionTarget == null && permittedMicrophoneTarget == null) cancelVoiceInput()
        voice.stopSpeaking()
    }

    private fun yieldToCall() {
        pendingDictation = null
        voiceDraft = false
        voiceConversation.clearIfOwnedBy(panel)
        cancelFollowUp()
        cancelVoiceInput()
        voice.stopSpeaking()
    }

    private fun cancelVoiceInput() {
        cancelVoiceConnectionPreparation()
        cancelVoiceSubmission()
        microphoneTarget = null
        microphonePermissionTarget = null
        permittedMicrophoneTarget = null
        recognition?.cancel()
        recognition = null
        voice.cancelListening()
    }

    private fun cancelVoiceConnectionPreparation() {
        voiceConnectionPreparation?.cancel()
        voiceConnectionPreparation = null
    }

    private fun isCurrentInput(target: InputTarget): Boolean =
        canUseUi() && microphoneTarget === target && matchesCurrentInput(target)

    private fun matchesCurrentInput(target: InputTarget): Boolean {
        val state = AgentController.state.value
        if (state.taskId != target.taskId || state.resultId != target.resultId || state.taskDialogue != null) return false
        if (target.isAutomatic && (!voiceConversation.isOwnedBy(panel) || state.yieldVoiceAfterResult ||
                (target.prompt == null && !handsFreeEnabled()) ||
                (target.prompt?.kind == PromptKind.QUESTION && form.typedReplyId == target.prompt.id))
        ) return false
        return when (target.prompt?.kind) {
            null -> !state.active && state.pending == null
            PromptKind.QUESTION, PromptKind.CONFIRM -> state.pending == target.prompt
            PromptKind.HANDOFF -> false
        }
    }

    private fun isCurrentPrompt(id: Long): Boolean = AgentController.state.value.pending?.id == id

    private fun handsFreeEnabled(): Boolean =
        taskSurface == TaskSurface.SYSTEM && configuration.continueVoiceConversation

    private fun scheduleVoiceSubmission(target: InputTarget, transcript: String) {
        if (!target.submitHandsFree || transcript.isBlank()) return
        cancelVoiceSubmission()
        val generation = voiceSubmissionGeneration
        val heardAt = SystemClock.elapsedRealtime()
        voiceSubmission = lifecycleScope.launch {
            delay(VOICE_SUBMISSION_GRACE_MS)
            if (generation != voiceSubmissionGeneration) return@launch
            voiceSubmission = null
            if (!canUseUi() || isFinishing || leavingForVoiceTask ||
                !matchesCurrentInput(target) || microphoneTarget != null || voice.listening ||
                voice.speaking || callOwnsAudio(audio.mode) ||
                SystemClock.elapsedRealtime() - heardAt > VOICE_SUBMISSION_EXPIRY_MS ||
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) return@launch
            val prompt = target.prompt
            val dispatchDelay = SystemClock.elapsedRealtime() - heardAt
            when {
                prompt == null && form.command == transcript && voiceDraft -> runTask()
                prompt?.kind == PromptKind.QUESTION && form.replyFor(prompt.id) == transcript ->
                    answerPrompt(prompt, transcript.trim())
                else -> return@launch
            }
            if (debug) Log.d("AgenticDroid", "Voice turn: transcript_ready_to_dispatch_ms=$dispatchDelay")
        }
    }

    private fun cancelVoiceSubmission() {
        voiceSubmissionGeneration++
        voiceSubmission?.cancel()
        voiceSubmission = null
    }

    private var announcementSpeechToken: String? = null

    private fun presentVoiceState() {
        if (!::voice.isInitialized || !canUseUi() || (taskSurface == TaskSurface.MAIN && !mainConversationShowing) ||
            voice.listening || leavingForVoiceTask ||
            microphoneTarget != null || voiceSubmission != null || callOwnsAudio(audio.mode) ||
            form.speakResponses && voice.waitingForSpeechEngine
        ) return
        val state = AgentController.state.value
        val prompt = state.pending
        // The screen reader owns this review. Opening the microphone automatically could
        // feed its reading of the decision buttons back into speech recognition.
        if (prompt?.kind == PromptKind.CONFIRM && getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled) {
            if (followUpTarget?.isConfirmation == true) cancelFollowUp()
            return
        }
        if (form.speakResponses && voice.speechReady) {
            val announced = if (prompt == null) announcements.announceResult(state, ignoredResultId) { speakResult(state, it) }
            else announcements.announcePrompt(prompt) { voice.speak(it, prompt.privateSpeech || prompt.kind == PromptKind.CONFIRM) }
            if (announced) announcementSpeechToken = voice.speechToken
        }
        if (prompt?.kind == PromptKind.QUESTION && form.typedReplyId == prompt.id) return
        if (prompt != null || handsFreeEnabled()) {
            voiceConversation.takeFarewell(panel, state, ignoredResultId)?.let {
                form.farewell = it
                return
            }
            if (voiceConversation.offerFollowUp(panel, state)) scheduleVoiceConversationExpiry()
            if (voiceConversation.hasPendingFollowUp(panel, state) &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            ) {
                scheduleFollowUp(InputTarget(
                    prompt, state.taskId, state.resultId, isAutomatic = true,
                    submitHandsFree = prompt?.kind != PromptKind.CONFIRM,
                ))
            }
        }
    }

    private fun scheduleFollowUp(target: InputTarget) {
        if (followUpTarget == target && followUp?.isActive == true) return
        cancelFollowUp()
        followUpTarget = target
        followUp = lifecycleScope.launch {
            val completed = voice.playbackActive.awaitSpeechCompletion(
                if (target.isConfirmation) CONFIRMATION_SPEECH_TIMEOUT_MS else SPEECH_COMPLETION_TIMEOUT_MS,
            )
            if (!canUseUi() || !matchesCurrentInput(target)) return@launch
            if (!completed && target.isConfirmation) {
                voice.playbackActive.first { !it }
                if (!canUseUi() || !matchesCurrentInput(target)) return@launch
            } else if (!completed) voice.stopSpeaking()
            delay(SPEECH_SETTLE_MS)
            val draft = target.prompt?.let { form.replyFor(it.id) } ?: form.command
            if (canUseUi() && matchesCurrentInput(target) && microphoneTarget == null &&
                (target.isConfirmation || draft.isBlank()) &&
                !voice.speaking && !callOwnsAudio(audio.mode) &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            ) {
                microphoneTarget = target
                startListening(target)
            }
        }
    }

    private fun cancelAutomaticListening() {
        cancelFollowUp()
        voiceConversation.discardFollowUp(panel)
        cancelVoiceConnectionPreparation()
        cancelVoiceSubmission()
        if (microphoneTarget?.let { it.isAutomatic || it.submitHandsFree } == true) cancelVoiceInput()
    }

    private fun cancelFollowUp(keepFarewell: Boolean = false) {
        if (!keepFarewell) {
            form.farewell = null
            if (AgentController.state.value.terminalReason == AgentTerminalReason.CONVERSATION_ENDED) {
                voiceConversation.clearIfOwnedBy(panel)
            }
        }
        followUp?.cancel()
        followUp = null
        followUpTarget = null
    }
}

private val announcements = AssistantAnnouncements()
private val voiceConversation = VoiceConversation(SystemClock::elapsedRealtime)
private val voiceConversationHandler = Handler(Looper.getMainLooper())
private val expireVoiceConversation = Runnable(voiceConversation::expire)
private var conversationInterruptionsRegistered = false

private fun scheduleVoiceConversationExpiry() {
    voiceConversationHandler.removeCallbacks(expireVoiceConversation)
    voiceConversationHandler.postDelayed(expireVoiceConversation, VoiceConversation.LIFETIME_MS)
}

private fun registerVoiceConversationInterruptions(app: Context) {
    if (conversationInterruptionsRegistered) return
    app.registerReceiver(object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) voiceConversation.clear()
        }
    }, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
    // The panel can be closed while the task works in another app. Its live voice turn
    // still yields when a call takes audio, even if the panel returns after the call.
    app.getSystemService(AudioManager::class.java).addOnModeChangedListener(app.mainExecutor) { mode ->
        if (callOwnsAudio(mode)) voiceConversation.clear()
    }
    conversationInterruptionsRegistered = true
}

private data class InputTarget(
    val prompt: AgentPrompt?,
    val taskId: Long?,
    val resultId: Long?,
    val isAutomatic: Boolean = false,
    val submitHandsFree: Boolean = false,
) {
    val isConfirmation: Boolean get() = prompt?.kind == PromptKind.CONFIRM
}

private const val COMMAND_LIMIT = 1_000
private const val RECOGNIZER_START_TIMEOUT_MS = 5_000L
private const val RECOGNIZER_RESULT_TIMEOUT_MS = 4_000L
private const val REPLY_LIMIT = 500
private const val WAKE_MICROPHONE_TIMEOUT_MS = 1_500L
private const val SPEECH_SETTLE_MS = 450L
private const val SPEECH_COMPLETION_TIMEOUT_MS = 30_000L
private const val CONFIRMATION_SPEECH_TIMEOUT_MS = 8_000L
private const val VOICE_SUBMISSION_GRACE_MS = 250L
private const val VOICE_SUBMISSION_EXPIRY_MS = 2_000L

internal class AgentForm : ViewModel() {
    var configurationLoaded = false
    var voiceTaskOnRecreation: Long? = null
    var ignoredResultOnRecreation: Long? = null
    var deviceHandoffTaskId by mutableStateOf<Long?>(null)
    var farewell by mutableStateOf<VoiceFarewell?>(null)

    var command by mutableStateOf("")
    var bridgeUrl by mutableStateOf("")
    var sessionCode by mutableStateOf("")
    var showConnection by mutableStateOf(true)
    var speakResponses by mutableStateOf(false)
    var continueVoiceConversation by mutableStateOf(false)
    var notice by mutableStateOf<String?>(null)
    var confirmationVoiceFeedback by mutableStateOf<Pair<Long, String>?>(null)
    var typedReplyId: Long? = null
    var taskQuestion by mutableStateOf<Pair<Long, String>?>(null)
    private var replyId by mutableStateOf<Long?>(null)
    private var reply by mutableStateOf("")

    fun takeDeviceHandoff(state: AgentState): Boolean {
        val requested = deviceHandoffTaskId ?: return false
        deviceHandoffTaskId = null
        return state.taskId == requested && state.active && state.deviceWorkStarted &&
            state.pending == null && state.taskDialogue == null
    }

    fun replyFor(promptId: Long): String = if (replyId == promptId) reply else ""

    fun setReply(promptId: Long, text: String) {
        replyId = promptId
        reply = text
    }
}

// Observed results can include on-device calendar or other private data.
private fun AgentState.needsPrivateSpeech() = requestedConfirmation || privateResult || terminalReason == AgentTerminalReason.OBSERVED
