package com.agenticdroid.phone

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.CancellationSignal
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import com.google.firebase.auth.FirebaseAuth
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Account and destination selection stay on the phone. */
internal object NativeCalendarWrite {
    enum class Reason { INVALID_ARGUMENTS, PERMISSION_REQUIRED, UNAVAILABLE, MULTIPLE_CALENDARS }
    enum class Dispatch { VERIFIED, UNAVAILABLE, CANCELLED, UNCERTAIN }

    sealed interface Preparation {
        data class Ready(val target: Target) : Preparation
        data class Unavailable(val reason: Reason) : Preparation
    }

    sealed interface Target

    fun prepare(context: Context, args: JSONObject, signal: CancellationSignal, destination: String? = null): Preparation {
        val fields = args.keys().asSequence().associateWith { key -> args.opt(key).takeUnless { it === JSONObject.NULL } }
        val request = CalendarWriteRequest.parse(fields, ZoneId.systemDefault())
            ?: return Preparation.Unavailable(Reason.INVALID_ARGUMENTS)
        return coordinator(context, signal).prepare(request, destination)
    }

    /** Run on IO. Check that the task is still current immediately before insertion. */
    fun place(context: Context, target: Target, signal: CancellationSignal, canDispatch: () -> Boolean): Dispatch =
        coordinator(context, signal).place(target, ZoneId.systemDefault()) {
            !signal.isCanceled && canDispatch()
        }

    private fun coordinator(context: Context, signal: CancellationSignal): CalendarWriteCoordinator {
        val googleAccount = FirebaseAuth.getInstance().currentUser?.providerData
            ?.singleOrNull { it.providerId == "google.com" }?.email
        return CalendarWriteCoordinator(AndroidCalendarWriteStore(context, signal), googleAccount)
    }
}

internal data class CalendarWriteRequest(
    val title: String, val start: LocalDateTime, val end: LocalDateTime, val zone: ZoneId,
    val startMillis: Long, val endMillis: Long,
) {
    companion object {
        private val minute = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}")
        fun parse(fields: Map<String, Any?>, zone: ZoneId): CalendarWriteRequest? {
            if (fields.keys != setOf("title", "start_local", "end_local")) return null
            val title = (fields["title"] as? String)?.takeIf {
                it.isNotBlank() && it.length <= 120 && !hasHiddenControls(it, allowMultiline = false) &&
                    '\u2028' !in it && '\u2029' !in it
            } ?: return null
            fun time(value: Any?): LocalDateTime? {
                val text = value as? String ?: return null
                if (!minute.matches(text)) return null
                return try { LocalDateTime.parse(text).takeIf { it.year >= 1970 } } catch (_: DateTimeParseException) { null }
            }
            val start = time(fields["start_local"]) ?: return null
            val end = time(fields["end_local"]) ?: return null
            if (end <= start || end > start.plusDays(31)) return null
            val startOffset = zone.rules.getValidOffsets(start).singleOrNull() ?: return null
            val endOffset = zone.rules.getValidOffsets(end).singleOrNull() ?: return null
            val startMillis = start.toInstant(startOffset).toEpochMilli()
            val endMillis = end.toInstant(endOffset).toEpochMilli()
            if (endMillis <= startMillis) return null
            return CalendarWriteRequest(title, start, end, zone, startMillis, endMillis)
        }
    }
}

internal data class WritableCalendar(
    val id: Long, val displayName: String, val accountName: String, val accountType: String,
    val owned: Boolean = true, val primary: Boolean = false,
)
internal data class CalendarEventSnapshot(
    val calendarId: Long, val title: String, val startMillis: Long, val endMillis: Long,
    val zone: String, val allDay: Boolean, val deleted: Boolean, val recurrence: String?,
)

internal interface CalendarWriteStore {
    fun hasPermission(): Boolean
    /** Null means unavailable or cancelled; empty means no eligible destination. */
    fun calendars(): List<WritableCalendar>?
    /** Any exception or null after dispatch means the effect is uncertain. */
    fun insert(request: CalendarWriteRequest, calendar: WritableCalendar): String?
    fun event(uri: String): CalendarEventSnapshot?
}

internal class CalendarWriteCoordinator(private val store: CalendarWriteStore, private val googleAccount: String? = null) {
    private class VerifiedTarget(val request: CalendarWriteRequest, val calendar: WritableCalendar, val destination: String?) : NativeCalendarWrite.Target {
        val submitted = AtomicBoolean(false)
    }

    fun prepare(request: CalendarWriteRequest, destination: String? = null): NativeCalendarWrite.Preparation {
        if (!store.hasPermission()) return NativeCalendarWrite.Preparation.Unavailable(NativeCalendarWrite.Reason.PERMISSION_REQUIRED)
        val calendars = store.calendars() ?: return NativeCalendarWrite.Preparation.Unavailable(NativeCalendarWrite.Reason.UNAVAILABLE)
        if (calendars.isEmpty()) return NativeCalendarWrite.Preparation.Unavailable(NativeCalendarWrite.Reason.UNAVAILABLE)
        val calendar = select(calendars, destination) ?: return NativeCalendarWrite.Preparation.Unavailable(NativeCalendarWrite.Reason.MULTIPLE_CALENDARS)
        return NativeCalendarWrite.Preparation.Ready(VerifiedTarget(request, calendar, destination))
    }

