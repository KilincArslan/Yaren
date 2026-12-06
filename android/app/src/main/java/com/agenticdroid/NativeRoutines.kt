package com.agenticdroid

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.coroutines.coroutineContext

internal data class RoutineSummaryItem(val title: String, val minute: Int, val answer: String?)

internal fun routineSummary(items: List<RoutineSummaryItem>): String {
    if (items.isEmpty()) return "Bugün için planlanmış rutinin yok."
    return "Bugünkü rutinlerin: " + items.sortedBy { it.minute }.joinToString("; ") { item ->
        val time = String.format(Locale.ROOT, "%02d:%02d", item.minute / 60, item.minute % 60)
        val answer = when (item.answer) {
            "done" -> ", tamamladığını bildirdin"
            "skipped" -> ", atladığını bildirdin"
            else -> ""
        }
        "$time ${item.title}$answer"
    } + "."
}

internal fun routineScheduledToday(days: Long, onDay: Long?, today: LocalDate): Boolean =
    if (onDay != null) days == 0L && onDay == today.toEpochDay()
    else days in 1..127 && days.toInt() and (1 shl (today.dayOfWeek.value - 1)) != 0
internal object NativeRoutines {
    data class ReadResult(val observed: Boolean, val message: String, val next: RoutineCheckInCandidate? = null)
    private val zone = ZoneId.of("Europe/Istanbul")
    private val unavailable = ReadResult(false, "Rutinlerini şu anda doğrulayamadım. Daha sonra tekrar dene.")

    suspend fun read(context: Context, next: Boolean = false): ReadResult {
        val auth = FirebaseAuth.getInstance()
        val uid = auth.currentUser?.uid ?: return unavailable
        fun eligible() = auth.currentUser?.uid == uid && familyDeviceMode(context, uid)?.needsPair == true
        if (!eligible()) return unavailable
        return try {
            withTimeoutOrNull(20_000) {
                val db = FirebaseFirestore.getInstance()
                val linkRef = db.collection("familyLinks").document(uid)
                val link = linkRef.get(Source.SERVER).await()
                if (!eligible() || !link.exists() || link.metadata.isFromCache || link.metadata.hasPendingWrites()) return@withTimeoutOrNull unavailable
                val room = link.getString("room") ?: return@withTimeoutOrNull unavailable
                val guardian = link.getString("guardian") ?: return@withTimeoutOrNull unavailable
                val day = LocalDate.now(zone)
                val collection = linkRef.collection("sessions").document(room).collection("routines")
                // Recurring records and today's one-off records are separately bounded. Old
                // one-off records never crowd today's results out of the query.
                val recurring = collection.whereGreaterThan("days", 0).limit(51).get(Source.SERVER).await()
                val oneOff = collection.whereEqualTo("onDay", day.toEpochDay()).limit(51).get(Source.SERVER).await()
                if (recurring.metadata.isFromCache || recurring.metadata.hasPendingWrites() || recurring.size() > 50 ||
                    oneOff.metadata.isFromCache || oneOff.metadata.hasPendingWrites() || oneOff.size() > 50) return@withTimeoutOrNull unavailable
                val todays = (recurring.documents + oneOff.documents).distinctBy { it.id }.map { doc ->
                    val title = doc.getString("title") ?: return@withTimeoutOrNull unavailable
                    val minute = doc.getLong("minute") ?: return@withTimeoutOrNull unavailable
                    val days = doc.getLong("days") ?: return@withTimeoutOrNull unavailable
                    val onDay = doc.getLong("onDay")
                    if (title.isBlank() || title.length > 100 || minute !in 0..1439 ||
                        (onDay == null && days !in 1..127) || (onDay != null && days != 0L)) return@withTimeoutOrNull unavailable
                    Triple(doc, title, minute.toInt()) to (days to onDay)
                }.filter { (_, schedule) -> routineScheduledToday(schedule.first, schedule.second, day) }
                if (todays.size > 20) return@withTimeoutOrNull unavailable
                val pending = mutableListOf<Pair<RoutineCheckInCandidate, java.time.Instant>>()
                val items = todays.map { (data, _) ->
                    coroutineContext.ensureActive()
                    val (doc, title, minute) = data
                    val answer = doc.reference.collection("answers").document(day.toString()).get(Source.SERVER).await()
                    if (answer.metadata.isFromCache || answer.metadata.hasPendingWrites()) return@withTimeoutOrNull unavailable
                    val value = if (answer.exists()) answer.getString("answer") else null
                    if (answer.exists() && (value !in setOf("done", "skipped") || answer.getTimestamp("at") == null)) return@withTimeoutOrNull unavailable
                    if (next && value == null) {
                        val o = RoutineOccurrence(uid, room, doc.id, day, minute)
                        val stamp = RoutineReminder.checkInStamp(context, o) ?: return@withTimeoutOrNull unavailable
                        val candidate = RoutineCheckInCandidate(o, stamp, onDemand = true)
                        candidate.verified = FamilyLink(uid, room, guardian, link.getString("label").orEmpty()) to doc.routine()
                        pending += candidate to (RoutineReminder.snoozedUntil(context, o) ?: o.scheduledAt)
                    }
                    RoutineSummaryItem(title, minute, value)
                }
                val finalLink = linkRef.get(Source.SERVER).await()
                if (!eligible() || LocalDate.now(zone) != day || !finalLink.exists() || finalLink.metadata.isFromCache ||
                    finalLink.metadata.hasPendingWrites() || finalLink.getString("room") != room ||
                    finalLink.getString("guardian") != guardian) return@withTimeoutOrNull unavailable
                if (next) {
                    val now = java.time.Instant.now()
                    // Offer the next scheduled item; if all remaining items have passed, start with the latest.
                    val byTime = pending.sortedWith(compareBy({ it.second }, { it.first.occurrence.routineId }))
                    val selected = byTime.firstOrNull { it.second >= now.truncatedTo(java.time.temporal.ChronoUnit.MINUTES) }
                        ?: byTime.lastOrNull()
                    ReadResult(true, "Bugün sırada başka rutinin yok.", selected?.first)
                } else ReadResult(true, routineSummary(items))
            } ?: unavailable
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            unavailable
        }
    }
}
