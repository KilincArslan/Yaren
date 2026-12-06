package com.agenticdroid

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Bundle
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.TimeUnit

private val reminderLock = Any()
private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
private const val ROUTINE_DELIVERY_EXTRA = "com.agenticdroid.ROUTINE_DELIVERY"
private const val POSTED_CHECK_INS = "posted-check-ins"
@Volatile private var checkInPlan: List<RoutineOccurrence> = emptyList()

class RoutineReminder(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val owner = inputData.getString("owner") ?: return Result.failure()
        if (!isRoutineOwner(applicationContext, owner)) return Result.success()
        return try {
            val routineId = inputData.getString("routine")
            if (routineId == null) {
                refreshFromServer(owner)
                Result.success()
            } else {
                val occurrence = RoutineOccurrence.create(
                    owner, inputData.getString("room"), routineId, inputData.getString("date"),
                    inputData.getInt("minute", -1),
                ) ?: return Result.failure()
                val snoozedUntil = inputData.getLong("snoozedUntil", 0L).takeIf { it > 0 }?.let(Instant::ofEpochMilli)
                handleOccurrence(occurrence, snoozedUntil, inputData.getBoolean("remotePush", false))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: FirebaseFirestoreException) {
            when (e.code) {
                FirebaseFirestoreException.Code.PERMISSION_DENIED, FirebaseFirestoreException.Code.UNAUTHENTICATED ->
                    Result.success()
                else -> Result.retry()
            }
        } catch (_: Exception) {
            Result.retry()
        }
    }

    private suspend fun refreshFromServer(owner: String) {
        val ctx = applicationContext
        val link = linkDocument(owner).get(Source.SERVER).await().familyLink()
        RoutinePushRegistration.checkFromPeriodicRefresh(ctx, link)
        if (link == null) {
            if (isRoutineOwner(ctx, owner)) synchronized(reminderLock) {
                checkInPlan = emptyList()
                ReminderStore(ctx).retainPostedHints(Instant.now()) { it.owner != owner }
            }
            return
        }
        val rows = link.routines().get(Source.SERVER).await().documents.map { it.routine() }
        val now = Instant.now()
        val store = ReminderStore(ctx)
        synchronized(reminderLock) { store.clearBefore(now.atZone(routineZone).toLocalDate().minusDays(1)) }
        replaceCheckInPlan(ctx, link, rows, now)
        plan(ctx, link, rows, now)
    }

    private suspend fun handleOccurrence(occurrence: RoutineOccurrence, snoozedUntil: Instant?, remotePush: Boolean): Result {
        val ctx = applicationContext
        if (remotePush && !RoutinePushRegistration.accepts(ctx, occurrence)) return Result.success()
        val verified = verifyOccurrence(occurrence)
        if (verified == null || !isRoutineOwner(ctx, occurrence.owner)) {
            forgetPostedCheckIn(ctx, occurrence)
            dismissNotification(ctx, occurrence)
            return Result.success()
        }
        val now = Instant.now()
        val currentDate = now.atZone(routineZone).toLocalDate()
        val reminderAt = snoozedUntil ?: if (remotePush) occurrence.scheduledAt else localReminderAt(ctx, occurrence)
        if (verified.answered) {
            cancelAnswered(ctx, occurrence)
        } else if (occurrence.matches(verified.routine, currentDate)) {
            val store = ReminderStore(ctx)
            synchronized(reminderLock) {
                if (store.stateFor(occurrence).acceptsRequest(snoozedUntil) && isRoutineOwner(ctx, occurrence.owner) &&
                    (!remotePush || RoutinePushRegistration.accepts(ctx, occurrence))
                ) {
                    if (now < reminderAt) return Result.retry()
                    if (occurrence.mayDeliver(now, snoozedUntil ?: occurrence.scheduledAt) &&
                        postNotification(ctx, occurrence, remotePush)
                    ) {
                        store.recordPosted(occurrence, Instant.now())
                        if (checkInPlan.any { it.owner != occurrence.owner || it.room != occurrence.room }) {
                            checkInPlan = emptyList()
                        }
                    }
                }
            }
        } else {
            forgetPostedCheckIn(ctx, occurrence)
            dismissNotification(ctx, occurrence)
        }
        plan(ctx, verified.link, listOf(verified.routine), now)
        return Result.success()
    }

    companion object {
        internal fun enqueuePush(ctx: Context, occurrence: RoutineOccurrence, highPriority: Boolean) {
            val builder = OneTimeWorkRequestBuilder<RoutineReminder>().setConstraints(online)
                .setInputData(workDataOf(
                    "owner" to occurrence.owner, "room" to occurrence.room, "routine" to occurrence.routineId,
                    "date" to occurrence.date.toString(), "minute" to occurrence.minute, "remotePush" to true,
                ))
            if (highPriority) builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                "routine-fcm-" + occurrence.notificationKey, ExistingWorkPolicy.KEEP, builder.build(),
            )
        }

        internal fun snoozedUntil(ctx: Context, occurrence: RoutineOccurrence): Instant? = synchronized(reminderLock) {
            (ReminderStore(ctx).stateFor(occurrence) as? RoutineReminderState.Snoozed)?.until
        }

        internal fun checkInStamp(ctx: Context, occurrence: RoutineOccurrence): String? = synchronized(reminderLock) {
            if (!isRoutineOwner(ctx, occurrence.owner)) return@synchronized null
            val entry = ReminderStore(ctx).read(occurrence) ?: return@synchronized "pending"
            if (entry.minute != occurrence.minute) return@synchronized null
            when (val state = entry.state) {
                RoutineReminderState.Answered -> null
                RoutineReminderState.Pending -> "pending"
                RoutineReminderState.Delivered -> "delivered"
                is RoutineReminderState.Snoozed -> "snoozed:" + state.until.toEpochMilli()
            }
        }

        internal fun checkInCandidates(ctx: Context, now: Instant = Instant.now()): List<RoutineOccurrence> =
            synchronized(reminderLock) {
                val store = ReminderStore(ctx)
                orderedCheckInOccurrences(store.postedHints(now), checkInPlan).filter { occurrence ->
                    if (!isRoutineOwner(ctx, occurrence.owner)) return@filter false
                    val entry = store.read(occurrence)
                    if (entry != null && entry.minute != occurrence.minute) return@filter false
                    when (val state = entry?.state) {
                        RoutineReminderState.Answered -> false
                        is RoutineReminderState.Snoozed -> occurrence.mayDeliver(now, state.until)
                        else -> occurrence.mayDeliver(now)
                    }
                }
            }

        internal fun observe(ctx: Context, link: FamilyLink): ListenerRegistration {
            refresh(ctx, link.owner)
            return link.routines().addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                if (error == null && snapshot != null && !snapshot.metadata.isFromCache &&
                    !snapshot.metadata.hasPendingWrites()
                ) {
                    val routines = snapshot.documents.map { it.routine() }
                    val now = Instant.now()
                    replaceCheckInPlan(ctx, link, routines, now)
                    plan(ctx, link, routines, now)
                }
            }
        }

        private fun refresh(ctx: Context, owner: String) {
            val work = PeriodicWorkRequestBuilder<RoutineReminder>(15, TimeUnit.MINUTES)
                .setConstraints(online)
                .setInputData(workDataOf("owner" to owner)).build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
                "routine-refresh-" + owner, ExistingPeriodicWorkPolicy.UPDATE, work,
            )
        }

        internal fun plan(ctx: Context, link: FamilyLink, routines: List<FamilyRoutine>, now: Instant = Instant.now()) {
            if (!isRoutineOwner(ctx, link.owner)) return
            val store = ReminderStore(ctx)
            for (routine in routines) {
                for (occurrence in routine.plannedOccurrences(link, now)) {
                    when (val state = store.stateFor(occurrence)) {
                        RoutineReminderState.Pending -> {
                            if (occurrence.scheduledAt > now || occurrence.mayDeliver(now)) {
                                enqueue(ctx, occurrence, now, snoozedUntil = null)
                            }
                        }
                        is RoutineReminderState.Snoozed -> {
                            if (state.until > now || occurrence.mayDeliver(now, state.until)) {
                                enqueue(ctx, occurrence, now, state.until)
                            }
                        }
                        RoutineReminderState.Answered, RoutineReminderState.Delivered -> Unit
                    }
                }
            }
        }

        internal suspend fun cancelAnswered(ctx: Context, occurrence: RoutineOccurrence): Unit = withContext(Dispatchers.IO) {
            synchronized(reminderLock) {
                val store = ReminderStore(ctx)
                val previous = store.read(occurrence)
                store.write(occurrence, RoutineReminderState.Answered)
                dismissNotification(ctx, occurrence)
                if (previous != null && previous.minute != occurrence.minute) {
                    dismissNotification(ctx, occurrence.copy(minute = previous.minute))
                }
            }
        }

        internal suspend fun snooze(ctx: Context, occurrence: RoutineOccurrence, expected: FamilyRoutine? = null,
            expectedStamp: String? = null): RoutineSnoozeResult = withContext(Dispatchers.IO) {
            if (!isRoutineOwner(ctx, occurrence.owner)) return@withContext RoutineSnoozeResult.UNAVAILABLE
            if (!notificationsAllowed(ctx)) return@withContext RoutineSnoozeResult.NOTIFICATIONS_DISABLED

            val verified = try {
                verifyOccurrence(occurrence)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withContext RoutineSnoozeResult.FAILED
            }
            val now = Instant.now()
            val until = occurrence.snoozeUntil(now, allowEarly = expected != null)?.let { Instant.ofEpochMilli(it.toEpochMilli()) }
            if (verified == null || verified.answered || !occurrence.matches(verified.routine, now.atZone(routineZone).toLocalDate())) {
                return@withContext RoutineSnoozeResult.UNAVAILABLE
            }
            if (expected != null && verified.routine != expected) return@withContext RoutineSnoozeResult.UNAVAILABLE
            if (until == null) return@withContext RoutineSnoozeResult.DAY_END

            val store = ReminderStore(ctx)
            val requested = RoutineReminderState.Snoozed(until)
            val (previous, scheduled) = synchronized(reminderLock) {
                if (!isRoutineOwner(ctx, occurrence.owner)) return@withContext RoutineSnoozeResult.UNAVAILABLE
                if (expectedStamp != null && checkInStamp(ctx, occurrence) != expectedStamp) return@withContext RoutineSnoozeResult.UNAVAILABLE
                val stored = store.read(occurrence)
                if (stored != null && (stored.state == RoutineReminderState.Answered || stored.minute != occurrence.minute)) {
                    return@withContext RoutineSnoozeResult.UNAVAILABLE
                }
                val ongoing = stored?.state as? RoutineReminderState.Snoozed
                val next = if (ongoing != null && expectedStamp != null) {
                    val extended = maxOf(ongoing.until, now).plusSeconds(600)
                    if (extended.atZone(routineZone).toLocalDate() != occurrence.date) return@withContext RoutineSnoozeResult.DAY_END
                    RoutineReminderState.Snoozed(extended)
                } else ongoing ?: requested
                if (ongoing != next && !store.write(occurrence, next)) {
                    return@withContext RoutineSnoozeResult.FAILED
                }
                stored to next
            }

            try {
                enqueue(ctx, occurrence, now, scheduled.until).await()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                synchronized(reminderLock) {
                    if (previous?.state != scheduled && store.stateFor(occurrence) == scheduled) {
                        store.restore(occurrence, previous)
                    }
                }
                return@withContext RoutineSnoozeResult.FAILED
            }
            dismissNotification(ctx, occurrence)
            if (shareRoutineSnooze(ctx, occurrence, verified.routine, scheduled.until)) RoutineSnoozeResult.SCHEDULED
            else RoutineSnoozeResult.LOCAL_ONLY
        }

        private fun enqueue(ctx: Context, occurrence: RoutineOccurrence, now: Instant, snoozedUntil: Instant?) =
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                if (snoozedUntil == null) {
                    "routine-${occurrence.room}-${occurrence.routineId}-${occurrence.date}-${occurrence.minute}"
                } else {
                    "routine-snooze-${occurrence.notificationKey}-${snoozedUntil.toEpochMilli()}"
                },
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<RoutineReminder>()
                    .setConstraints(online)
                    .setInitialDelay(
                        Duration.between(now, snoozedUntil ?: localReminderAt(ctx, occurrence)).toMillis().coerceAtLeast(0),
                        TimeUnit.MILLISECONDS,
                    )
                    .setInputData(workDataOf(
                        "owner" to occurrence.owner, "room" to occurrence.room, "routine" to occurrence.routineId,
                        "date" to occurrence.date.toString(), "minute" to occurrence.minute,
                        "snoozedUntil" to (snoozedUntil?.toEpochMilli() ?: 0L),
                    ))
                    .build(),
            )
    }
}

