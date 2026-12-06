package com.agenticdroid.ui

import android.graphics.Typeface
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.agenticdroid.R
import com.agenticdroid.AssistantOutcome
import com.agenticdroid.AssistantPhase
import com.agenticdroid.AssistantPrompt
import com.agenticdroid.AssistantPromptKind
import com.agenticdroid.AssistantReply
import com.agenticdroid.AssistantUiActions
import com.agenticdroid.AssistantUiState
import com.agenticdroid.SpeechInputPhase
import com.agenticdroid.ui.theme.LocalReducedMotion
import com.agenticdroid.ui.theme.Motion
import com.agenticdroid.ui.theme.YarenColors
import com.agenticdroid.ui.theme.YarenTheme
import kotlinx.coroutines.delay

private val CepPanelShape = RoundedCornerShape(28.dp)
private const val WAVE_BARS = 32

@Composable
internal fun AssistantContent(
    state: AssistantUiState,
    actions: AssistantUiActions,
    modifier: Modifier = Modifier,
    systemPanel: Boolean = false,
    onCompactChange: ((Boolean) -> Unit)? = null,
) {
    YarenTheme(assistantSurface = true) { AssistantPanel(state, actions, modifier, systemPanel, onCompactChange) }
}

@Composable
private fun AssistantPanel(
    state: AssistantUiState,
    actions: AssistantUiActions,
    modifier: Modifier,
    systemPanel: Boolean,
    onCompactChange: ((Boolean) -> Unit)?,
) {
    val c = YarenColors.current
    val phase = state.phase
    val running = phase == AssistantPhase.Running && state.taskDialogue == null
    val canFold = running || (systemPanel && phase == AssistantPhase.Ready)
    var folded by rememberSaveable(running, state.runningTaskId, state.listening) { mutableStateOf(running) }
    val compact = canFold && folded
    SideEffect { onCompactChange?.invoke(compact) }
    val onFold = if (canFold) ({ folded = !folded }) else null
    val animatedSize = if (phase is AssistantPhase.AwaitingUser || LocalReducedMotion.current) {
        Modifier
    } else {
        Modifier.animateContentSize(
            tween(Motion.MediumMillis, easing = Motion.EmphasizedDecelerate),
            alignment = Alignment.BottomCenter,
        )
    }
    val listening = state.inputPhase == SpeechInputPhase.LISTENING
    var levels by remember(listening) { mutableStateOf(emptyList<Float>()) }
    LaunchedEffect(listening, state.inputLevels) {
        val source = state.inputLevels ?: return@LaunchedEffect
        if (!listening) return@LaunchedEffect
        var quietFrames = 0
        source.collect { amplitude ->
            quietFrames = if (amplitude == 0f) quietFrames + 1 else 0
            levels = if (quietFrames >= 4) emptyList() else levels.takeLast(WAVE_BARS - 1) + amplitude
        }
    }

    Column(
        modifier.fillMaxWidth()
            .then(animatedSize)
            .clip(CepPanelShape)
            .background(c.panel)
            .border(1.dp, c.outline, CepPanelShape)
            .padding(horizontal = if (compact) 12.dp else 20.dp, vertical = if (compact) 4.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 0.dp else 16.dp),
    ) {
        if (systemPanel && !compact) {
            Box(
                Modifier.align(Alignment.CenterHorizontally).size(28.dp, 3.dp)
                    .background(c.outline, RoundedCornerShape(50)),
            )
        }
        val voiceScene = !compact && (phase == AssistantPhase.Ready ||
            (phase is AssistantPhase.AwaitingUser && phase.prompt.kind == AssistantPromptKind.QUESTION))
        if (voiceScene) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                YarenAvatar(yarenMoodFor(state), size = 76.dp, decorative = true)
                if (onFold != null) IconButton(onClick = onFold, modifier = Modifier.align(Alignment.TopEnd)
                    .size(48.dp).semantics { contentDescription = "Paneli küçült" }) {
                    YarenIcon(IconKind.Chevron, c.muted, Modifier.size(20.dp))
                }
            }
        } else CepHeader(
            title = if (systemPanel && !compact) "Yaren" else null,
            status = when {
                state.listening -> if (listening) "Dinliyorum" else state.inputPhase.label
                phase == AssistantPhase.Running -> state.status.ifBlank { "Görev sürüyor" }
                compact -> "Hazır"
                else -> null
            },
            mood = yarenMoodFor(state),
            compact = compact,
            onFold = onFold,
            onReplay = actions.onSpeakResult.takeIf { phase is AssistantPhase.Finished && state.speechReady && !state.listening },
            onStop = when {
                compact && running -> actions.onStop
                compact && state.listening -> ({ actions.onToggleListening(null) })
                else -> null
            },
            stopLabel = if (state.listening) state.inputPhase.stopLabel else "Durdur",
        )
        if (listening) CepWaveform(levels)
        if (state.listening && state.transcriptPreview.isNotBlank()) {
            Text(state.transcriptPreview, style = MaterialTheme.typography.bodyLarge)
        }
        state.notice?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodyMedium,
                color = c.danger,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (!compact) {
            when (phase) {
                AssistantPhase.Ready -> CepCommand(state, actions, showHeading = true)
                AssistantPhase.Running -> RunningBody(state, actions)
                is AssistantPhase.AwaitingUser -> PromptBody(phase.prompt, state, actions)
                is AssistantPhase.Finished -> FinishedBody(phase, state, actions)
            }
        }
    }
}

