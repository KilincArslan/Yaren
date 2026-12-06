package com.agenticdroid.phone

import android.Manifest.permission.READ_CALENDAR
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteException
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlin.coroutines.resume

internal object NativeCalendar {
    enum class Status { OBSERVED, INVALID_RANGE, PERMISSION_REQUIRED, UNAVAILABLE }

    data class ReadResult(val status: Status, val message: String)

    suspend fun read(context: Context, args: JSONObject): ReadResult {
        val fields = args.keys().asSequence().associateWith(args::opt)
        val range = CalendarReadRange.parse(fields, ZoneId.systemDefault()) ?: return ReadResult(
            Status.INVALID_RANGE, "Takvimi okumak için geçerli bir tarih ve saat aralığı gerekiyor.",
        )
        if (!hasAccess(context)) return permissionRequired()
        return withTimeoutOrNull(5_000) {
            withContext(Dispatchers.IO) {
                suspendCancellableCoroutine { continuation ->
                    val cancellation = CancellationSignal()
                    continuation.invokeOnCancellation { cancellation.cancel() }
                    if (continuation.isActive) {
                        continuation.resume(query(context, range, cancellation))
                    }
                }
            }
        } ?: unavailable()
    }

    private fun query(
        context: Context,
        range: CalendarReadRange,
        cancellation: CancellationSignal,
    ): ReadResult {
        val uri = Instances.CONTENT_URI.buildUpon().apply {
            ContentUris.appendId(this, minOf(range.beginMillis, range.allDayBeginMillis))
            ContentUris.appendId(this, maxOf(range.endMillis, range.allDayEndMillis))
        }.build()
        val events = mutableListOf<CalendarEntry>()
        return try {
            val limited = context.contentResolver.query(
                uri,
                arrayOf(Instances.BEGIN, Instances.END, Events.ALL_DAY, Events.TITLE),
                DATA_SELECTION,
                arrayOf(
                    "1", Events.STATUS_CANCELED.toString(),
                    range.endMillis.toString(), range.beginMillis.toString(), range.beginMillis.toString(),
                    range.allDayEndMillis.toString(), range.allDayBeginMillis.toString(), range.allDayBeginMillis.toString(),
                ),
                "${Instances.BEGIN} ASC",
                cancellation,
            )?.use { cursor ->
                var scanned = 0
                while (events.size <= MAX_RESULTS && scanned < MAX_ROWS && cursor.moveToNext()) {
                    cancellation.throwIfCanceled()
                    scanned++
                    if (cursor.isNull(0) || cursor.isNull(1)) continue
                    val begin = cursor.getLong(0)
                    val end = cursor.getLong(1)
                    val allDay = cursor.getInt(2) == 1
                    if (range.overlaps(begin, end, allDay)) {
                        events += CalendarEntry(begin, end, allDay, cursor.getString(3))
                    }
                }
                events.size > MAX_RESULTS || (scanned == MAX_ROWS && cursor.moveToNext())
            } ?: return unavailable()
            if (!hasAccess(context)) return permissionRequired()
            ReadResult(
                if (limited && events.isEmpty()) Status.UNAVAILABLE else Status.OBSERVED,
                range.describe(events.take(MAX_RESULTS), limited),
            )
        } catch (_: SecurityException) {
            if (!hasAccess(context)) permissionRequired() else unavailable()
        } catch (_: OperationCanceledException) {
            unavailable()
        } catch (_: IllegalArgumentException) {
            unavailable()
        } catch (_: IllegalStateException) {
            unavailable()
        } catch (_: SQLiteException) {
            unavailable()
        }
    }

