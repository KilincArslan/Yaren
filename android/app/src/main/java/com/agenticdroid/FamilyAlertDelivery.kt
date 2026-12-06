package com.agenticdroid

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import java.time.Duration
import java.time.Instant
import java.util.UUID

internal data class FamilyAlertTarget(val owner: String, val room: String, val event: String) {
    fun notificationKey(guardian: String) =
        "family-alert-" + UUID.nameUUIDFromBytes("$guardian/$owner/$room/$event".toByteArray())

    companion object {
        fun fromIds(owner: String?, room: String?, event: String?): FamilyAlertTarget? {
            if (owner == null || room == null || event == null || !owner.matches(Regex("[a-zA-Z0-9_-]{1,128}")) ||
                !room.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) ||
                !event.matches(Regex("[a-zA-Z0-9_-]{1,80}"))
            ) return null
            return FamilyAlertTarget(owner, room, event)
        }

        fun fromPush(data: Map<String, String>): FamilyAlertTarget? =
            if (data["kind"] == "family_alert") fromIds(data["owner"], data["room"], data["event"]) else null
    }
}

class FamilyAlertWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val guardian = inputData.getString("guardian") ?: return Result.failure()
        val target = inputData.familyAlertTarget() ?: return Result.failure()
        val receivedAt = Instant.ofEpochMilli(inputData.getLong("receivedAt", 0L))
        if (Instant.now() > receivedAt.plus(ALERT_VALIDITY)) return Result.success()
        val ctx = applicationContext
        if (RoutinePushRegistration.alertGuardian(ctx, target) != guardian) return Result.success()
        return try {
            val linkRef = FirebaseFirestore.getInstance().collection("familyLinks").document(target.owner)
            val createdAt = linkRef.firestore.runTransaction { tx ->
                val link = tx.get(linkRef).familyLink() ?: return@runTransaction null
                if (link.room != target.room || link.guardian != guardian) return@runTransaction null
                val event = tx.get(link.alerts().document(target.event))
                if (!event.exists()) return@runTransaction null
                val kind = event.familyAlertKind() ?: return@runTransaction null
                if (kind.requiresRiskPermission && tx.get(link.riskSharingDocument()).getBoolean("enabled") != true) {
                    return@runTransaction null
                }
                event.getTimestamp("at")
            }.await()
            if (createdAt != null) {
                val sentAt = Instant.ofEpochSecond(createdAt.seconds, createdAt.nanoseconds.toLong())
                if (Instant.now() <= sentAt.plus(ALERT_VALIDITY)) {
                    postFamilyAlert(ctx, target, guardian)
                }
            }
            Result.success()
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

    companion object {
        internal fun enqueue(context: Context, target: FamilyAlertTarget, guardian: String, highPriority: Boolean) {
            val request = OneTimeWorkRequestBuilder<FamilyAlertWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(
                    "owner" to target.owner, "room" to target.room, "event" to target.event, "guardian" to guardian,
                    "receivedAt" to Instant.now().toEpochMilli(),
                ))
            if (highPriority) request.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            WorkManager.getInstance(context).enqueueUniqueWork(
                target.notificationKey(guardian), ExistingWorkPolicy.KEEP, request.build(),
            )
        }
    }
}

private val ALERT_VALIDITY = Duration.ofMinutes(15)
private val alertDeliveryLock = Any()

private fun Data.familyAlertTarget() =
    FamilyAlertTarget.fromIds(getString("owner"), getString("room"), getString("event"))

internal fun ensureFamilyAlertChannel(context: Context) {
    context.getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(
        FAMILY_ALERT_CHANNEL, "Aile uyarıları", NotificationManager.IMPORTANCE_HIGH,
    ))
}

@SuppressLint("MissingPermission") // alertGuardian validates Android app and channel permission at delivery.
private fun postFamilyAlert(context: Context, target: FamilyAlertTarget, guardian: String) {
    synchronized(alertDeliveryLock) {
        if (RoutinePushRegistration.alertGuardian(context, target) != guardian) return
        val key = target.notificationKey(guardian)
        val seen = context.getSharedPreferences("family-alert-delivery", Context.MODE_PRIVATE)
        if (seen.contains(key)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        ensureFamilyAlertChannel(context)
        val open = PendingIntent.getActivity(context, 0, FamilyAlertActivity.intent(context, target, guardian), PendingIntent.FLAG_IMMUTABLE)
        val publicVersion = Notification.Builder(context, FAMILY_ALERT_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Yaren").setContentText("Yeni bildirim").build()
        val notification = Notification.Builder(context, FAMILY_ALERT_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Yaren").setContentText("Yeni aile uyarısını Yaren’de görebilirsin.")
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(publicVersion)
            .setOnlyAlertOnce(true).setAutoCancel(true).setContentIntent(open).build()
        manager.notify(key, 0, notification)

        val now = Instant.now()
        val cutoff = now.minus(Duration.ofDays(1)).toEpochMilli()
        seen.edit().apply {
            seen.all.forEach { (id, value) -> if (value is Long && value < cutoff) remove(id) }
            putLong(key, now.toEpochMilli())
        }.apply()
    }
}