@Composable
private fun CepHeader(
    title: String?,
    status: String?,
    mood: YarenMood,
    compact: Boolean,
    onFold: (() -> Unit)?,
    onReplay: (() -> Unit)?,
    onStop: (() -> Unit)?,
    stopLabel: String,
) {
    val c = YarenColors.current
    val largeText = LocalDensity.current.fontScale >= 1.5f
    Column {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            YarenAvatar(mood, size = if (compact) 36.dp else 48.dp, decorative = true)
            if (title != null) {
                Text(title, style = MaterialTheme.typography.titleLarge, color = c.text)
            }
            if (status != null && !largeText) {
                CepStatus(status, Modifier.weight(1f), if (title == null) TextAlign.Start else TextAlign.End)
            } else {
                Box(Modifier.weight(1f))
            }
            if (onReplay != null) {
                IconButton(onClick = onReplay, modifier = Modifier.size(48.dp).semantics { contentDescription = "Sonucu seslendir" }) {
                    YarenIcon(IconKind.Speaker, c.text, Modifier.size(22.dp))
                }
            }
            if (onStop != null) CepAction(stopLabel, onStop, IconKind.Stop)
            if (onFold != null) {
                val label = if (compact) "Paneli genişlet" else "Paneli küçült"
                IconButton(
                    onClick = onFold,
                    modifier = Modifier.size(48.dp).semantics { contentDescription = label },
                ) {
                    YarenIcon(IconKind.Chevron, c.text, Modifier.size(20.dp).rotate(if (compact) 180f else 0f))
                }
            }
        }
        if (status != null && largeText) CepStatus(status, Modifier.padding(bottom = if (compact) 8.dp else 0.dp))
    }
}

@Composable
private fun CepStatus(text: String, modifier: Modifier = Modifier, alignment: TextAlign = TextAlign.Start) {
    Text(
        text,
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = YarenColors.current.muted,
        textAlign = alignment,
    )
}

@Composable
private fun Heading(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.headlineSmall,
        modifier = Modifier.semantics { heading() },
    )
}

@Composable
private fun CepCommand(state: AssistantUiState, actions: AssistantUiActions, showHeading: Boolean) {
    var writing by rememberSaveable { mutableStateOf(false) }
    val chooseWriting = {
        actions.onEditCommand()
        writing = true
    }
    LaunchedEffect(state.openCommandEditor) {
        if (state.openCommandEditor && showHeading) chooseWriting()
    }
    LaunchedEffect(state.listening) { if (state.listening) writing = false }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (showHeading && !writing && state.listening && state.transcriptPreview.isBlank()) {
            Text(
                state.inputPhase.label,
                modifier = Modifier.align(Alignment.CenterHorizontally).semantics { heading() },
                style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center,
            )
        }
        VoiceComposer(
            writing = writing, listening = state.listening, voiceLabel = if (state.listening) state.inputPhase.stopLabel else "Konuş",
            value = state.command, fieldLabel = "Komutunuz", writeLabel = "Komut yaz, klavyeyi aç",
            onValueChange = actions.onCommandChange, onWrite = chooseWriting,
            onVoice = { writing = false; actions.onToggleListening(null) },
            canSend = state.acceptsCommands && state.command.isNotBlank() && !state.listening,
            onSend = actions.onStart,
        )
    }
}

