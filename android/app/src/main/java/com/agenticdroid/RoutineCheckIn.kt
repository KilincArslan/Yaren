package com.agenticdroid

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Per-task, single-use authority. This object never contains Firebase identifiers or routine text. */
internal class RoutineCheckInToken {
    val ref: String = UUID.randomUUID().toString()
    private var stage = Stage.DUE
    private var actualAnswer: String? = null
    private enum class Stage { DUE, ASKING, ANSWERED, CONSUMED }

    val phase: String? get() = when (stage) {
        Stage.DUE -> "due"
        Stage.ANSWERED -> "answered"
        else -> null
    }

    fun beginQuestion(candidate: String): Boolean {
        if (candidate != ref || stage != Stage.DUE) return false
        stage = Stage.ASKING
        return true
    }

    fun answer(value: String) {
        if (stage != Stage.ASKING) return
        if (value.isBlank() || value == "decline") { stage = Stage.CONSUMED; return }
        actualAnswer = value
        stage = Stage.ANSWERED
    }

    fun consume(candidate: String, status: String, quote: String): Boolean {
        val allowed = stage == Stage.ANSWERED && candidate == ref && status in setOf("done", "skipped", "snooze_10m") &&
            quote == actualAnswer
        stage = Stage.CONSUMED
        actualAnswer = null
        return allowed
    }

    fun revoke() { stage = Stage.CONSUMED; actualAnswer = null }
}

internal data class RoutineCheckInCandidate(
    val occurrence: RoutineOccurrence,
    val stamp: String,
    val token: RoutineCheckInToken = RoutineCheckInToken(),
    var verified: Pair<FamilyLink, FamilyRoutine>? = null,
    val onDemand: Boolean = false,
)

internal suspend fun firstVerifiedRoutineCheckIn(
    candidates: Sequence<RoutineCheckInCandidate>,
    verify: suspend (RoutineCheckInCandidate) -> Boolean,
): RoutineCheckInCandidate? = withTimeoutOrNull(4_000L) {
    for (candidate in candidates) {
        if (withTimeoutOrNull(2_500L) { verify(candidate) } == true) return@withTimeoutOrNull candidate
    }
    null
}

