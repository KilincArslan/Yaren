package com.agenticdroid

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.DateTimeException
import java.util.UUID

private val reminderSnooze = Duration.ofMinutes(10)
private val reminderGrace = Duration.ofHours(1)
private val postedCheckInLifetime = Duration.ofMinutes(30)
private const val MAX_POSTED_CHECK_INS = 8

internal data class RoutineOccurrence(
    val owner: String,
    val room: String,
    val routineId: String,
    val date: LocalDate,
    val minute: Int,
) {
    val notificationKey: String
        get() = UUID.nameUUIDFromBytes("$owner/$room/$routineId/$date/$minute".toByteArray()).toString()
    val reminderDayKey: String
        get() = UUID.nameUUIDFromBytes("$owner/$room/$routineId/$date".toByteArray()).toString()
    val scheduledAt: Instant
        get() = date.atStartOfDay(routineZone).plusMinutes(minute.toLong()).toInstant()

    fun belongsTo(link: FamilyLink) = owner == link.owner && room == link.room

    fun matches(routine: FamilyRoutine, today: LocalDate) =
        date == today && routineId == routine.id && minute == routine.minute && routine.scheduled(today)

    fun localReminderAt(preferPush: Boolean): Instant {
        val due = scheduledAt
        if (!preferPush) return due
        val fallback = due.plusSeconds(120L)
        return if (fallback.atZone(routineZone).toLocalDate() == date) fallback else due
    }

    fun mayDeliver(now: Instant, reminderAt: Instant = scheduledAt): Boolean =
        now.atZone(routineZone).toLocalDate() == date && now >= reminderAt && now <= reminderAt.plus(reminderGrace)

    fun snoozeUntil(now: Instant, allowEarly: Boolean = false): Instant? {
        val until = maxOf(now, scheduledAt).plus(reminderSnooze)
        return until.takeIf {
            (allowEarly || now >= scheduledAt) && now.atZone(routineZone).toLocalDate() == date &&
                until.atZone(routineZone).toLocalDate() == date
        }
    }

    companion object {
        fun create(owner: String?, room: String?, routineId: String?, date: String?, minute: Int): RoutineOccurrence? {
            if (owner.isNullOrBlank() || room.isNullOrBlank() || routineId.isNullOrBlank() ||
                '/' in owner || '/' in room || '/' in routineId || date == null || minute !in 0..1439
            ) return null
            val parsed = try {
                LocalDate.parse(date)
            } catch (_: java.time.format.DateTimeParseException) {
                return null
            }
            return RoutineOccurrence(owner, room, routineId, parsed, minute)
        }
    }
}

/** Include a possible due occurrence and the first future occurrence of this routine. */
internal fun FamilyRoutine.plannedOccurrences(link: FamilyLink, now: Instant): List<RoutineOccurrence> {
    if (minute !in 0..1439) return emptyList()
    val today = now.atZone(routineZone).toLocalDate()
    if (onDay != null) {
        val date = try {
            LocalDate.ofEpochDay(onDay)
        } catch (_: DateTimeException) {
            return emptyList()
        }
        return if (date >= today && scheduled(date)) listOf(RoutineOccurrence(link.owner, link.room, id, date, minute))
            else emptyList()
    }
    val candidates = mutableListOf<RoutineOccurrence>()
    for (offset in 0L..7L) {
        val date = today.plusDays(offset)
        if (!scheduled(date)) continue
        val occurrence = RoutineOccurrence(link.owner, link.room, id, date, minute)
        candidates += occurrence
        if (occurrence.scheduledAt > now) break
    }
    return candidates
}

internal sealed interface RoutineReminderState {
    data object Pending : RoutineReminderState
    data object Delivered : RoutineReminderState
    data object Answered : RoutineReminderState
    data class Snoozed(val until: Instant) : RoutineReminderState

    fun acceptsRequest(snoozedUntil: Instant?): Boolean = when (this) {
        Pending -> snoozedUntil == null
        is Snoozed -> until == snoozedUntil
        Delivered, Answered -> false
    }
}

/** Only occurrence identifiers and the timestamp of a successful local notification post. */
internal data class PostedRoutineHint(val occurrence: RoutineOccurrence, val postedAt: Instant) {
    fun encode(): String = with(occurrence) { "$owner/$room/$routineId/$date/$minute/${postedAt.toEpochMilli()}" }

    fun isCurrent(now: Instant): Boolean =
        now >= postedAt && now <= postedAt.plus(postedCheckInLifetime) && occurrence.mayDeliver(now)

    companion object {
        fun decode(value: String): PostedRoutineHint? {
            val parts = value.split('/', limit = 6)
            if (parts.size != 6) return null
            val occurrence = RoutineOccurrence.create(
                parts[0], parts[1], parts[2], parts[3], parts[4].toIntOrNull() ?: return null,
            ) ?: return null
            val postedAt = parts[5].toLongOrNull()?.let(Instant::ofEpochMilli) ?: return null
            return PostedRoutineHint(occurrence, postedAt)
        }
    }
}

internal fun Iterable<PostedRoutineHint>.recentPostedHints(now: Instant): List<PostedRoutineHint> =
    filter { it.isCurrent(now) }
        .sortedByDescending { it.postedAt }
        .distinctBy { it.occurrence }
        .take(MAX_POSTED_CHECK_INS)

internal fun orderedCheckInOccurrences(
    posted: List<PostedRoutineHint>,
    planned: List<RoutineOccurrence>,
): List<RoutineOccurrence> =
    (posted.map { it.occurrence } + planned.sortedByDescending { it.scheduledAt }).distinct()