private fun replaceCheckInPlan(ctx: Context, link: FamilyLink, routines: List<FamilyRoutine>, now: Instant) {
    if (!isRoutineOwner(ctx, link.owner)) return
    val planned = routines.flatMap { it.plannedOccurrences(link, now) }
    val known = planned.toSet()
    synchronized(reminderLock) {
        checkInPlan = planned
        ReminderStore(ctx).retainPostedHints(now) { it.belongsTo(link) && it in known }
    }
}

private fun forgetPostedCheckIn(ctx: Context, occurrence: RoutineOccurrence) {
    synchronized(reminderLock) {
        ReminderStore(ctx).retainPostedHints(Instant.now()) { it != occurrence }
    }
}

private fun localReminderAt(ctx: Context, occurrence: RoutineOccurrence): Instant =
    occurrence.localReminderAt(BuildConfig.ROUTINE_FCM_PRIMARY && RoutinePushRegistration.accepts(ctx, occurrence))

internal enum class RoutineSnoozeResult { SCHEDULED, LOCAL_ONLY, DAY_END, UNAVAILABLE, NOTIFICATIONS_DISABLED, FAILED }

private data class VerifiedOccurrence(val link: FamilyLink, val routine: FamilyRoutine, val answered: Boolean)

private fun linkDocument(owner: String) = FirebaseFirestore.getInstance().collection("familyLinks").document(owner)