@Composable
private fun VoiceComposer(
    writing: Boolean, listening: Boolean, voiceLabel: String,
    value: String, fieldLabel: String, writeLabel: String,
    onValueChange: (String) -> Unit, onWrite: () -> Unit, onVoice: () -> Unit,
    canSend: Boolean, onSend: () -> Unit,
) {
    val c = YarenColors.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    val send = { if (canSend) { keyboard?.hide(); onSend() } }
    if (writing) {
        LaunchedEffect(Unit) { focus.requestFocus(); keyboard?.show() }
        YarenTextField(
            value = value, onValueChange = onValueChange, label = fieldLabel,
            modifier = Modifier.focusRequester(focus), singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
            trailingIcon = {
                IconButton(onClick = send, enabled = canSend,
                    modifier = Modifier.size(48.dp).semantics { contentDescription = "Gönder" }) {
                    YarenIcon(IconKind.Send, if (canSend) c.accent else c.muted, Modifier.size(22.dp))
                }
            },
        )
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
        TextButton(onClick = { keyboard?.hide(); onVoice() },
            modifier = Modifier.weight(1f, fill = false).heightIn(min = 48.dp)
                .background(c.accentSoft, RoundedCornerShape(24.dp))) {
            YarenIcon(if (listening) IconKind.Stop else IconKind.Mic, c.accent, Modifier.size(20.dp))
            Spacer(Modifier.size(6.dp))
            Text(voiceLabel, color = c.text, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
        }
        if (!writing) {
            TextButton(onClick = onWrite, modifier = Modifier.heightIn(min = 48.dp)
                .semantics { contentDescription = writeLabel }) {
                YarenIcon(IconKind.Chat, c.accent, Modifier.size(20.dp))
                Spacer(Modifier.size(6.dp))
                Text("Yaz", color = c.text, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun CepAction(label: String, action: () -> Unit, icon: IconKind) {
    val c = YarenColors.current
    TextButton(onClick = action, modifier = Modifier.heightIn(min = 48.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            YarenIcon(icon, c.text, Modifier.size(18.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, color = c.text)
        }
    }
}

@Composable
private fun CepWaveform(levels: List<Float>) {
    val c = YarenColors.current
    val reduced = LocalReducedMotion.current
    Canvas(Modifier.fillMaxWidth().height(22.dp)) {
        val gap = 12.dp.toPx()
        for (i in 0 until 5) {
            val offset = if (reduced) 0 else kotlin.math.abs(i - 2) * 2
            val level = levels.getOrNull(levels.lastIndex - offset)?.coerceIn(0f, 1f) ?: 0f
            val radius = (if (reduced) 3f else 2.3f + level * (4.4f - kotlin.math.abs(i - 2))).dp.toPx()
            drawCircle(c.accent.copy(alpha = .48f + .52f * level), radius,
                center = Offset(center.x + (i - 2) * gap, center.y))
        }
    }
}

@Composable
private fun OtherOptions(open: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 48.dp).semantics {
            stateDescription = if (open) "Açık" else "Kapalı"
        },
    ) {
        Text("Diğer seçenekler", style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.size(6.dp))
        YarenIcon(IconKind.Chevron, YarenColors.current.muted, Modifier.size(20.dp).rotate(if (open) 180f else 0f))
    }
}

@Composable
private fun RunningBody(state: AssistantUiState, actions: AssistantUiActions) {
    var optionsOpen by rememberSaveable(state.runningTaskId) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StopButton(actions.onStop)
        val taskId = state.runningTaskId
        val dialogue = state.taskDialogue
        if (taskId != null && dialogue != null) {
            YarenTextField(
                value = dialogue.question,
                onValueChange = { actions.onTaskQuestionChange(taskId, it) },
                label = "Görev hakkındaki sorunuz",
                minLines = 2,
            )
            YarenButton(
                "Sor", { actions.onAskDuringTask(taskId) },
                enabled = dialogue.question.isNotBlank() && !dialogue.waiting,
                kind = ButtonKind.Tonal,
            )
            val response = if (dialogue.waiting) "Yanıt hazırlanıyor." else dialogue.answer
            if (!response.isNullOrBlank()) {
                Text(
                    response,
                    modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            YarenButton("Göreve devam et", { actions.onResumeTask(taskId) }, enabled = !dialogue.waiting)
        } else if (taskId != null || state.canInterruptWithVoice) {
            OtherOptions(optionsOpen) { optionsOpen = !optionsOpen }
            if (optionsOpen) {
                if (taskId != null) {
                    YarenButton("Görev hakkında sor", { actions.onPauseForQuestion(taskId) }, kind = ButtonKind.Outlined)
                }
                if (state.canInterruptWithVoice) {
                    YarenButton("Durdur ve konuş", actions.onStopAndListen, kind = ButtonKind.Outlined, icon = IconKind.Mic)
                }
            }
        }
    }
}

@Composable
private fun PromptBody(prompt: AssistantPrompt, state: AssistantUiState, actions: AssistantUiActions) {
    val c = YarenColors.current
    val kicker = when (prompt.kind) {
        AssistantPromptKind.QUESTION -> "Yanıtınız gerekiyor"
        AssistantPromptKind.CONFIRM -> "İşlem onayı"
        AssistantPromptKind.HANDOFF -> "Sıra sizde"
    }
    var armed by remember(prompt) { mutableStateOf(false) }
    var optionsOpen by remember(prompt) { mutableStateOf(false) }
    LaunchedEffect(prompt) {
        if (prompt.kind == AssistantPromptKind.CONFIRM) {
            delay(450)
            armed = true
        }
    }
    val stop: @Composable () -> Unit = {
        YarenButton("Durdur", actions.onStop, kind = ButtonKind.DangerOutlined, icon = IconKind.Stop)
    }
    val confirmation = prompt.kind == AssistantPromptKind.CONFIRM
    val group = if (confirmation) Modifier.semantics {
        isTraversalGroup = true
        traversalIndex = -1f
        paneTitle = kicker
    } else Modifier
    Column(Modifier.fillMaxWidth().then(group), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (confirmation) {
            key(prompt) { ConfirmationReview(prompt, kicker) }
        } else {
            Staggered(0) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(kicker, style = MaterialTheme.typography.labelMedium, color = c.accent)
                    Text(prompt.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                }
            }
            if (prompt.details.isNotBlank()) Staggered(1) {
                Text(prompt.details, style = MaterialTheme.typography.bodyLarge)
            }
        }
        when (prompt.kind) {
            AssistantPromptKind.QUESTION -> key(prompt.id) {
                var writing by rememberSaveable { mutableStateOf(false) }
                VoiceComposer(
                    writing = writing, listening = state.listening,
                    voiceLabel = if (state.listening) state.inputPhase.stopLabel else "Sesle yanıtla",
                    value = state.reply, fieldLabel = "Yanıtınız", writeLabel = "Yanıtı yazarak ver",
                    onValueChange = { actions.onReplyChange(prompt.id, it) },
                    onWrite = { actions.onEditReply(prompt.id); writing = true },
                    onVoice = { writing = false; actions.onToggleListening(prompt.id) },
                    canSend = state.reply.isNotBlank() && !state.listening,
                    onSend = { actions.onRespond(prompt.id, AssistantReply.Answer(state.reply)) },
                )
                stop()
            }

            AssistantPromptKind.CONFIRM -> {
                // Onay yalnızca "İşlemi onayla" düğmesinin açık dokunuşuyla iletilir.
                // Karar düğmeleri kademeli girişe katılmaz; son konumlarında dururlar.
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    YarenButton(
                        "Onay verme",
                        { actions.onRespond(prompt.id, AssistantReply.Decline) },
                        modifier = Modifier.semantics { traversalIndex = -2f },
                        kind = ButtonKind.Neutral,
                        minHeight = 64.dp,
                    )
                    YarenButton(
                        "İşlemi onayla",
                        { actions.onRespond(prompt.id, AssistantReply.Approve) },
                        modifier = Modifier.semantics { traversalIndex = -1f },
                        kind = ButtonKind.Approve,
                        enabled = armed,
                        minHeight = 64.dp,
                    )
                }
                Staggered(2) { stop() }
                OtherOptions(optionsOpen) { optionsOpen = !optionsOpen }
                if (optionsOpen) {
                    YarenButton(
                        if (state.listening) state.inputPhase.stopLabel else "Onay yanıtını söyle",
                        { actions.onToggleListening(prompt.id) },
                        kind = ButtonKind.Tonal,
                        icon = IconKind.Mic,
                    )
                    YarenButton("İsteği değiştir", { actions.onRespond(prompt.id, AssistantReply.Revise) }, kind = ButtonKind.Outlined)
                }
                val feedback = state.confirmationVoiceFeedback
                if (!state.listening && feedback != null) {
                    Text(
                        feedback,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier
                            .animateContentSize(Motion.gentle())
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            AssistantPromptKind.HANDOFF -> {
                Staggered(2) {
                    Text(
                        "İşlemi telefonda yaptıktan sonra Yaren’e dönün ve Devam et’i seçin.",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                Staggered(3) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        YarenButton("Telefona dön", { actions.onReturnToPhone(prompt.id) })
                        YarenButton("Devam et", { actions.onRespond(prompt.id, AssistantReply.Resume) }, kind = ButtonKind.Outlined)
                        YarenButton("Görevi burada bitir", { actions.onRespond(prompt.id, AssistantReply.Decline) }, kind = ButtonKind.Outlined)
                    }
                }
                Staggered(4) { stop() }
            }
        }
    }
}

@Composable
private fun ConfirmationReview(prompt: AssistantPrompt, kicker: String) {
    val reader = LocalContext.current.getSystemService(AccessibilityManager::class.java)
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val description = if (prompt.details.isEmpty()) prompt.title else prompt.title + "\n" + prompt.details
    val colors = YarenColors.current
    val style = MaterialTheme.typography.titleLarge
    var headingView by remember { mutableStateOf<TextView?>(null) }
    var initiallyFocused by remember { mutableStateOf(false) }
    LaunchedEffect(windowFocused, headingView) {
        val view = headingView ?: return@LaunchedEffect
        if (windowFocused && reader.isTouchExplorationEnabled && !initiallyFocused) {
            withFrameNanos { }
            initiallyFocused = view.isAccessibilityFocused ||
                view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(kicker, Modifier.clearAndSetSemantics { }, style = MaterialTheme.typography.labelMedium, color = colors.accent)
        AndroidView(
            modifier = Modifier.fillMaxWidth().semantics { traversalIndex = -3f },
            factory = { context ->
                object : TextView(context) {
                    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(info)
                        info.setRequestInitialAccessibilityFocus(true)
                    }
                }.apply {
                    isAccessibilityHeading = true
                    isScreenReaderFocusable = true
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    includeFontPadding = false
                    typeface = Typeface.create(resources.getFont(R.font.cep_archivo), 600, false)
                    headingView = this
                }
            },
            update = { view ->
                view.text = prompt.title
                view.contentDescription = description
                view.textSize = style.fontSize.value
                view.setTextColor(colors.text.toArgb())
            },
        )
        if (prompt.details.isNotBlank()) Column(Modifier.clearAndSetSemantics { }) { ConfirmDetails(prompt.details) }
    }
}

/** Core'un onay biçimi: "Uygulama …", "Alıcı …", boş satır, "Mesaj" ve mesaj metni. */
internal class ParsedConfirmDetails(val app: String?, val recipient: String?, val message: String)

/**
 * Ayrıştırma başarısız olursa veya tanınmayan bir satır varsa null döner; o zaman ayrıntı
 * olduğu gibi gösterilir. Ayrışan durumda da hiçbir karakter kaybolmaz.
 */
internal fun parseConfirmDetails(details: String): ParsedConfirmDetails? {
    val lines = details.split("\n")
    if (lines.size < 5) return null
    if (!lines[0].startsWith("Uygulama ") || !lines[1].startsWith("Alıcı ")) return null
    if (lines[2].isNotEmpty() || lines[3] != "Mesaj") return null
    val message = lines.drop(4).joinToString("\n")
    if (message.isBlank()) return null
    return ParsedConfirmDetails(lines[0].removePrefix("Uygulama "), lines[1].removePrefix("Alıcı "), message)
}

@Composable
private fun ConfirmDetails(details: String) {
    val parsed = remember(details) { parseConfirmDetails(details) }
    if (parsed == null) {
        Text(details, style = MaterialTheme.typography.bodyLarge)
        return
    }
    val c = YarenColors.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        parsed.app?.let { DetailRow("Uygulama", it) }
        parsed.recipient?.let { DetailRow("Alıcı", it) }
        Text("Mesaj", style = MaterialTheme.typography.labelMedium, color = c.muted)
        QuoteBlock(parsed.message)
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = YarenColors.current.muted)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun FinishedBody(
    phase: AssistantPhase.Finished,
    state: AssistantUiState,
    actions: AssistantUiActions,
) {
    val c = YarenColors.current
    val (label, color) = when (phase.outcome) {
        AssistantOutcome.VERIFIED -> "Tamamlandı ve doğrulandı" to c.ok
        AssistantOutcome.OBSERVED -> "Ekranda görülen" to c.text
        AssistantOutcome.DISPATCHED -> "İstek iletildi" to c.text
        AssistantOutcome.REPLIED -> "Yaren’in yanıtı" to c.text
        AssistantOutcome.CONVERSATION_ENDED -> "Sohbet sona erdi" to c.muted
        AssistantOutcome.UNVERIFIED -> "Sonuç doğrulanamadı" to c.warn
        AssistantOutcome.STOPPED -> "Durduruldu" to c.muted
        AssistantOutcome.FAILED -> "Tamamlanamadı" to c.danger
    }
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (phase.outcome != AssistantOutcome.REPLIED && phase.outcome != AssistantOutcome.CONVERSATION_ENDED) {
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                color = color,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (phase.message.length > 100) {
            Text(phase.message, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        } else {
            Heading(phase.message)
        }
        CepCommand(state, actions, showHeading = false)
    }
}
