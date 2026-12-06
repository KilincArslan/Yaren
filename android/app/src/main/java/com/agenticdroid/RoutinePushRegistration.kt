package com.agenticdroid

import android.content.Context
import android.content.SharedPreferences
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Source
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.TimeUnit

class RoutinePushRegistrationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        if (RoutinePushRegistration.synchronize(applicationContext, inputData.getBoolean("refreshToken", false))) {
            Result.success()
        } else {
            Result.retry()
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

internal object RoutinePushRegistration {
    private const val REFRESH_MS = 12 * 60 * 60 * 1000L
    private val change = Mutex()
    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    @Volatile private var signingOutOwner: String? = null

    fun request(context: Context, refreshToken: Boolean = false) {
        val work = OneTimeWorkRequestBuilder<RoutinePushRegistrationWorker>()
            .setConstraints(online)
            .setInputData(workDataOf("refreshToken" to refreshToken)).build()
        val manager = WorkManager.getInstance(context)
        manager.enqueueUniqueWork(
            "routine-push-registration",
            if (refreshToken) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP,
            work,
        )
        if (identity(context) != null) {
            manager.enqueueUniquePeriodicWork(
                "family-push-registration-refresh", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<RoutinePushRegistrationWorker>(12, TimeUnit.HOURS)
                    .setConstraints(online).build(),
            )
        } else {
            manager.cancelUniqueWork("family-push-registration-refresh")
        }
    }

    fun accepts(context: Context, occurrence: RoutineOccurrence): Boolean {
        if (identity(context) != PushIdentity(occurrence.owner, PushAudience.ROUTINE_OWNER)) return false
        val current = preferences(context).enrollment() ?: return false
        return current.identity == PushIdentity(occurrence.owner, PushAudience.ROUTINE_OWNER) &&
            current.confirmed && PushRoom(occurrence.owner, occurrence.room) in current.rooms
    }

    fun alertGuardian(context: Context, target: FamilyAlertTarget): String? {
        val currentIdentity = identity(context)?.takeIf { it.audience == PushAudience.GUARDIAN } ?: return null
        val current = preferences(context).enrollment() ?: return null
        return currentIdentity.account.takeIf {
            current.identity == currentIdentity && current.confirmed && PushRoom(target.owner, target.room) in current.rooms
        }
    }

    fun checkFromPeriodicRefresh(context: Context, link: FamilyLink?) {
        val currentIdentity = identity(context)
        if (currentIdentity?.audience == PushAudience.GUARDIAN) return
        val current = preferences(context).enrollment()
        if (current == null && (link == null || currentIdentity?.account != link.owner)) return
        if (current == null || !current.isFresh() || link == null || currentIdentity?.account != link.owner ||
            current.identity != currentIdentity || PushRoom(link.owner, link.room) !in current.rooms
        ) request(context)
    }

    fun beginSignOut(context: Context, owner: String?) {
        signingOutOwner = owner
        val prefs = preferences(context)
        if (prefs.enrollment()?.identity?.account == owner) prefs.edit().putLong("confirmedAt", 0L).apply()
    }

    suspend fun revokeBeforeSignOut(context: Context, owner: String?) {
        if (owner == null) return
        withTimeoutOrNull(2_000) {
            withContext(Dispatchers.IO) {
                change.withLock {
                    val prefs = preferences(context)
                    val current = prefs.enrollment()?.takeIf { it.identity.account == owner } ?: return@withLock
                    revoke(prefs, current)
                }
            }
        }
    }

    fun endSignOut(context: Context) {
        signingOutOwner = null
        if (preferences(context).enrollment() != null) request(context)
    }

    suspend fun synchronize(context: Context, refreshToken: Boolean): Boolean = withContext(Dispatchers.IO) {
        change.withLock {
            val prefs = preferences(context)
            var previous = prefs.enrollment()
            val currentIdentity = identity(context)
            if (previous != null && previous.identity != currentIdentity) {
                if (!revoke(prefs, previous)) return@withLock false
                previous = null
            }
            if (currentIdentity == null) return@withLock true

            val db = FirebaseFirestore.getInstance()
            val rooms = activeRooms(db, currentIdentity)
            if (rooms.isEmpty()) return@withLock previous == null || revoke(prefs, previous)
            if (previous != null && previous.rooms != rooms && currentIdentity.audience == PushAudience.ROUTINE_OWNER) {
                if (!revoke(prefs, previous)) return@withLock false
                previous = null
            }
            if (identity(context) != currentIdentity) return@withLock false
            if (!refreshToken && previous?.isFresh() == true && previous.rooms == rooms) return@withLock true

            val installation = prefs.getString("installation", null) ?: UUID.randomUUID().toString()
            val pending = Enrollment(currentIdentity, rooms, installation, 0L)
            if (!prefs.save(pending)) return@withLock false
            val token = FirebaseMessaging.getInstance().token.await()
            if (token.isBlank() || token.length > 2048 || identity(context) != currentIdentity) return@withLock false
            for (room in rooms) {
                if (!record(context, db, pending, room, token)) return@withLock false
            }
            if (identity(context) != currentIdentity) return@withLock false
            prefs.save(pending.copy(confirmedAt = System.currentTimeMillis()))
        }
    }

    private suspend fun activeRooms(db: FirebaseFirestore, identity: PushIdentity): Set<PushRoom> {
        val links = db.collection("familyLinks")
        val documents = when (identity.audience) {
            PushAudience.ROUTINE_OWNER -> listOf(links.document(identity.account).get(Source.SERVER).await())
            PushAudience.GUARDIAN -> links.whereEqualTo("guardian", identity.account).get(Source.SERVER).await().documents
        }
        return documents.mapNotNull { it.familyLink() }
            .filter(identity::belongsTo)
            .map { PushRoom(it.owner, it.room) }.toSet()
    }

    private suspend fun record(
        context: Context,
        db: FirebaseFirestore,
        pending: Enrollment,
        room: PushRoom,
        token: String,
    ): Boolean = db.runTransaction { tx ->
        val current = tx.get(db.collection("familyLinks").document(room.owner)).familyLink()
        if (current == null || current.room != room.room || !pending.identity.belongsTo(current) ||
            identity(context) != pending.identity
        ) return@runTransaction false

        val fields = mutableMapOf<String, Any>("token" to token, "updatedAt" to FieldValue.serverTimestamp())
        if (pending.identity.audience == PushAudience.GUARDIAN) fields["guardian"] = pending.identity.account
        tx.set(deviceDocument(db, pending, room), fields)
        true
    }.await()

    private suspend fun revoke(prefs: SharedPreferences, current: Enrollment): Boolean {
        if (!prefs.save(current.copy(confirmedAt = 0L))) return false
        val db = FirebaseFirestore.getInstance()
        val auth = FirebaseAuth.getInstance()
        val serverRemoved = auth.currentUser?.uid != current.identity.account || completeWithin(5_000) {
            for (room in current.rooms) {
                try {
                    deviceDocument(db, current, room).delete().await()
                } catch (e: FirebaseFirestoreException) {
                    // An unlinked guardian cannot delete from the earlier room. The dispatcher no longer uses it.
                    if (current.identity.audience != PushAudience.GUARDIAN ||
                        e.code != FirebaseFirestoreException.Code.PERMISSION_DENIED
                    ) throw e
                }
            }
        }
        // One Firebase Messaging address per installation is shared by the two role-specific paths.
        val tokenRemoved = completeWithin(5_000) { FirebaseMessaging.getInstance().deleteToken().await() }
        return serverRemoved && tokenRemoved && prefs.edit()
            .remove("owner").remove("room").remove("rooms").remove("audience").remove("confirmedAt").commit()
    }

    private suspend fun completeWithin(timeoutMs: Long, action: suspend () -> Unit): Boolean = try {
        withTimeoutOrNull(timeoutMs) { action(); true } == true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    private fun identity(context: Context): PushIdentity? {
        val account = FirebaseAuth.getInstance().currentUser?.uid?.takeIf { it != signingOutOwner } ?: return null
        val audience = when (familyDeviceMode(context, account)) {
            FamilyMode.SENIOR, FamilyMode.CHILD -> PushAudience.ROUTINE_OWNER
            FamilyMode.FAMILY -> PushAudience.GUARDIAN
            else -> return null
        }
        val channel = if (audience == PushAudience.GUARDIAN) FAMILY_ALERT_CHANNEL else ROUTINE_CHANNEL
        return PushIdentity(account, audience).takeIf {
            routineNotificationStatus(context, channel) == RoutineNotificationStatus.ENABLED
        }
    }

    private fun preferences(context: Context) = context.getSharedPreferences("routine-push-device", Context.MODE_PRIVATE)

    private fun SharedPreferences.enrollment(): Enrollment? {
        val account = getString("owner", null) ?: return null
        val installation = getString("installation", null) ?: return null
        val audience = PushAudience.entries.find { it.name == getString("audience", null) } ?: PushAudience.ROUTINE_OWNER
        val rooms = getStringSet("rooms", null)?.mapNotNull {
            val owner = it.substringBefore('/')
            val room = it.substringAfter('/', "")
            if (owner.isNotBlank() && room.isNotBlank()) PushRoom(owner, room) else null
        }?.toSet() ?: getString("room", null)?.let { setOf(PushRoom(account, it)) }.orEmpty()
        return Enrollment(PushIdentity(account, audience), rooms, installation, getLong("confirmedAt", 0L))
    }

    private fun SharedPreferences.save(enrollment: Enrollment) = edit()
        .putString("owner", enrollment.identity.account)
        .putString("audience", enrollment.identity.audience.name)
        .putStringSet("rooms", enrollment.rooms.map { it.owner + "/" + it.room }.toSet())
        .putString("installation", enrollment.installation).putLong("confirmedAt", enrollment.confirmedAt)
        .remove("room").commit()

    private fun deviceDocument(db: FirebaseFirestore, enrollment: Enrollment, room: PushRoom) =
        when (enrollment.identity.audience) {
            PushAudience.ROUTINE_OWNER -> db.collection("users").document(enrollment.identity.account)
                .collection("routineDevices").document(enrollment.installation)
            PushAudience.GUARDIAN -> db.collection("familyLinks").document(room.owner).collection("sessions")
                .document(room.room).collection("alertDevices").document(enrollment.installation)
        }

    private enum class PushAudience { ROUTINE_OWNER, GUARDIAN }
    private data class PushIdentity(val account: String, val audience: PushAudience) {
        fun belongsTo(link: FamilyLink) = when (audience) {
            PushAudience.ROUTINE_OWNER -> link.owner == account
            PushAudience.GUARDIAN -> link.guardian == account
        }
    }
    private data class PushRoom(val owner: String, val room: String)
    private data class Enrollment(
        val identity: PushIdentity, val rooms: Set<PushRoom>, val installation: String, val confirmedAt: Long,
    ) {
        val confirmed get() = confirmedAt > 0L
        fun isFresh() = confirmed && System.currentTimeMillis() - confirmedAt in 0L..REFRESH_MS
    }
}