private suspend fun verifyOccurrence(occurrence: RoutineOccurrence): VerifiedOccurrence? {
    val linkRef = linkDocument(occurrence.owner)
    return linkRef.firestore.runTransaction { transaction ->
        val link = transaction.get(linkRef).familyLink()?.takeIf(occurrence::belongsTo) ?: return@runTransaction null
        val ref = link.routines().document(occurrence.routineId)
        val snapshot = transaction.get(ref)
        if (!snapshot.exists()) return@runTransaction null
        val routine = snapshot.routine()
        val answered = transaction.get(ref.collection("answers").document(occurrence.date.toString())).exists()
        VerifiedOccurrence(link, routine, answered)
    }.await()
}

private fun isRoutineOwner(ctx: Context, owner: String) =
    FirebaseAuth.getInstance().currentUser?.uid == owner && familyDeviceMode(ctx, owner)?.needsPair == true

private fun notificationsAllowed(ctx: Context): Boolean =
    routineNotificationStatus(ctx) == RoutineNotificationStatus.ENABLED

@SuppressLint("MissingPermission") // notificationsAllowed checks POST_NOTIFICATIONS immediately before posting.
private fun postNotification(ctx: Context, occurrence: RoutineOccurrence, remotePush: Boolean): Boolean {
    if (!notificationsAllowed(ctx)) return false
    val manager = ctx.getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(NotificationChannel(ROUTINE_CHANNEL, "Aile rutinleri", NotificationManager.IMPORTANCE_HIGH))
    val open = PendingIntent.getActivity(ctx, 0, RoutineReminderActivity.intent(ctx, occurrence), PendingIntent.FLAG_IMMUTABLE)
    val publicVersion = Notification.Builder(ctx, ROUTINE_CHANNEL).setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
        .setContentTitle("Yaren").setContentText("Yeni bildirim").build()
    val notification = Notification.Builder(ctx, ROUTINE_CHANNEL).setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
        .setContentTitle("Yaren").setContentText("Rutininizin zamanı geldi. Yanıtlamak için açın.")
        .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(publicVersion)
        .addExtras(Bundle().apply { putString(ROUTINE_DELIVERY_EXTRA, if (remotePush) "fcm" else "local") })
        .setOnlyAlertOnce(true).setAutoCancel(true).setContentIntent(open).build()
    manager.notify(occurrence.notificationKey, 0, notification)
    return true
}