internal object RoutineCheckIn {
    private val asked = mutableSetOf<RoutineOccurrence>()
    @Synchronized fun claim(candidate: RoutineCheckInCandidate): Boolean {
        asked.removeAll { it.date != candidate.occurrence.date }
        return asked.add(candidate.occurrence)
    }
    @Synchronized private fun alreadyAsked(occurrence: RoutineOccurrence): Boolean = occurrence in asked
    suspend fun prepare(context: Context, exclude: RoutineOccurrence? = null): RoutineCheckInCandidate? {
        return try {
            val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return null
            if (!ownsPairedMode(context, uid)) return null
            val now = Instant.now()
            val candidates = RoutineReminder.checkInCandidates(context, now).asSequence()
                .filter { it != exclude && it.owner == uid && it.mayDeliver(now) && !alreadyAsked(it) }
                .mapNotNull { occurrence ->
                    val stamp = RoutineReminder.checkInStamp(context, occurrence) ?: return@mapNotNull null
                    if (RoutineReminder.snoozedUntil(context, occurrence)?.isAfter(now) == true) return@mapNotNull null
                    RoutineCheckInCandidate(occurrence, stamp)
                }
            firstVerifiedRoutineCheckIn(candidates) { verify(context, it) }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }

    private fun ownsPairedMode(context: Context, owner: String): Boolean =
        FirebaseAuth.getInstance().currentUser?.uid == owner && familyDeviceMode(context, owner)?.needsPair == true

    private fun current(context: Context, candidate: RoutineCheckInCandidate): Boolean {
        val now = Instant.now()
        val o = candidate.occurrence
        val stamp = RoutineReminder.checkInStamp(context, o)
        val sameState = stamp == candidate.stamp || candidate.onDemand && candidate.stamp == "pending" && stamp == "delivered"
        return ownsPairedMode(context, o.owner) &&
            (if (candidate.onDemand) now.atZone(routineZone).toLocalDate() == o.date else o.mayDeliver(now)) &&
            sameState &&
            (candidate.onDemand || RoutineReminder.snoozedUntil(context, o)?.isAfter(now) != true)
    }

    suspend fun verify(context: Context, candidate: RoutineCheckInCandidate): Boolean {
        if (!current(context, candidate)) return false
        val occurrence = candidate.occurrence
        return try {
            withTimeoutOrNull(5_000L) {
                val db = FirebaseFirestore.getInstance()
                val linkRef = db.collection("familyLinks").document(occurrence.owner)
                val result = db.runTransaction { tx ->
                    val link = tx.get(linkRef).familyLink()?.takeIf(occurrence::belongsTo)
                        ?: return@runTransaction null
                    val itemRef = link.routines().document(occurrence.routineId)
                    val item = tx.get(itemRef)
                    if (!item.exists()) return@runTransaction null
                    val routine = item.routine()
                    if (!occurrence.matches(routine, LocalDate.now(routineZone))) return@runTransaction null
                    val answered = tx.get(itemRef.collection("answers").document(occurrence.date.toString())).exists()
                    VerifiedCheckIn(link, routine, answered)
                }.await()
                if (result?.answered == true) rememberAnswer(context, occurrence)
                if (result == null || result.answered || !current(context, candidate) ||
                    (candidate.verified != null && candidate.verified != (result.link to result.routine))) false
                else { candidate.verified = result.link to result.routine; true }
            } ?: false
        } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
    }

    suspend fun snooze(context: Context, candidate: RoutineCheckInCandidate): RoutineSnoozeResult {
        if (!verify(context, candidate)) return RoutineSnoozeResult.UNAVAILABLE
        val stamp = RoutineReminder.checkInStamp(context, candidate.occurrence) ?: return RoutineSnoozeResult.UNAVAILABLE
        return RoutineReminder.snooze(context, candidate.occurrence, candidate.verified?.second, stamp)
    }

    suspend fun record(context: Context, candidate: RoutineCheckInCandidate, status: String): Boolean {
        if (status !in setOf("done", "skipped") || !current(context, candidate)) return false
        val (link, expected) = candidate.verified ?: return false
        val outcome = try {
            withTimeoutOrNull(8_000L) {
                val routine = link.routines().document(expected.id)
                val answer = routine.collection("answers").document(candidate.occurrence.date.toString())
                routine.firestore.runTransaction { tx ->
                    val found = tx.get(link.reference()).familyLink()
                    val item = tx.get(routine)
                    val existing = tx.get(answer)
                    if (!current(context, candidate) || found == null || found.room != link.room || found.guardian != link.guardian ||
                        !item.exists() || item.routine() != expected) return@runTransaction CheckInWrite.UNAVAILABLE
                    if (existing.exists()) return@runTransaction CheckInWrite.ALREADY_ANSWERED
                    tx.set(answer, mapOf("answer" to status, "at" to FieldValue.serverTimestamp()))
                    CheckInWrite.SAVED
                }.await()
            } ?: CheckInWrite.UNAVAILABLE
        } catch (e: CancellationException) { throw e } catch (_: Exception) { CheckInWrite.UNAVAILABLE }
        if (outcome != CheckInWrite.UNAVAILABLE) rememberAnswer(context, candidate.occurrence)
        return outcome == CheckInWrite.SAVED
    }

    private suspend fun rememberAnswer(context: Context, occurrence: RoutineOccurrence) {
        if (ownsPairedMode(context, occurrence.owner)) withContext(NonCancellable) {
            RoutineReminder.cancelAnswered(context, occurrence)
        }
    }

    private data class VerifiedCheckIn(val link: FamilyLink, val routine: FamilyRoutine, val answered: Boolean)
    private enum class CheckInWrite { SAVED, ALREADY_ANSWERED, UNAVAILABLE }
}
