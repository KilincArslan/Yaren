package com.agenticdroid.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.agenticdroid.AccessibilitySetup
import com.agenticdroid.AssistantPhase
import com.agenticdroid.AssistantUiActions
import com.agenticdroid.AssistantUiState
import com.agenticdroid.CalendarAccess
import com.agenticdroid.CarrierCallAccess
import com.agenticdroid.ContactsAccess
import com.agenticdroid.SettingsUiActions
import com.agenticdroid.SettingsUiState
import com.agenticdroid.ui.theme.YarenColors
import com.agenticdroid.ui.theme.YarenTheme

private enum class Page(val title: String) {
    HOME("Yaren"), ROUTINES("Rutinlerim"), SETTINGS("Ayarlar"), VOICE("Ses ve konuşma"),
    INVOCATION("Yaren’i çağırma"), PERMISSIONS("Uygulama izinleri"), ACCOUNT("Hesap ve cihaz"),
    CONNECTION("Bağlantı")
}

@Composable
internal fun AgentScreen(
    assistant: AssistantUiState,
    assistantActions: AssistantUiActions,
    settings: SettingsUiState,
    settingsActions: SettingsUiActions,
    routines: (@Composable () -> Unit)? = null,
    account: @Composable () -> Unit = {},
    onConversationVisible: (Boolean) -> Unit = {},
) = YarenTheme {
    var page by rememberSaveable { mutableStateOf(Page.HOME) }
    val visibility by rememberUpdatedState(onConversationVisible)
    DisposableEffect(page) {
        visibility(page == Page.HOME)
        onDispose { if (page == Page.HOME) visibility(false) }
    }
    var connectionParent by rememberSaveable { mutableStateOf(Page.SETTINGS) }
    val active = assistant.phase == AssistantPhase.Running || assistant.phase is AssistantPhase.AwaitingUser
    val openConnection = {
        if (page != Page.CONNECTION) connectionParent = page
        page = Page.CONNECTION
        settingsActions.onShowConnectionChange(true)
    }
    val back: () -> Unit = {
        page = when (page) {
            Page.HOME, Page.ROUTINES, Page.SETTINGS -> Page.HOME
            Page.CONNECTION -> {
                settingsActions.onShowConnectionChange(false)
                connectionParent
            }
            else -> Page.SETTINGS
        }
    }
    LaunchedEffect(active, settings.showConnection) {
        if (active) {
            page = Page.HOME
            if (settings.showConnection) settingsActions.onShowConnectionChange(false)
        } else if (settings.showConnection && page != Page.CONNECTION) {
            connectionParent = page
            page = Page.CONNECTION
        }
    }
    BackHandler(page != Page.HOME, back)
    val c = YarenColors.current
    Box(Modifier.fillMaxSize().background(c.canvas).safeDrawingPadding().imePadding(),
        contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 600.dp).fillMaxWidth().fillMaxHeight().padding(horizontal = 22.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                if (page == Page.HOME) {
                    YarenWordmark { Text("Yaren", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() }) }
                    if (!active) TextButton(onClick = { page = Page.SETTINGS }) { Text("Ayarlar") }
                } else {
                    TextButton(onClick = back) {
                        YarenIcon(IconKind.Chevron, c.text, Modifier.size(18.dp).rotate(90f))
                        Spacer(Modifier.width(6.dp))
                        Text("Geri")
                    }
                }
            }
            key(page) {
                val scrolling = rememberScrollState()
                val prompt = (assistant.phase as? AssistantPhase.AwaitingUser)?.prompt?.id
                LaunchedEffect(prompt, active) {
                    if (page == Page.HOME && active) scrolling.scrollTo(0)
                }
                Column(Modifier.fillMaxWidth().verticalScroll(scrolling).padding(bottom = 28.dp)) {
                    if (page != Page.HOME) {
                        Text(page.title, style = MaterialTheme.typography.headlineLarge,
                            modifier = Modifier.padding(bottom = 20.dp).semantics { heading() })
                    }
                    when (page) {
                        Page.HOME -> {
                            if (settings.sessionCode.isBlank() && !active) {
                                MenuItem("Yaren’i bağla", "Sesli ve yazılı komutlar için erişim kodunu gir.", openConnection)
                                Spacer(Modifier.height(14.dp))
                            }
                            AssistantContent(assistant, assistantActions)
                            if (routines != null && !active) {
                                Spacer(Modifier.height(20.dp))
                                MenuItem("Rutinlerim", "Programını gör ve rutinlerini yanıtla.") { page = Page.ROUTINES }
                            }
                        }
                        Page.ROUTINES -> routines?.invoke()
                        Page.SETTINGS -> {
                            listOf(Page.VOICE, Page.INVOCATION, Page.PERMISSIONS, Page.ACCOUNT, Page.CONNECTION)
                                .forEach { target ->
                                    MenuItem(target.title) {
                                        if (target == Page.CONNECTION) openConnection() else page = target
                                    }
                                }
                        }
                        Page.VOICE -> {
                            VoiceSwitch("Yanıtları seslendir", "Yaren’in yanıtlarını sesli duy.",
                                settings.speakResponses, assistant.speechReady, settingsActions.onSpeakResponsesChange)
                            VoiceSwitch("Sohbeti sürdür", "Sesli yanıtın ardından mikrofonu yeniden aç.",
                                settings.continueVoiceConversation, true, settingsActions.onContinueVoiceConversationChange)
                            Text("Konuşman bu cihazda yazıya çevrilir. Yaren, yanıt verebilmek için komut metnini ve son konuşmalarının kısa bağlamını sunucuya gönderir.",
                                color = c.muted, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 20.dp))
                        }
                        Page.INVOCATION -> {
                            HomePreviewMenu()
                            MenuItem("Varsayılan asistan", if (settings.isDefaultAssistant) "Yaren seçili." else "Android ayarlarında Yaren’i seç.",
                                settingsActions.onOpenDefaultAssistantSettings)
                            MenuItem("Hızlı Ayarlar’a ekle", "Bildirim panelinden Yaren’i aç.", settingsActions.onRequestAssistantTile)
                            VoiceSwitch("Hey Yaren", if (settings.isDefaultAssistant) "Çağırma sözü bu cihazda dinlenir." else "Önce Yaren’i varsayılan asistan seç.",
                                settings.wakeWordEnabled, settings.isDefaultAssistant || settings.wakeWordEnabled, settingsActions.onWakeWordChange)
                            VoiceSwitch("Ekran kenarı kısayolu", if (settings.accessibility == AccessibilitySetup.CONNECTED)
                                "Yaren’i hareket ettirebildiğin bir simgeden aç." else "Kısayolu kullanmak için erişilebilirlik iznini aç.",
                                settings.edgeShortcutEnabled, settings.accessibility == AccessibilitySetup.CONNECTED || settings.edgeShortcutEnabled,
                                settingsActions.onEdgeShortcutChange)
                        }
                        Page.PERMISSIONS -> PermissionMenu(settings, settingsActions)
                        Page.ACCOUNT -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { account() }
                        Page.CONNECTION -> CepConnection(settings, settingsActions, back)
                    }
                }
            }
        }
    }
}

