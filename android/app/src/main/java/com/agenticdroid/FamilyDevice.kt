package com.agenticdroid

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.*
import com.google.firebase.firestore.*
import kotlinx.coroutines.tasks.await
import java.time.LocalDate
import java.util.UUID

internal enum class FamilyMode(val title: String) {
    GENERAL("Genel kullanım"), CHILD("Çocuk"), SENIOR("Yaşlı"), FAMILY("Aile / ebeveyn");
    val needsPair get() = this == CHILD || this == SENIOR
}

private fun familyPreferences(context: Context, uid: String) =
    context.getSharedPreferences("family-device-$uid", Context.MODE_PRIVATE)

internal fun familyDeviceMode(context: Context, uid: String): FamilyMode? {
    val saved = familyPreferences(context, uid).getString("mode", null)
    return FamilyMode.entries.find { it.name == saved }
}

internal enum class CompanionFace(val title: String, val art: Int) {
    YAREN("Yaren", R.drawable.yaren_rest), POF("Pof", R.drawable.yaren_pof), MIR("Mır", R.drawable.yaren_mir), CIK("Cik", R.drawable.yaren_cik)
}

internal data class FamilyLink(val owner: String, val room: String, val guardian: String, val label: String) {
    fun reference() = FirebaseFirestore.getInstance().collection("familyLinks").document(owner)
    fun routines() = reference().collection("sessions").document(room).collection("routines")
}

internal fun DocumentSnapshot.familyLink(): FamilyLink? {
    return FamilyLink(id, getString("room") ?: return null, getString("guardian") ?: return null, getString("label").orEmpty())
}

internal data class FamilyRoutine(
    val id: String, val title: String, val detail: String, val minute: Int, val days: Int,
    val onDay: Long? = null,
) {
    fun scheduled(date: LocalDate): Boolean {
        if (onDay != null) return days == 0 && date.toEpochDay() == onDay
        return days and (1 shl (date.dayOfWeek.value - 1)) != 0
    }
}

internal fun DocumentSnapshot.routine() = FamilyRoutine(id, getString("title").orEmpty(), getString("detail").orEmpty(),
    getLong("minute")?.toInt() ?: 0, getLong("days")?.toInt() ?: 0, getLong("onDay"))

internal class FamilyDevice(context: Context, val uid: String) {
    private val prefs = familyPreferences(context, uid)
    private val db = FirebaseFirestore.getInstance()
    private val link = db.collection("familyLinks").document(uid)
    private val invite = db.collection("familyInvites").document(uid)
    var mode by mutableStateOf(familyDeviceMode(context, uid))
        private set
    var face by mutableStateOf(CompanionFace.entries.find { it.name == prefs.getString("face", null) } ?: CompanionFace.YAREN)
        private set
    var paired by mutableStateOf<FamilyLink?>(null)
        private set
    var checked by mutableStateOf(false)
        private set
    var linkError by mutableStateOf(false)
        private set
    val assistantAllowed get() = mode == FamilyMode.GENERAL || (mode?.needsPair == true && paired != null)
    fun openRoutineConversation(activity: android.app.Activity, link: FamilyLink) {
        if (mode != FamilyMode.FAMILY || link.guardian != uid) return
        GuardianRoutineTarget.choose(activity, link)
        activity.startActivity(AssistantActivity.commandIntent(activity, AssistantEntry.VOICE_BUTTON))
    }
    fun choose(choice: FamilyMode, character: CompanionFace) {
        prefs.edit().putString("mode", choice.name).putString("face", character.name).apply()
        face = character
        mode = choice
    }
    suspend fun chooseAgain() {
        if (mode?.needsPair == true) {
            db.runTransaction { tx ->
                require(!tx.get(link).exists())
                tx.delete(invite)
            }.await()
        }
        prefs.edit().remove("mode").apply()
        mode = null
        paired = null
        checked = false
    }
    fun observe(): ListenerRegistration = link.addSnapshotListener(MetadataChanges.INCLUDE) { doc, err ->
        if (err != null || doc == null || doc.metadata.isFromCache || doc.metadata.hasPendingWrites()) {
            paired = null
            checked = false
            linkError = err != null
        } else {
            linkError = false
            checked = true
            paired = doc.familyLink()
        }
    }
    suspend fun invite(label: String): String {
        val key = UUID.randomUUID().toString()
        invite.set(mapOf("key" to key, "created" to FieldValue.serverTimestamp())).await()
        return Uri.Builder().scheme("yaren").authority("family").appendPath(uid).appendPath(key)
            .appendQueryParameter("name", label.take(64)).build().toString()
    }
    suspend fun scan(raw: String) {
        require(raw.length <= 1024)
        val uri = Uri.parse(raw)
        require(uri.scheme == "yaren" && uri.authority == "family" && uri.pathSegments.size == 2)
        val (owner, key) = uri.pathSegments
        require(owner != uid && owner.matches(Regex("[a-zA-Z0-9_-]{1,128}")) && UUID.fromString(key).toString() == key)
        val label = uri.getQueryParameter("name")?.take(64).orEmpty()
        db.runBatch { batch ->
            batch.set(db.collection("familyLinks").document(owner), mapOf("guardian" to uid, "room" to key, "label" to label))
            batch.delete(db.collection("familyInvites").document(owner))
        }.await()
    }
    suspend fun unlink(connection: FamilyLink) {
        // A stale button must never remove a replacement pairing.
        val ref = db.collection("familyLinks").document(connection.owner)
        db.runTransaction { tx ->
            require(tx.get(ref).getString("room") == connection.room)
            tx.delete(ref)
        }.await()
    }
}
