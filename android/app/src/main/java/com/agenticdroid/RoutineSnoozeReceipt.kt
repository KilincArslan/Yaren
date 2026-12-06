package com.agenticdroid

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant

/** Publish a successfully enqueued reminder without changing the family's plan or reporting completion. */
internal suspend fun shareRoutineSnooze(ctx: Context, occurrence: RoutineOccurrence, expected: FamilyRoutine, until: Instant): Boolean {
    fun eligible() = FirebaseAuth.getInstance().currentUser?.uid == occurrence.owner &&
        familyDeviceMode(ctx, occurrence.owner)?.needsPair == true
    if (!eligible()) return false
    return try {
        withTimeoutOrNull(8_000L) {
            val db = FirebaseFirestore.getInstance()
            val linkRef = db.collection("familyLinks").document(occurrence.owner)
            db.runTransaction { tx ->
                val link = tx.get(linkRef).familyLink() ?: return@runTransaction false
                if (!eligible() || !occurrence.belongsTo(link)) return@runTransaction false
                val plan = link.routines().document(expected.id)
                val day = occurrence.date.toString()
                val current = tx.get(plan)
                val answer = tx.get(plan.collection("answers").document(day))
                if (!current.exists() || current.routine() != expected || answer.exists()) return@runTransaction false
                val ref = plan.collection("snoozes").document(day)
                val time = until.atZone(routineZone)
                val minute = time.hour * 60 + time.minute
                val old = tx.get(ref)
                if (old.getLong("minute") == occurrence.minute.toLong() && old.getLong("untilMinute") == minute.toLong())
                    return@runTransaction true
                if (!eligible() || time.toLocalDate() != occurrence.date) return@runTransaction false
                tx.set(ref, mapOf("minute" to occurrence.minute, "untilMinute" to minute, "at" to FieldValue.serverTimestamp()))
                true
            }.await()
        } == true
    } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
}