@Composable
internal fun MenuItem(title: String, detail: String? = null, onClick: (() -> Unit)? = null) {
    val c = YarenColors.current
    val activate = if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick)
    Row(Modifier.fillMaxWidth().then(activate).heightIn(min = 60.dp).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (detail != null) Text(detail, color = c.muted, style = MaterialTheme.typography.bodyMedium)
        }
        if (onClick != null) YarenIcon(IconKind.Chevron, c.muted, Modifier.size(18.dp).rotate(-90f))
    }
    HorizontalDivider(color = c.outline)
}

@Composable
private fun VoiceSwitch(title: String, detail: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    val c = YarenColors.current
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change)
        .heightIn(min = 66.dp).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, color = c.muted, style = MaterialTheme.typography.bodyMedium)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
    HorizontalDivider(color = c.outline)
}

@Composable
private fun PermissionMenu(settings: SettingsUiState, actions: SettingsUiActions) {
    val accessibilityDetail = when (settings.accessibility) {
        AccessibilitySetup.CONNECTED -> "Açık. Yaren, istediğinde ekrandaki işlemleri yürütebilir."
        AccessibilitySetup.CONNECTING -> "Hizmet bağlanıyor…"
        AccessibilitySetup.DISCONNECTED -> "İzin açık. Bağlantı dönmezse Android ayarlarında Yaren’i kapatıp açabilirsin."
        AccessibilitySetup.UNKNOWN -> "Bağlantı doğrulanamadı. Android ayarlarından kontrol et."
        AccessibilitySetup.DISABLED -> "Telefon ekranındaki işlemler için Android ayarlarından aç."
    }
    MenuItem("Erişilebilirlik", accessibilityDetail, actions.onOpenAccessibilitySettings)
    settings.routineNotifications?.let {
        MenuItem("Rutin bildirimleri", it.description, actions.onManageRoutineNotifications)
    }
    PermissionItem("Rehber", settings.contacts == ContactsAccess.GRANTED, actions.onRequestContactsAccess)
    PermissionItem("Takvimi oku", settings.calendarAccess == CalendarAccess.GRANTED, actions.onRequestCalendarAccess)
    if (settings.calendarAccess == CalendarAccess.GRANTED) {
        PermissionItem("Etkinlik ekle", settings.calendarWriteAccess == CalendarAccess.GRANTED, actions.onRequestCalendarWriteAccess)
    }
    settings.carrierCallAccess?.let { PermissionItem("Telefon aramaları", it == CarrierCallAccess.GRANTED, actions.onRequestCarrierCallAccess) }
    MenuItem("Ekran ayarlarını değiştir", if (settings.canWriteSystemSettings) "İzin açık." else "İzin kapalı.", actions.onManageSystemSettingsAccess)
}

@Composable
private fun PermissionItem(label: String, granted: Boolean, request: () -> Unit) {
    MenuItem(label, if (granted) "İzin açık." else "İzin ver", if (granted) null else request)
}
