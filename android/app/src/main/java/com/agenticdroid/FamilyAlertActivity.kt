package com.agenticdroid

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Query
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

class FamilyAlertActivity : ComponentActivity() {
    private var opening by mutableStateOf<FamilyAlertOpening?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        trackYarenWindow()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        opening = intent.alertOpening()
        setContent {
            val auth = remember { FirebaseAuth.getInstance() }
            var currentUid by remember { mutableStateOf(auth.currentUser?.uid) }
            DisposableEffect(auth) {
                val listener = FirebaseAuth.AuthStateListener { currentUid = it.currentUser?.uid }
                auth.addAuthStateListener(listener)
                onDispose { auth.removeAuthStateListener(listener) }
            }
            val target = opening
            CepFamilyTheme {
                if (target != null && target.guardian == currentUid &&
                    familyDeviceMode(this@FamilyAlertActivity, target.guardian) == FamilyMode.FAMILY
                ) {
                    key(target) { VerifiedFamilyAlert(target, onBack = ::finish) }
                } else {
                    FamilyAlertsPage(null, "Bu aile uyarısı artık kullanılamıyor.", ::finish)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        opening = intent.alertOpening()
    }

    companion object {
        internal fun intent(context: Context, target: FamilyAlertTarget, guardian: String) =
            Intent(context, FamilyAlertActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .setIdentifier(target.notificationKey(guardian))
                .putExtra("owner", target.owner).putExtra("room", target.room).putExtra("event", target.event)
                .putExtra("guardian", guardian)
    }
}

private data class FamilyAlertOpening(val target: FamilyAlertTarget, val guardian: String)

private fun Intent.alertOpening(): FamilyAlertOpening? {
    val guardian = getStringExtra("guardian")?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,128}")) } ?: return null
    val target = FamilyAlertTarget.fromIds(getStringExtra("owner"), getStringExtra("room"), getStringExtra("event"))
        ?.takeIf { identifier == it.notificationKey(guardian) } ?: return null
    return FamilyAlertOpening(target, guardian)
}

@Composable
private fun VerifiedFamilyAlert(opening: FamilyAlertOpening, onBack: () -> Unit) {
    val (target, guardian) = opening
    val linkRef = remember(target.owner) { FirebaseFirestore.getInstance().collection("familyLinks").document(target.owner) }
    var link by remember(linkRef) { mutableStateOf<FamilyLink?>(null) }
    var status by remember(linkRef) { mutableStateOf<String?>(null) }
    DisposableEffect(linkRef, target.room, guardian) {
        val registration = linkRef.addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
            val confirmed = error == null && snapshot?.isServerConfirmed() == true
            link = snapshot?.takeIf { confirmed }?.familyLink()?.takeIf { it.room == target.room && it.guardian == guardian }
            status = when {
                error != null || confirmed && link == null -> "Bu aile uyarısı artık kullanılamıyor."
                else -> null
            }
        }
        onDispose { registration.remove() }
    }
    FamilyAlertsPage(link, status, onBack, target.event)
}

@Composable
internal fun FamilyAlertsPage(link: FamilyLink?, status: String?, onBack: () -> Unit, event: String? = null) {
    CepFamilyPage("Aile uyarıları", onBack = onBack) {
        CepHeading("Aile uyarıları")
        if (link == null) {
            Text(status ?: "Aile bağlantısı doğrulanıyor…", color = CepMuted)
        } else key(link.owner, link.room, link.guardian, event) {
            if (link.label.isNotBlank()) Text(link.label, color = CepMuted)
            FamilyAlertFeed(link, event)
            if (event == null) {
                CepRule()
                FamilyAlertNotificationOption()
            }
        }
    }
}

@Composable
private fun FamilyAlertNotificationOption() {
    val context = LocalContext.current
    val status by rememberRoutineNotificationStatus(context, FAMILY_ALERT_CHANNEL)
    if (status == RoutineNotificationStatus.ENABLED) {
        TextButton(onClick = {
            ensureFamilyAlertChannel(context)
            openRoutineNotificationSettings(context, FAMILY_ALERT_CHANNEL)
        }) {
            Text("Aile uyarısı bildirim ayarları")
        }
    } else {
        EnableFamilyAlertNotifications()
    }
}

@Composable
private fun FamilyAlertFeed(link: FamilyLink, event: String?) {
    var alerts by remember { mutableStateOf<List<FamilyAlertEntry>?>(null) }
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(link, event) {
        val records = link.alerts()
        val listener = if (event == null) {
            records.orderBy("at", Query.Direction.DESCENDING).limit(30).addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                failed = error != null
                alerts = snapshot?.takeIf { error == null && !it.metadata.isFromCache && !it.metadata.hasPendingWrites() }
                    ?.documents?.mapNotNull(DocumentSnapshot::toFamilyAlert)
            }
        } else {
            records.document(event).addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                failed = error != null
                alerts = snapshot?.takeIf { error == null && it.isServerConfirmed() }?.let {
                    listOfNotNull(it.toFamilyAlert())
                }
            }
        }
        onDispose { listener.remove() }
    }
    val rows = alerts
    when {
        failed -> Text("Uyarılar doğrulanamadı.", color = CepMuted)
        rows == null -> Text("Uyarılar kontrol ediliyor…", color = CepMuted)
        rows.isEmpty() -> Text(if (event == null) "Bu bağlantıda kayıtlı uyarı yok." else "Bu aile uyarısı artık kullanılamıyor.", color = CepMuted)
        else -> for (alert in rows) {
            if (alert.kind == FamilyAlertKind.HELP) {
                Text("Yardım isteği", style = MaterialTheme.typography.titleMedium)
            }
            Text(alert.message, style = MaterialTheme.typography.bodyLarge)
            Text(alert.at.atZone(routineZone).format(alertTimeFormat), color = CepMuted)
            CepRule()
        }
    }
}

private fun DocumentSnapshot.isServerConfirmed() = !metadata.isFromCache && !metadata.hasPendingWrites()

private data class FamilyAlertEntry(val message: String, val at: Instant, val kind: FamilyAlertKind)

private fun DocumentSnapshot.toFamilyAlert(): FamilyAlertEntry? {
    val message = getString("message")?.takeIf { it.isNotBlank() } ?: return null
    val at = getTimestamp("at") ?: return null
    val kind = familyAlertKind() ?: return null
    return FamilyAlertEntry(message, Instant.ofEpochSecond(at.seconds, at.nanoseconds.toLong()), kind)
}

private val alertTimeFormat = DateTimeFormatter.ofPattern("d MMMM yyyy · HH:mm", Locale.forLanguageTag("tr-TR"))
