package com.agenticdroid.phone

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import androidx.annotation.MainThread
import org.json.JSONObject

internal object AndroidDailyActions {
    @MainThread
    fun open(context: Context, args: JSONObject, canLaunch: () -> Boolean): JSONObject {
        val fields = args.keys().asSequence().associateWith { key ->
            args.opt(key).takeUnless { it === JSONObject.NULL }
        }
        val action = DailyAction.parse(fields)
            ?: return outcome("invalid_arguments", "Android ekranı için geçerli bilgiler gerekiyor.")
        val intent = action.intent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (BankAppPolicy.isBlockedIntent(context.packageManager, intent)) {
            return outcome(BankAppPolicy.REASON, BankAppPolicy.USER_MESSAGE)
        }
        if (!canLaunch()) return outcome("cancelled", "Görev durduruldu.")

        return try {
            context.startActivity(intent)
            if (action is DailyAction.MapSearch) {
                outcome("launch_requested", "Harita uygulamasına arama isteği gönderildi.")
                    .put("requires_user_action", false)
                    .put("resultVerified", false)
            } else {
                outcome("launch_requested", "Android ekranı istendi. Son adım için kullanıcı işlemi gerekiyor.")
            }
        } catch (_: ActivityNotFoundException) {
            outcome("unavailable", "Bu ekranı açabilecek bir uygulama bulunamadı.")
        } catch (_: SecurityException) {
            outcome("launch_failed", "Android bu ekranın açılmasına izin vermedi.")
        }
    }

    private fun outcome(status: String, message: String): JSONObject = JSONObject()
        .put("ok", status == "launch_requested")
        .put("status", status)
        .put("message", message)
        .put("requires_user_action", status == "launch_requested")

    private fun DailyAction.intent(): Intent = when (this) {
        is DailyAction.MapSearch -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(query)))
        is DailyAction.Dial -> Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))
        DailyAction.Alarm -> Intent(AlarmClock.ACTION_SHOW_ALARMS)
        DailyAction.Timer -> Intent(AlarmClock.ACTION_SHOW_TIMERS)
        is DailyAction.CalendarEvent -> Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI).apply {
            title?.let { putExtra(CalendarContract.Events.TITLE, it) }
            beginEpochMillis?.let { putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, it) }
            endEpochMillis?.let { putExtra(CalendarContract.EXTRA_EVENT_END_TIME, it) }
            allDay?.let { putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, it) }
        }
    }
}

internal data class DailyActionWindow(val observationId: String, val appPackage: String, val windowId: Int) {
    fun transitionTo(current: DailyActionWindow?): DailyActionWindow? = current?.takeIf {
        it.observationId != observationId && (it.appPackage != appPackage || it.windowId != windowId)
    }
}

internal sealed interface DailyAction {
    data class Dial(val number: String) : DailyAction
    data class MapSearch(val query: String) : DailyAction
    data object Alarm : DailyAction
    data object Timer : DailyAction
    data class CalendarEvent(
        val title: String?,
        val beginEpochMillis: Long?,
        val endEpochMillis: Long?,
        val allDay: Boolean?,
    ) : DailyAction

    companion object {
        private val calendarFields = setOf("title", "begin_epoch_ms", "end_epoch_ms", "all_day")

        fun parse(fields: Map<String, Any?>): DailyAction? {
            val supplied = fields.keys - "action"
            return when (fields["action"]) {
                "map_search" -> if (supplied == setOf("query")) mapSearch(fields["query"]) else null
                "dial" -> if (supplied == setOf("phone_number")) dial(fields["phone_number"]) else null
                "alarm" -> Alarm.takeIf { supplied.isEmpty() }
                "timer" -> Timer.takeIf { supplied.isEmpty() }
                "calendar_event" -> if (calendarFields.containsAll(supplied)) calendarEvent(fields) else null
                else -> null
            }
        }

        private fun mapSearch(value: Any?): MapSearch? {
            val query = value as? String ?: return null
            if (query.length > 240 || hasHiddenControls(query, allowMultiline = false)) return null
            val plain = query.trim()
            return plain.takeIf {
                it.isNotEmpty() && !it.contains("://") && !it.startsWith("geo:", ignoreCase = true)
            }?.let(::MapSearch)
        }

        private fun dial(value: Any?): Dial? {
            val number = value as? String ?: return null
            return normalizeDialNumber(number)?.let(::Dial)
        }

        private fun calendarEvent(fields: Map<String, Any?>): CalendarEvent? {
            val title = fields["title"]?.let {
                (it as? String)?.takeIf { value ->
                    value.isNotBlank() && value.length <= 240 && !hasHiddenControls(value, allowMultiline = false)
                } ?: return null
            }
            val begin = fields["begin_epoch_ms"]?.let { asEpochMillis(it) ?: return null }
            val end = fields["end_epoch_ms"]?.let { asEpochMillis(it) ?: return null }
            if (end != null && (begin == null || end <= begin)) return null
            val allDay = fields["all_day"]?.let { it as? Boolean ?: return null }
            return CalendarEvent(title, begin, end, allDay)
        }

        private fun asEpochMillis(value: Any): Long? = when (value) {
            is Int -> value.toLong()
            is Long -> value
            else -> null
        }?.takeIf { it in 0..253_402_300_799_999L }
    }
}

internal fun normalizeDialNumber(number: String): String? {
    if (hasHiddenControls(number, allowMultiline = false) || !isPhoneAddress(number)) return null
    val digits = number.filter { it in '0'..'9' }
    val international = number.trimStart().startsWith('+')
    if (international && digits.startsWith('0')) return null
    return if (international) "+$digits" else digits
}