    private fun select(calendars: List<WritableCalendar>, destination: String?): WritableCalendar? {
        val name = destination?.trim()
        val google = name?.lowercase(Locale.ROOT) in setOf("google", "google takvim", "google calendar")
        val candidates = calendars.filter {
            when {
                google -> it.accountType == "com.google" && it.owned
                name != null -> it.displayName.equals(name, true) || it.accountName.equals(name, true)
                else -> it.owned
            }
        }
        return candidates.singleOrNull() ?: candidates.singleOrNull {
            it.owned && it.primary && it.accountType == "com.google" && it.accountName.equals(googleAccount, true)
        }
    }

    fun place(target: NativeCalendarWrite.Target, zone: ZoneId, canDispatch: () -> Boolean): NativeCalendarWrite.Dispatch {
        val approved = target as? VerifiedTarget ?: return NativeCalendarWrite.Dispatch.UNAVAILABLE
        if (approved.submitted.get()) return NativeCalendarWrite.Dispatch.CANCELLED
        if (approved.request.zone != zone || !store.hasPermission() || store.calendars()?.let { select(it, approved.destination) } != approved.calendar ||
            !store.hasPermission()) return NativeCalendarWrite.Dispatch.UNAVAILABLE
        if (!canDispatch() || !approved.submitted.compareAndSet(false, true)) return NativeCalendarWrite.Dispatch.CANCELLED
        return try {
            val uri = store.insert(approved.request, approved.calendar) ?: return NativeCalendarWrite.Dispatch.UNCERTAIN
            val event = store.event(uri) ?: return NativeCalendarWrite.Dispatch.UNCERTAIN
            val request = approved.request
            if (event.calendarId == approved.calendar.id && event.title == request.title &&
                event.startMillis == request.startMillis && event.endMillis == request.endMillis &&
                event.zone == request.zone.id && !event.allDay && !event.deleted && event.recurrence.isNullOrEmpty()
            ) NativeCalendarWrite.Dispatch.VERIFIED else NativeCalendarWrite.Dispatch.UNCERTAIN
        } catch (_: RuntimeException) {
            NativeCalendarWrite.Dispatch.UNCERTAIN
        }
    }
}

private class AndroidCalendarWriteStore(private val context: Context, private val signal: CancellationSignal) : CalendarWriteStore {
    override fun hasPermission(): Boolean = try {
        !signal.isCanceled && listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR).all {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
    } catch (_: RuntimeException) { false }

    override fun calendars(): List<WritableCalendar>? = try {
        val columns = arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_NAME, Calendars.ACCOUNT_TYPE,
            Calendars.OWNER_ACCOUNT, Calendars.CALENDAR_ACCESS_LEVEL, Calendars.IS_PRIMARY)
        context.contentResolver.query(Calendars.CONTENT_URI, columns,
            "${Calendars.VISIBLE} = 1 AND ${Calendars.DELETED} = 0 AND ${Calendars.CALENDAR_ACCESS_LEVEL} >= ?",
            arrayOf(Calendars.CAL_ACCESS_CONTRIBUTOR.toString()), null, signal)?.use { cursor ->
            val result = mutableListOf<WritableCalendar>()
            while (cursor.moveToNext()) {
                val name = cursor.getString(1) ?: return null
                val account = cursor.getString(2) ?: return null
                val type = cursor.getString(3) ?: return null
                if (name.isBlank() || account.isBlank() || type.isBlank() || name.length > 120 || account.length > 200 ||
                    hasHiddenControls(name, false) || hasHiddenControls(account, false) ||
                    '\u2028' in name || '\u2029' in name || '\u2028' in account || '\u2029' in account) return null
                if (cursor.isNull(0) || cursor.getLong(0) < 0) return null
                val owned = type == CalendarContract.ACCOUNT_TYPE_LOCAL ||
                    (account.equals(cursor.getString(4), true) && cursor.getInt(5) >= Calendars.CAL_ACCESS_OWNER)
                result += WritableCalendar(cursor.getLong(0), name, account, type, owned, cursor.getInt(6) == 1)
            }
            result
        }
    } catch (_: RuntimeException) { null }

    override fun insert(request: CalendarWriteRequest, calendar: WritableCalendar): String? {
        val values = ContentValues().apply {
            put(Events.CALENDAR_ID, calendar.id); put(Events.TITLE, request.title)
            put(Events.DTSTART, request.startMillis); put(Events.DTEND, request.endMillis)
            put(Events.EVENT_TIMEZONE, request.zone.id); put(Events.ALL_DAY, 0)
        }
        return context.contentResolver.insert(Events.CONTENT_URI, values)?.toString()
    }

    override fun event(uri: String): CalendarEventSnapshot? {
        val parsed = Uri.parse(uri)
        if (parsed.scheme != "content" || parsed.authority != CalendarContract.AUTHORITY ||
            parsed.pathSegments.size != 2 || parsed.pathSegments[0] != "events") return null
        val id = try { ContentUris.parseId(parsed) } catch (_: RuntimeException) { return null }
        if (id < 0) return null
        val cols = arrayOf(Events.CALENDAR_ID, Events.TITLE, Events.DTSTART, Events.DTEND, Events.EVENT_TIMEZONE, Events.ALL_DAY, Events.DELETED, Events.RRULE)
        return context.contentResolver.query(parsed, cols, null, null, null, signal)?.use { cursor ->
            if (!cursor.moveToFirst() || (0..6).any(cursor::isNull)) return null
            val result = CalendarEventSnapshot(cursor.getLong(0), cursor.getString(1), cursor.getLong(2), cursor.getLong(3),
                cursor.getString(4), cursor.getInt(5) != 0, cursor.getInt(6) != 0, cursor.getString(7))
            if (cursor.moveToNext()) null else result
        }
    }
}
