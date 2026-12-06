package com.agenticdroid.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.agenticdroid.ui.theme.YarenColors
import com.agenticdroid.ui.theme.YarenTheme
import com.agenticdroid.ui.theme.YarenThemeChoice
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import com.agenticdroid.AccessibilitySetup
import com.agenticdroid.AssistantOutcome
import com.agenticdroid.AssistantPhase
import com.agenticdroid.AssistantPrompt
import com.agenticdroid.AssistantPromptKind
import com.agenticdroid.AssistantReply
import com.agenticdroid.AssistantTaskDialogue
import com.agenticdroid.AssistantUiActions
import com.agenticdroid.AssistantUiState
import com.agenticdroid.ContactsAccess
import com.agenticdroid.SettingsUiActions
import com.agenticdroid.SettingsUiState
import com.agenticdroid.SpeechInputPhase

internal class AssistantPreviewStates : PreviewParameterProvider<AssistantUiState> {
    override val values = sequenceOf(
        ready,
        ready.copy(inputPhase = SpeechInputPhase.LISTENING, status = "Dinleniyor"),
        running,
        running.copy(
            status = "Görev duraklatıldı",
            taskDialogue = AssistantTaskDialogue(answer = "Ekran ayarları henüz açılmadı."),
        ),
        awaiting(1, AssistantPromptKind.QUESTION, "Hangi ekranı açayım?", "Ekran ayarları veya pil ayarları."),
        awaiting(2, AssistantPromptKind.CONFIRM, "Mesaj gönderilsin mi?", "Uygulama WhatsApp. com.whatsapp\nAlıcı Ayşe Yılmaz. +90 555 010 00 12\n\nMesaj\nBirazdan geliyorum."),
        awaiting(3, AssistantPromptKind.HANDOFF, "Bu adım sizin kontrolünüzde", "Telefonda bekleyen sistem adımını tamamlayın."),
        finished("Görev sona erdi", "Açık uygulama: Ayarlar.", AssistantOutcome.OBSERVED),
        finished("Görev sona erdi", "Sistem yazı ölçeği %100 değerinden %108 değerine değişti.", AssistantOutcome.VERIFIED),
        finished("Görev sona erdi", "İşlemin sonucunu doğrulayamadım.", AssistantOutcome.UNVERIFIED),
        finished("Durduruldu", "Görev durduruldu.", AssistantOutcome.STOPPED),
        finished("Bağlantı hatası", "Sunucuya ulaşılamadı.", AssistantOutcome.FAILED),
    )

    private fun awaiting(id: Long, kind: AssistantPromptKind, title: String, details: String) = ready.copy(
        phase = AssistantPhase.AwaitingUser(AssistantPrompt(id, kind, title, details)),
        acceptsCommands = false,
        status = "Yanıtınız bekleniyor",
    )

    private fun finished(status: String, message: String, outcome: AssistantOutcome) = ready.copy(
        phase = AssistantPhase.Finished(message, outcome),
        status = status,
    )
}

private val ready = AssistantUiState(command = "Ekran ayarlarını aç", acceptsCommands = true)
private val running = ready.copy(
    phase = AssistantPhase.Running, status = "Görev sürüyor", acceptsCommands = false, runningTaskId = 1,
)

@Preview(name = "Cep", widthDp = 390, heightDp = 780)
@Composable
private fun CepStatesPreview(@PreviewParameter(AssistantPreviewStates::class) initial: AssistantUiState) {
    YarenTheme(YarenThemeChoice.Cep) { MockAgentScreen(initial, SettingsUiState()) }
}

@Preview(name = "Gece", widthDp = 390, heightDp = 780)
@Composable
private fun GeceStatesPreview(@PreviewParameter(AssistantPreviewStates::class) initial: AssistantUiState) {
    YarenTheme(YarenThemeChoice.Gece) { MockAgentScreen(initial, SettingsUiState()) }
}

@Preview(name = "İşlem onayı", widthDp = 390, heightDp = 780)
@Composable
private fun ConfirmationPreview() {
    YarenTheme(YarenThemeChoice.Cep) { MockAgentScreen(confirmSample, SettingsUiState()) }
}

@Preview(name = "Yüksek kontrast", widthDp = 390, heightDp = 780)
@Composable
private fun KontrastPreview() {
    YarenTheme(YarenThemeChoice.Kontrast) { MockAgentScreen(confirmSample, SettingsUiState()) }
}

@Preview(name = "Yazı ölçeği 1.3", widthDp = 390, heightDp = 900, fontScale = 1.3f)
@Composable
private fun LargeFontPreview() {
    YarenTheme(YarenThemeChoice.Cep) { MockAgentScreen(confirmSample, SettingsUiState()) }
}

@Preview(name = "İlk kurulum · varsayılan değil", widthDp = 390, heightDp = 1200, fontScale = 1.3f)
@Composable
private fun SetupPreview() {
    MockAgentScreen(AssistantUiState(), SettingsUiState(accessibility = AccessibilitySetup.DISABLED))
}

