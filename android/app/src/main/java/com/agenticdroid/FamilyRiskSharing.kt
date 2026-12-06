package com.agenticdroid

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.MetadataChanges
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

internal fun FamilyLink.session() = reference().collection("sessions").document(room)
internal fun FamilyLink.riskSharingDocument() = session().collection("sharing").document("risk")
internal fun FamilyLink.alerts() = session().collection("alerts")

@Composable
internal fun FamilyRiskSharingSetting(link: FamilyLink) {
    val context = LocalContext.current.applicationContext
    val sharing = remember(link.owner, link.room) { link.riskSharingDocument() }
    var enabled by remember(sharing) { mutableStateOf<Boolean?>(null) }
    var readFailed by remember(sharing) { mutableStateOf(false) }
    var changeFailed by remember(sharing) { mutableStateOf(false) }
    var busy by remember(sharing) { mutableStateOf(false) }
    var confirm by remember(sharing) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    DisposableEffect(sharing) {
        val registration = sharing.addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, failure ->
            readFailed = failure != null
            enabled = snapshot?.takeIf {
                failure == null && !it.metadata.isFromCache && !it.metadata.hasPendingWrites()
            }?.let { it.getBoolean("enabled") == true }
        }
        onDispose { registration.remove() }
    }

    fun change(value: Boolean) {
        if (busy || enabled == null) {
            return
        }
        busy = true
        changeFailed = false
        confirm = false
        scope.launch {
            try {
                sharing.firestore.runTransaction { tx ->
                    check(FirebaseAuth.getInstance().currentUser?.uid == link.owner &&
                        familyDeviceMode(context, link.owner)?.needsPair == true)
                    val current = checkNotNull(tx.get(link.reference()).familyLink())
                    check(current.room == link.room && current.guardian == link.guardian)
                    tx.set(sharing, mapOf("enabled" to value))
                }.await()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                changeFailed = true
            } finally {
                busy = false
            }
        }
    }

    Text("Aile uyarıları", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
    Text(
        "Açarsan Yaren, konuşmada anlattığın ciddi bir sağlık veya güvenlik durumuyla ilgili sözlerinden " +
            "kısa bir alıntıyı yalnızca şu anda eşleştiğin aile üyenin Yaren paneline otomatik gönderir.",
    )
    Text(
        "Uyarı Yaren’de bu aile bağlantısında saklanır. Kapatınca yeni paylaşım durur. Aile bağlantısı " +
            "etkinken önceki uyarılar görülebilir. Acil yardım gerektiğinde doğrudan yardım iste.",
        color = CepMuted,
        style = MaterialTheme.typography.bodyMedium,
    )
    val status = when {
        busy -> "Paylaşım ayarı kaydediliyor…"
        changeFailed -> "Paylaşım ayarı kaydedilemedi. Bağlantıyı kontrol et."
        readFailed -> "Paylaşım ayarı doğrulanamadı."
        enabled == null -> "Paylaşım ayarı kontrol ediliyor…"
        enabled == true -> "Otomatik paylaşım açık."
        else -> "Otomatik paylaşım kapalı."
    }
    Text(status, color = CepMuted, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    when (enabled) {
        true -> TextButton(onClick = { change(false) }, enabled = !busy) { Text("Paylaşımı kapat") }
        false -> TextButton(onClick = { confirm = true }, enabled = !busy) { Text("Paylaşımı aç") }
        null -> Unit
    }
    if (confirm && enabled == false) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Aile uyarıları açılsın mı?") },
        text = { Text("Ciddi bir durum bildirdiğinde sözlerinden kısa bir alıntı eşleştiğin aile üyenle otomatik paylaşılır.") },
        confirmButton = { TextButton(onClick = { change(true) }) { Text("Paylaşımı aç") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Vazgeç") } },
    )
}
