package com.agenticdroid

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.MetadataChanges
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate

class RoutineReminderActivity : ComponentActivity() {
    private var occurrence by mutableStateOf<RoutineOccurrence?>(null)
    private var openedNotification by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        trackYarenWindow()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        occurrence = intent.routineOccurrence()
        setContent {
            val auth = remember { FirebaseAuth.getInstance() }
            var uid by remember { mutableStateOf(auth.currentUser?.uid) }
            DisposableEffect(auth) {
                val listener = FirebaseAuth.AuthStateListener { uid = it.currentUser?.uid }
                auth.addAuthStateListener(listener)
                onDispose { auth.removeAuthStateListener(listener) }
            }
            val today = rememberRoutineDay()
            val target = occurrence
            CepFamilyTheme {
                CepFamilyPage("Rutin", onBack = ::finish) {
                    if (target != null && target.owner == uid && target.date == today &&
                        familyDeviceMode(this@RoutineReminderActivity, target.owner)?.needsPair == true
                    ) {
                        key(target, openedNotification) { VerifiedReminder(target, today) }
                    } else {
                        Text("Bu rutin bildirimi artık kullanılamıyor.", color = CepMuted)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        occurrence = intent.routineOccurrence()
        openedNotification++
    }

    companion object {
        internal fun intent(context: Context, occurrence: RoutineOccurrence) =
            Intent(context, RoutineReminderActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .setIdentifier(occurrence.notificationKey)
                .putExtra("owner", occurrence.owner)
                .putExtra("room", occurrence.room)
                .putExtra("routine", occurrence.routineId)
                .putExtra("date", occurrence.date.toString())
                .putExtra("minute", occurrence.minute)
    }
}

private fun Intent.routineOccurrence(): RoutineOccurrence? {
    return RoutineOccurrence.create(
        getStringExtra("owner"), getStringExtra("room"), getStringExtra("routine"),
        getStringExtra("date"), getIntExtra("minute", -1),
    )?.takeIf { identifier == it.notificationKey }
}

@Composable
private fun VerifiedReminder(occurrence: RoutineOccurrence, today: LocalDate) {
    val context = LocalContext.current
    val device = remember(occurrence.owner) { FamilyDevice(context, occurrence.owner) }
    DisposableEffect(device) {
        val registration = device.observe()
        onDispose { registration.remove() }
    }
    val link = device.paired
    when {
        device.linkError -> Text("Aile bağlantısı doğrulanamadı.")
        !device.checked -> Text("Aile bağlantısı kontrol ediliyor…")
        link == null || !occurrence.belongsTo(link) -> Text("Bu rutin bildirimi artık kullanılamıyor.")
        else -> key(link) { ReminderRoutine(link, occurrence, today) }
    }
}

@Composable
private fun ReminderRoutine(link: FamilyLink, occurrence: RoutineOccurrence, today: LocalDate) {
    val ref = remember(link, occurrence) { link.routines().document(occurrence.routineId) }
    var routine by remember { mutableStateOf<FamilyRoutine?>(null) }
    var checked by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    DisposableEffect(ref) {
        val registration = ref.addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, failure ->
            error = failure != null
            checked = snapshot != null && !snapshot.metadata.isFromCache && !snapshot.metadata.hasPendingWrites()
            routine = snapshot?.takeIf { checked && it.exists() }?.routine()
        }
        onDispose { registration.remove() }
    }
    val current = routine
    when {
        error -> Text("Rutine erişilemiyor.")
        !checked -> Text("Rutin kontrol ediliyor…")
        current == null || !occurrence.matches(current, today) -> Text("Bu rutin bildirimi artık kullanılamıyor.")
        else -> {
            CepHeading(current.title)
            if (current.detail.isNotBlank()) Text(current.detail)
            Text("Bugün ${routineTime(current.minute)} · Türkiye saati", color = CepMuted)
            CepRule()
            RoutineAnswer(
                link, current, today, guardian = false,
                reminderAction = { enabled -> SnoozeRoutineReminder(occurrence, enabled) },
            )
        }
    }
}

@Composable
private fun SnoozeRoutineReminder(occurrence: RoutineOccurrence, enabled: Boolean) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<RoutineSnoozeResult?>(null) }
    val now = Instant.now()
    val atDayEnd = now >= occurrence.scheduledAt && occurrence.snoozeUntil(now) == null
    val result = outcome ?: RoutineSnoozeResult.DAY_END.takeIf { atDayEnd }
    val canRequest = result == null || result == RoutineSnoozeResult.FAILED || result == RoutineSnoozeResult.NOTIFICATIONS_DISABLED

    OutlinedButton(
        enabled = enabled && !working && canRequest,
        onClick = {
            working = true
            scope.launch {
                try {
                    outcome = RoutineReminder.snooze(context, occurrence)
                } finally {
                    working = false
                }
            }
        },
    ) { Text("10 dakika sonra hatırlat") }

    val message = if (working) "Hatırlatma ayarlanıyor…" else when (result) {
        RoutineSnoozeResult.SCHEDULED -> "Bu telefon yaklaşık 10 dakika sonra yeniden hatırlatacak."
        RoutineSnoozeResult.LOCAL_ONLY -> "Hatırlatma ertelendi. Aile paneline iletildiği doğrulanamadı."
        RoutineSnoozeResult.DAY_END -> "Bugünün yanıt süresi 10 dakikadan az kaldı."
        RoutineSnoozeResult.UNAVAILABLE -> "Bu hatırlatma artık ertelenemiyor."
        RoutineSnoozeResult.NOTIFICATIONS_DISABLED -> "Hatırlatma için Yaren bildirimlerini Android ayarlarından açın."
        RoutineSnoozeResult.FAILED -> "Hatırlatma ayarlanamadı. Bağlantıyı kontrol edip tekrar deneyin."
        null -> null
    }
    if (message != null) {
        Text(message, color = CepMuted, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
