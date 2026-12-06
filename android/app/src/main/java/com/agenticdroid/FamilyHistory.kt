package com.agenticdroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.MetadataChanges
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class FamilyHistoryResponse { Done, Skipped }

internal data class FamilyHistoryReceipt(
    val routineId: String,
    val day: LocalDate,
    val reportedAt: Instant,
    val response: FamilyHistoryResponse,
)

internal data class FamilyHistoryRow(val routine: FamilyRoutine, val receipt: FamilyHistoryReceipt?)

internal data class FamilyHistoryDay(val day: LocalDate, val rows: List<FamilyHistoryRow>)

internal fun familyHistoryDates(today: LocalDate): List<LocalDate> =
    List(7) { offset -> today.minusDays(offset.toLong()) }

internal fun familyHistoryDays(
    today: LocalDate,
    routines: List<FamilyRoutine>,
    receipts: List<FamilyHistoryReceipt>,
): List<FamilyHistoryDay> {
    val byId = routines.associateBy { it.id }
    val byDay = receipts.groupBy { it.day }
    return familyHistoryDates(today).map { date ->
        val answers = byDay[date].orEmpty().sortedBy { it.reportedAt }.mapNotNull { receipt ->
            byId[receipt.routineId]?.let { FamilyHistoryRow(it, receipt) }
        }
        val answered = answers.map { it.routine.id }.toSet()
        val pending = if (date == today) {
            routines.filter { it.scheduled(today) && it.id !in answered }
                .sortedBy { it.minute }.map { FamilyHistoryRow(it, null) }
        } else emptyList()
        FamilyHistoryDay(date, answers + pending)
    }
}

private data class HistoryQuery(
    val receipts: List<FamilyHistoryReceipt>? = null,
    val failed: Boolean = false,
)

@Composable
private fun observedHistory(
    link: FamilyLink,
    routineId: String,
    first: LocalDate,
    today: LocalDate,
    retry: Int,
): HistoryQuery {
    var result by remember(link, routineId, first, today, retry) { mutableStateOf(HistoryQuery()) }
    DisposableEffect(link, routineId, first, today, retry) {
        // The daily answer IDs are ISO dates within this one routine and active session.
        val registration = link.routines().document(routineId).collection("answers")
            .orderBy(FieldPath.documentId()).startAt(first.toString()).endAt(today.toString())
            .addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                val confirmed = snapshot?.takeIf { !it.metadata.isFromCache && !it.metadata.hasPendingWrites() }
                result = when {
                    error != null -> HistoryQuery(failed = true)
                    confirmed == null -> HistoryQuery()
                    else -> {
                        val receipts = confirmed.documents.mapNotNull { document ->
                            val day = runCatching { LocalDate.parse(document.id) }.getOrNull()
                                ?: return@mapNotNull null
                            val time = document.get("at") as? Timestamp ?: return@mapNotNull null
                            val response = when (document.get("answer")) {
                                "done" -> FamilyHistoryResponse.Done
                                "skipped" -> FamilyHistoryResponse.Skipped
                                else -> return@mapNotNull null
                            }
                            FamilyHistoryReceipt(
                                routineId, day, Instant.ofEpochSecond(time.seconds, time.nanoseconds.toLong()), response,
                            )
                        }
                        if (receipts.size == confirmed.documents.size) HistoryQuery(receipts)
                        else HistoryQuery(failed = true)
                    }
                }
            }
        onDispose { registration.remove() }
    }
    return result
}

@Composable
internal fun FamilyHistoryPage(
    link: FamilyLink?,
    today: LocalDate,
    linkMessage: String?,
    onBack: () -> Unit,
) = CepFamilyPage("Geçmiş", onBack = onBack) {
    CepHeading("Yanıt geçmişi")
    if (link == null) {
        Text(
            linkMessage ?: "Aile bağlantısı kontrol ediliyor…",
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = CepMuted,
        )
    } else {
        if (link.label.isNotBlank()) Text(link.label, style = MaterialTheme.typography.titleMedium)
        Text("Etkin rutinlerin son 7 gündeki yanıtları.", color = CepMuted)
        FamilyHistoryContent(link, today)
    }
}

@Composable
private fun FamilyHistoryContent(link: FamilyLink, today: LocalDate) {
    var retry by remember(link) { mutableIntStateOf(0) }
    val plan = observedRoutines(link, retry)
    val routines = plan.items
    val first = familyHistoryDates(today).last()
    val results = routines.orEmpty().map { routine ->
        key(routine.id) { observedHistory(link, routine.id, first, today, retry) }
    }
    val failed = plan.failed || results.any { it.failed }
    val checking = !failed && (routines == null || results.any { it.receipts == null })
    var timedOut by remember(link, today, retry) { mutableStateOf(false) }
    LaunchedEffect(checking, retry) {
        timedOut = false
        if (checking) {
            delay(12_000)
            timedOut = true
        }
    }

    when {
        failed || (checking && timedOut) -> {
            Text(
                "Yanıt geçmişi sunucudan doğrulanamadı.",
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error,
            )
            TextButton(onClick = { retry++ }) { Text("Yeniden dene") }
        }
        checking -> Text(
            "Yanıt geçmişi kontrol ediliyor…",
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = CepMuted,
        )
        routines != null -> {
            val days = familyHistoryDays(today, routines, results.flatMap { it.receipts.orEmpty() })
            for (day in days) key(day.day) {
                FamilyHistorySection(day, today)
            }
        }
    }
}

private val historyLocale = Locale.forLanguageTag("tr-TR")
private val historyDate = DateTimeFormatter.ofPattern("d MMMM EEEE", historyLocale)
private val historyClock = DateTimeFormatter.ofPattern("HH:mm", historyLocale)
private val historyDateClock = DateTimeFormatter.ofPattern("d MMMM · HH:mm", historyLocale)

@Composable
private fun FamilyHistorySection(day: FamilyHistoryDay, today: LocalDate) {
    CepRule()
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        val date = day.day.format(historyDate)
        Text(
            if (day.day == today) "Bugün · $date" else date,
            Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        if (day.rows.isEmpty()) Text("Kayıt yok.", color = CepMuted)
        for (row in day.rows) {
            val title = row.routine.title.ifBlank { "Rutin" }
            val receipt = row.receipt
            val report = when (receipt?.response) {
                FamilyHistoryResponse.Done -> "Tamamladığını bildirdi"
                FamilyHistoryResponse.Skipped -> "Yapmadığını bildirdi"
                null -> "Henüz yanıt yok"
            }
            val time = receipt?.reportedAt?.atZone(routineZone)?.let {
                it.format(if (it.toLocalDate() == day.day) historyClock else historyDateClock)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(title, fontWeight = FontWeight.SemiBold)
                    Text(report, style = MaterialTheme.typography.bodyMedium, color = CepMuted)
                }
                if (time != null) Text(time, color = CepMuted, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