@Preview(name = "Kurulum tamam · varsayılan asistan", widthDp = 390, heightDp = 1200)
@Composable
private fun SetupDonePreview() {
    MockAgentScreen(
        ready,
        SettingsUiState(isDefaultAssistant = true, contacts = ContactsAccess.GRANTED, showConnection = true),
    )
}

@Preview(name = "Yaren ruh halleri", widthDp = 390, heightDp = 700)
@Composable
private fun YarenGalleryPreview() {
    YarenTheme(YarenThemeChoice.Cep) {
        val c = YarenColors.current
        Column(Modifier.background(c.panel).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                YarenMood.entries.forEach { mood ->
                    Column {
                        YarenAvatar(mood, size = 110.dp)
                        Text(mood.name, color = c.muted)
                    }
                }
            }
        }
    }
}

@Preview(name = "Yaren · tüm temalar", widthDp = 390, heightDp = 420)
@Composable
private fun YarenThemesPreview() {
    Column {
        YarenThemeChoice.entries.drop(1).forEach { choice ->
            YarenTheme(choice) {
                Box(Modifier.background(YarenColors.current.panel).padding(8.dp)) {
                    YarenAvatar(YarenMood.HAPPY, size = 80.dp)
                }
            }
        }
    }
}

private val confirmSample = ready.copy(
    phase = AssistantPhase.AwaitingUser(
        AssistantPrompt(
            9,
            AssistantPromptKind.CONFIRM,
            "Mesaj gönderilsin mi?",
            "Uygulama WhatsApp. com.whatsapp\nAlıcı Ayşe Yılmaz. +90 555 010 00 12\n\nMesaj\nBirazdan geliyorum.",
        ),
    ),
    acceptsCommands = false,
    status = "Onayınız bekleniyor",
)

@Composable
private fun MockAgentScreen(initial: AssistantUiState, initialSettings: SettingsUiState) {
    var assistant by remember(initial) { mutableStateOf(initial) }
    var settings by remember(initialSettings) { mutableStateOf(initialSettings) }
    fun finish(outcome: AssistantOutcome, message: String) {
        assistant = assistant.copy(
            phase = AssistantPhase.Finished(message, outcome),
            status = if (outcome == AssistantOutcome.STOPPED) "Durduruldu" else "Görev sona erdi",
            inputPhase = SpeechInputPhase.IDLE,
            acceptsCommands = settings.accessibility == AccessibilitySetup.CONNECTED,
            runningTaskId = null,
            taskDialogue = null,
        )
    }
    AgentScreen(
        assistant = assistant,
        assistantActions = AssistantUiActions(
            onCommandChange = { assistant = assistant.copy(command = it) },
            onStart = {
                assistant = running.copy(command = assistant.command)
            },
            onStop = { finish(AssistantOutcome.STOPPED, "Örnek görev durduruldu.") },
            onPauseForQuestion = {
                assistant = assistant.copy(status = "Görev duraklatıldı", taskDialogue = AssistantTaskDialogue())
            },
            onTaskQuestionChange = { _, text ->
                assistant = assistant.copy(taskDialogue = assistant.taskDialogue?.copy(question = text))
            },
            onAskDuringTask = {
                assistant = assistant.copy(taskDialogue = AssistantTaskDialogue(answer = "Ekran ayarları henüz açılmadı."))
            },
            onResumeTask = { assistant = assistant.copy(status = "Görev sürüyor", taskDialogue = null) },
            onToggleListening = {
                assistant = assistant.copy(inputPhase = if (assistant.listening) SpeechInputPhase.IDLE else SpeechInputPhase.LISTENING)
            },
            onReplyChange = { _, text -> assistant = assistant.copy(reply = text) },
            onRespond = { _, reply ->
                if (reply == AssistantReply.Decline || reply == AssistantReply.Revise) finish(AssistantOutcome.STOPPED, "Örnek işleme devam edilmedi.")
                else finish(AssistantOutcome.VERIFIED, "Örnek görev tamamlandı.")
            },
            onReturnToPhone = {},
            onSpeakResult = {},
        ),
        settings = settings,
        settingsActions = SettingsUiActions(
            onOpenAccessibilitySettings = {
                settings = settings.copy(accessibility = AccessibilitySetup.CONNECTED)
                assistant = assistant.copy(acceptsCommands = true)
            },
            onRequestContactsAccess = { settings = settings.copy(contacts = ContactsAccess.GRANTED) },
            onSpeakResponsesChange = { settings = settings.copy(speakResponses = it) },
            onShowConnectionChange = { settings = settings.copy(showConnection = it) },
            onSaveConnection = { url, code ->
                settings = settings.copy(gatewayUrl = url, sessionCode = code, showConnection = false)
                true
            },
            onOpenDefaultAssistantSettings = { settings = settings.copy(isDefaultAssistant = true) },
            onRequestAssistantTile = { assistant = assistant.copy(notice = "Kutucuk ekleme istemi Android ekranında açılır.") },
            onWakeWordChange = { settings = settings.copy(wakeWordEnabled = it) },
            onEdgeShortcutChange = { settings = settings.copy(edgeShortcutEnabled = it) },
        ),
    )
}
