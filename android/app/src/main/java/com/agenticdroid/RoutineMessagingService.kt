package com.agenticdroid

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

class RoutineMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        RoutinePushRegistration.request(applicationContext, refreshToken = true)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        // The dispatcher sends data-only messages, so Android does not render them on its own.
        if (message.notification != null) return
        val context = applicationContext
        val highPriority = message.priority == RemoteMessage.PRIORITY_HIGH
        val data = message.data
        when (data["kind"]) {
            "routine_due" -> {
                val occurrence = routinePushOccurrence(data) ?: return
                if (RoutinePushRegistration.accepts(context, occurrence)) {
                    RoutineReminder.enqueuePush(context, occurrence, highPriority)
                }
            }
            "family_alert" -> {
                val target = FamilyAlertTarget.fromPush(data) ?: return
                val guardian = RoutinePushRegistration.alertGuardian(context, target) ?: return
                FamilyAlertWorker.enqueue(context, target, guardian, highPriority)
            }
        }
    }
}

internal fun routinePushOccurrence(data: Map<String, String>): RoutineOccurrence? {
    if (data["kind"] != "routine_due") return null
    val owner = data["owner"]?.takeIf { it.length in 1..128 } ?: return null
    val room = data["room"]?.takeIf { it.length == 36 } ?: return null
    val routine = data["routine"]?.takeIf { it.length in 1..1500 } ?: return null
    val date = data["date"]?.takeIf { it.length == 10 } ?: return null
    val minute = data["minute"]?.toIntOrNull() ?: return null
    return RoutineOccurrence.create(owner, room, routine, date, minute)?.takeIf { it.date.toString() == date }
}