private fun dismissNotification(ctx: Context, occurrence: RoutineOccurrence) {
    ctx.getSystemService(NotificationManager::class.java).cancel(occurrence.notificationKey, 0)
}

private class ReminderStore(ctx: Context) {
    private val preferences = ctx.getSharedPreferences("routine-reminder-delivery", Context.MODE_PRIVATE)

    data class Entry(val minute: Int, val state: RoutineReminderState)

    fun stateFor(occurrence: RoutineOccurrence): RoutineReminderState {
        val entry = read(occurrence) ?: return RoutineReminderState.Pending
        return if (entry.state is RoutineReminderState.Snoozed && entry.minute != occurrence.minute) {
            RoutineReminderState.Delivered
        } else {
            entry.state
        }
    }

    fun read(occurrence: RoutineOccurrence): Entry? {
        val value = preferences.getString(key(occurrence), null) ?: return null
        val minute = value.substringBefore(':').toIntOrNull() ?: return null
        val code = value.substringAfter(':').toLongOrNull() ?: return null
        val state = when {
            code == -1L -> RoutineReminderState.Answered
            code == 0L -> RoutineReminderState.Delivered
            code > 0L -> RoutineReminderState.Snoozed(Instant.ofEpochMilli(code))
            else -> return null
        }
        return Entry(minute, state)
    }