    private fun hasAccess(context: Context): Boolean =
        context.checkSelfPermission(READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private fun permissionRequired() = ReadResult(
        Status.PERMISSION_REQUIRED, "Takvimi okumak için Yaren’de Takvim okuma iznini açıp tekrar deneyin.",
    )

    private fun unavailable() = ReadResult(Status.UNAVAILABLE, "Telefondaki takvimi şu anda okuyamadım.")

    private val overlaps = "${Instances.BEGIN} < ? AND (${Instances.END} > ? OR " +
        "(${Instances.END} = ${Instances.BEGIN} AND ${Instances.BEGIN} >= ?))"
    private val DATA_SELECTION = "${Instances.VISIBLE} = ? AND (${Events.STATUS} IS NULL OR ${Events.STATUS} != ?) " +
        "AND (((${Events.ALL_DAY} IS NULL OR ${Events.ALL_DAY} != 1) AND $overlaps) " +
        "OR (${Events.ALL_DAY} = 1 AND $overlaps))"
    private const val MAX_RESULTS = 8
    private const val MAX_ROWS = 256
}

internal data class CalendarEntry(val begin: Long, val end: Long, val allDay: Boolean, val title: String?)

internal class CalendarReadRange private constructor(
    private val start: LocalDateTime,
    private val end: LocalDateTime,
    private val zone: ZoneId,
    val beginMillis: Long,
    val endMillis: Long,
) {
    // Calendar Provider stores all-day dates as midnight UTC, independent of the phone's offset.
    val allDayBeginMillis: Long = start.toInstant(ZoneOffset.UTC).toEpochMilli()
    val allDayEndMillis: Long = end.toInstant(ZoneOffset.UTC).toEpochMilli()

    fun overlaps(begin: Long, end: Long, allDay: Boolean): Boolean {
        val from = if (allDay) allDayBeginMillis else beginMillis
        val until = if (allDay) allDayEndMillis else endMillis
        if (end < begin || begin >= until) return false
        return if (begin == end) begin >= from else end > from
    }

    fun describe(events: List<CalendarEntry>, limited: Boolean): String {
        val requested = if (start.toLocalDate() == end.toLocalDate()) {
            "${dateTime.format(start)}–${clock.format(end)}"
        } else {
            "${dateTime.format(start)} – ${dateTime.format(end)}"
        }
        val result = when {
            events.isNotEmpty() -> events.joinToString("\n", transform = ::describeEntry)
            limited -> "Takvimde bu aralık için kesin bir sonuç çıkaramadım."
            else -> "Bu aralıkta görünür takvim etkinliği bulunamadı."
        }
        val summary = "$requested\n$result"
        return if (limited) "$summary\nDaha dar bir saat aralığıyla tekrar sorabilirsiniz." else summary
    }

    private fun describeEntry(event: CalendarEntry): String {
        val eventZone = if (event.allDay) ZoneOffset.UTC else zone
        val begin = Instant.ofEpochMilli(event.begin).atZone(eventZone)
        val end = Instant.ofEpochMilli(event.end).atZone(eventZone)
        val title = event.title.orEmpty().filterNot { hasHiddenControls(it.toString(), allowMultiline = false) }
            .trim().take(MAX_TITLE_LENGTH).ifBlank { "Başlıksız etkinlik" }
        val time = if (event.allDay) {
            val lastDay = end.minusNanos(1).toLocalDate()
            val startDay = begin.toLocalDate()
            val days = if (lastDay > startDay) "${date.format(startDay)} – ${date.format(lastDay)}" else date.format(startDay)
            "$days, tüm gün"
        } else when {
            event.begin == event.end -> dateTime.format(begin)
            begin.toLocalDate() == end.toLocalDate() -> "${dateTime.format(begin)}–${clock.format(end)}"
            else -> "${dateTime.format(begin)} – ${dateTime.format(end)}"
        }
        return "$time · $title"
    }

    companion object {
        private val minute = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}")
        private val locale = Locale.forLanguageTag("tr-TR")
        private val date = DateTimeFormatter.ofPattern("d MMMM yyyy", locale)
        private val dateTime = DateTimeFormatter.ofPattern("d MMMM yyyy HH:mm", locale)
        private val clock = DateTimeFormatter.ofPattern("HH:mm", locale)
        private const val MAX_TITLE_LENGTH = 120

        fun parse(fields: Map<String, Any?>, zone: ZoneId): CalendarReadRange? {
            if (fields.keys != setOf("start_local", "end_local")) return null
            val start = parseMinute(fields["start_local"]) ?: return null
            val end = parseMinute(fields["end_local"]) ?: return null
            if (end <= start || end > start.plusDays(31)) return null
            // An ambiguous or skipped wall-clock time cannot identify a unique query boundary.
            val startOffset = zone.rules.getValidOffsets(start).singleOrNull() ?: return null
            val endOffset = zone.rules.getValidOffsets(end).singleOrNull() ?: return null
            val beginMillis = start.toInstant(startOffset).toEpochMilli().takeIf { it >= 0 } ?: return null
            return CalendarReadRange(
                start, end, zone, beginMillis, end.toInstant(endOffset).toEpochMilli(),
            )
        }

        private fun parseMinute(value: Any?): LocalDateTime? {
            val text = value as? String ?: return null
            if (!minute.matches(text)) return null
            return try {
                LocalDateTime.parse(text).takeIf { it.year >= 1970 }
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }
}