    fun write(occurrence: RoutineOccurrence, state: RoutineReminderState): Boolean =
        restore(occurrence, Entry(occurrence.minute, state))

    fun postedHints(now: Instant): List<PostedRoutineHint> = readPostedHints().recentPostedHints(now)

    fun recordPosted(occurrence: RoutineOccurrence, postedAt: Instant) {
        val newHint = PostedRoutineHint(occurrence, postedAt)
        val sameScope = postedHints(postedAt).filter {
            it.occurrence.owner == occurrence.owner && it.occurrence.room == occurrence.room
        }
        val retained = (listOf(newHint) + sameScope).recentPostedHints(postedAt)
        preferences.edit().putString(key(occurrence), "${occurrence.minute}:0")
            .putStringSet(POSTED_CHECK_INS, retained.map { it.encode() }.toSet()).commit()
    }

    fun retainPostedHints(now: Instant, retain: (RoutineOccurrence) -> Boolean) {
        val retained = postedHints(now).filter { retain(it.occurrence) }.map { it.encode() }.toSet()
        if (preferences.getStringSet(POSTED_CHECK_INS, emptySet()) != retained) {
            preferences.edit().putStringSet(POSTED_CHECK_INS, retained).apply()
        }
    }

    private fun readPostedHints() =
        preferences.getStringSet(POSTED_CHECK_INS, emptySet()).orEmpty().mapNotNull { PostedRoutineHint.decode(it) }

    fun restore(occurrence: RoutineOccurrence, entry: Entry?): Boolean {
        val key = key(occurrence)
        val edit = preferences.edit()
        val code = when (val state = entry?.state) {
            RoutineReminderState.Answered -> -1L
            RoutineReminderState.Delivered -> 0L
            is RoutineReminderState.Snoozed -> state.until.toEpochMilli()
            RoutineReminderState.Pending, null -> null
        }
        if (entry == null || code == null) edit.remove(key) else edit.putString(key, "${entry.minute}:$code")
        if (entry?.state == RoutineReminderState.Answered) {
            val retained = postedHints(Instant.now()).filterNot {
                it.occurrence.reminderDayKey == occurrence.reminderDayKey
            }
            edit.putStringSet(POSTED_CHECK_INS, retained.map { it.encode() }.toSet())
        }
        return edit.commit()
    }

    fun clearBefore(date: LocalDate) {
        val entries = preferences.all.keys.filter { it != POSTED_CHECK_INS && it.substringBefore(':') < date.toString() }
        if (entries.isNotEmpty()) preferences.edit().apply { entries.forEach { remove(it) } }.apply()
    }

    private fun key(occurrence: RoutineOccurrence) = "${occurrence.date}:${occurrence.reminderDayKey}"
}
