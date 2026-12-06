package com.agenticdroid

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.agenticdroid.ui.theme.CepDisplayFamily
import com.agenticdroid.ui.theme.LocalReducedMotion
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Query
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val routineZone: ZoneId = ZoneId.of("Europe/Istanbul")
internal fun routineTime(minute: Int) = String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60)
private val dayNames = listOf("Pzt", "Sal", "Çar", "Per", "Cum", "Cmt", "Paz")
private val routineDateFormat = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("tr"))

@Composable
internal fun rememberRoutineDay(): LocalDate {
    var today by remember { mutableStateOf(LocalDate.now(routineZone)) }
    LaunchedEffect(Unit) {
        while (true) {
            today = LocalDate.now(routineZone)
            delay(15_000)
        }
    }
    return today
}

internal data class RoutineRows(val items: List<FamilyRoutine>? = null, val failed: Boolean = false)

@Composable
internal fun observedRoutines(link: FamilyLink, retry: Int = 0): RoutineRows {
    var state by remember(link, retry) { mutableStateOf(RoutineRows()) }
    DisposableEffect(link, retry) {
        val sub = link.routines().orderBy("minute").addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
            val items = snapshot?.takeIf { error == null && !it.metadata.isFromCache && !it.metadata.hasPendingWrites() }
                ?.documents?.map { it.routine() }
            state = RoutineRows(items, error != null)
        }
        onDispose { sub.remove() }
    }
    return state
}

private data class RoutineReceipt(val day: String, val time: Instant, val value: String)

private data class RecentReceipt(
    val checked: Boolean = false,
    val failed: Boolean = false,
    val answer: RoutineReceipt? = null,
)

@Composable
private fun recentReceipt(link: FamilyLink, routineId: String): RecentReceipt {
    var state by remember(link, routineId) { mutableStateOf(RecentReceipt()) }
    DisposableEffect(link, routineId) {
        val sub = link.routines().document(routineId).collection("answers")
            .orderBy("at", Query.Direction.DESCENDING).limit(1)
            .addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                val checked = snapshot != null && error == null &&
                    !snapshot.metadata.isFromCache && !snapshot.metadata.hasPendingWrites()
                val answer = if (checked) snapshot?.documents?.firstOrNull()?.let { doc ->
                    val at = doc.getTimestamp("at")?.let { Instant.ofEpochSecond(it.seconds, it.nanoseconds.toLong()) }
                    val value = doc.getString("answer")
                    if (at != null && value != null && (value == "done" || value == "skipped")) {
                        RoutineReceipt(doc.id, at, value)
                    } else null
                } else null
                state = RecentReceipt(checked, error != null, answer)
            }
        onDispose { sub.remove() }
    }
    return state
}

@Composable
private fun receiptArrivalProgress(link: FamilyLink, confirmed: Boolean, arrivedAt: Instant?): Float {
    val reducedMotion = LocalReducedMotion.current
    val progress = remember(link.owner, link.room) { Animatable(1f) }
    var observed by remember(link.owner, link.room) { mutableStateOf(false) }
    var newestSeen by remember(link.owner, link.room) { mutableStateOf<Instant?>(null) }
    var movingReceipt by remember(link.owner, link.room) { mutableStateOf<Instant?>(null) }
    val previous = newestSeen
    val newReceipt = confirmed && observed && arrivedAt != null &&
        (previous == null || arrivedAt.isAfter(previous))

    LaunchedEffect(link.owner, link.room, confirmed, arrivedAt, reducedMotion) {
        if (newReceipt && !reducedMotion) {
            progress.snapTo(0f)
            movingReceipt = arrivedAt
            newestSeen = arrivedAt
            progress.animateTo(1f, tween(durationMillis = 210, easing = LinearOutSlowInEasing))
            movingReceipt = null
        } else {
            // Keep the latest known server time when visibility drops or a routine is removed.
            if (confirmed && (!observed || newReceipt)) newestSeen = arrivedAt
            if (confirmed) observed = true
            movingReceipt = null
            progress.snapTo(1f)
        }
    }

    return when {
        reducedMotion -> 1f
        newReceipt -> 0f
        arrivedAt != null && arrivedAt == movingReceipt -> progress.value
        else -> 1f
    }
}

@Composable
internal fun GuardianRoutinePanel(
    link: FamilyLink,
    today: LocalDate,
    onHistory: () -> Unit,
    onEdit: (FamilyRoutine) -> Unit,
) {
    val state = observedRoutines(link)
    val routines = state.items
    var wholePlan by remember(link) { mutableStateOf(false) }
    val reports = routines.orEmpty().associate { routine -> routine.id to key(routine.id) { recentReceipt(link, routine.id) } }
    val validReports = routines != null && reports.values.all { it.checked }
    val latest = if (validReports) routines.orEmpty().mapNotNull { routine ->
        reports[routine.id]?.answer?.let { routine to it }
    }.maxByOrNull { it.second.time } else null
    val receiptProgress = receiptArrivalProgress(link, validReports, latest?.second?.time)

    if (routines == null || routines.isEmpty()) {
        Text(
            when {
                state.failed -> "Rutinlere erişilemiyor. İnternet bağlantınızı kontrol edin."
                routines == null -> "Rutinler eşitleniyor…"
                else -> "Bu kişi için henüz rutin yok."
            },
            color = CepMuted,
        )
        HistoryButton(onHistory)
        return
    }

    when {
        latest != null -> {
            val (routine, answer) = latest
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                CepMark(CepMarkType.Person, Modifier.size(17.dp), CepMuted)
                Text(
                    if (link.label.isBlank()) "Son yanıt" else "Son yanıt · " + link.label,
                    style = MaterialTheme.typography.bodyMedium, color = CepMuted,
                )
            }
            Text(
                if (answer.value == "done") "“Tamamladım”" else "“Yapmadım”",
                fontFamily = CepDisplayFamily, fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.graphicsLayer {
                    translationY = 7.dp.toPx() * (1f - receiptProgress)
                    alpha = 0.79f + 0.21f * receiptProgress
                }.semantics { liveRegion = LiveRegionMode.Polite },
            )
            val reported = answer.time.atZone(routineZone)
            val format = if (reported.toLocalDate() == today) "HH:mm" else "d MMMM · HH:mm"
            Text(
                routine.title + " · " + reported.format(DateTimeFormatter.ofPattern(format, Locale.forLanguageTag("tr-TR"))),
                color = CepMuted,
            )
        }
        reports.values.any { it.failed } -> Text("Son yanıt doğrulanamadı.", color = CepMuted)
        !validReports -> Text("Yanıtlar eşitleniyor…", color = CepMuted)
        else -> Text("Henüz yanıt gelmedi.", color = CepMuted)
    }
    HistoryButton(onHistory)
    CepRule()

    val scheduled = routines.filter { it.scheduled(today) }
    val waiting = scheduled.filter { reports[it.id]?.answer?.day != today.toString() }
    if (waiting.isEmpty()) {
        Text("Bugün", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        Text(if (scheduled.isEmpty()) "Bugün planlanan rutin yok." else "Bugünün rutinleri yanıtlandı.", color = CepMuted)
    } else {
        Text("Sıradaki rutinler", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        for (routine in waiting) key(routine.id) {
            val report = reports.getValue(routine.id)
            var snooze by remember(link, today, routine.minute) { mutableStateOf<Int?>(null) }
            DisposableEffect(link, today, routine.minute) {
                val sub = link.routines().document(routine.id).collection("snoozes").document(today.toString())
                    .addSnapshotListener(MetadataChanges.INCLUDE) { doc, error ->
                        snooze = doc?.takeIf { error == null && !it.metadata.isFromCache && !it.metadata.hasPendingWrites() &&
                            it.getLong("minute") == routine.minute.toLong() }?.getLong("untilMinute")?.toInt()
                    }
                onDispose { sub.remove() }
            }
            val status = when {
                report.failed -> "Yanıt doğrulanamadı"
                !report.checked -> "Yanıt eşitleniyor…"
                snooze != null -> "${routineTime(snooze!!)} saatine ertelendi"
                else -> "Yanıt bekleniyor"
            }
            GuardianRoutineRow(routine, status) { onEdit(routine) }
        }
    }
    if (waiting.size != routines.size) {
        TextButton(onClick = { wholePlan = !wholePlan }) {
            Text(if (wholePlan) "Rutin planını gizle" else "Rutin planını göster")
        }
        if (wholePlan) for (routine in routines) {
            if (routine in waiting) continue
            key(routine.id) { GuardianRoutineRow(routine, routineDays(routine)) { onEdit(routine) } }
        }
    }
}

@Composable
private fun HistoryButton(onClick: () -> Unit) {
    TextButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 0.dp)) {
        Text("Yanıt geçmişi")
        Spacer(Modifier.width(8.dp))
        CepMark(CepMarkType.Next, Modifier.size(16.dp))
    }
}

@Composable
private fun GuardianRoutineRow(routine: FamilyRoutine, status: String, onEdit: () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(routine.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            if (routine.detail.isNotBlank()) Text(routine.detail, color = CepMuted, style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                CepMark(CepMarkType.Time, Modifier.size(16.dp), CepMuted)
                Text(status, color = CepMuted, style = MaterialTheme.typography.bodyMedium)
            }
        }
        Text(routineTime(routine.minute), color = CepMuted, style = MaterialTheme.typography.bodyMedium)
        IconButton(
            onClick = onEdit,
            modifier = Modifier.semantics { contentDescription = routine.title + " rutinini düzenle" },
        ) { CepMark(CepMarkType.More, Modifier.size(20.dp)) }
    }
    CepRule()
}

private fun routineDays(routine: FamilyRoutine): String {
    routine.onDay?.let { return "Tek sefer · " + LocalDate.ofEpochDay(it).format(routineDateFormat) }
    val days = dayNames.filterIndexed { i, _ -> routine.days and (1 shl i) != 0 }
    return if (days.size == 7) "Her gün" else days.joinToString()
}

@Composable
internal fun RoutinePanel(link: FamilyLink) {
    val context = LocalContext.current
    val today = rememberRoutineDay()
    val state = observedRoutines(link)
    val routines = state.items
    LaunchedEffect(link, routines) {
        if (routines != null) RoutineReminder.plan(context, link, routines)
    }
    if (routines == null || routines.isEmpty()) {
        Text(
            when {
                state.failed -> "Rutinlere erişilemiyor. İnternet bağlantınızı kontrol edin."
                routines == null -> "Rutinler eşitleniyor…"
                else -> "Henüz rutin eklenmedi."
            },
            color = CepMuted,
        )
        return
    }
    val scheduled = routines.filter { it.scheduled(today) }
    Text("Bugün", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
    if (scheduled.isEmpty()) Text("Bugün planlanan rutin yok.", color = CepMuted)
    for (routine in scheduled) key(link, routine.id, today) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(routine.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(routineTime(routine.minute), color = CepMuted)
            }
            if (routine.detail.isNotBlank()) Text(routine.detail)
            RoutineAnswer(link, routine, today, guardian = false)
        }
        CepRule()
    }
}
@Composable
internal fun RoutineAnswer(
    link: FamilyLink,
    routine: FamilyRoutine,
    today: LocalDate,
    guardian: Boolean,
    reminderAction: (@Composable (enabled: Boolean) -> Unit)? = null,
) {
    val context = LocalContext.current.applicationContext
    val routineRef = remember(link, routine.id) { link.routines().document(routine.id) }
    val ref = remember(routineRef, today) { routineRef.collection("answers").document(today.toString()) }
    var verifiedAnswer by remember(ref) { mutableStateOf<DocumentSnapshot?>(null) }
    var busy by remember(ref) { mutableStateOf(false) }
    var loadError by remember(ref) { mutableStateOf(false) }
    var writeError by remember(ref) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    DisposableEffect(ref) {
        val sub = ref.addSnapshotListener(MetadataChanges.INCLUDE) { snap, err ->
            loadError = err != null
            verifiedAnswer = snap?.takeIf { err == null && !it.metadata.isFromCache && !it.metadata.hasPendingWrites() }
        }
        onDispose { sub.remove() }
    }
    val saved = verifiedAnswer
    val savedAt = saved?.getTimestamp("at")
    val value = saved?.getString("answer")
    val time = savedAt?.toDate()?.toInstant()?.atZone(routineZone)?.format(DateTimeFormatter.ofPattern("HH:mm"))
    val report = when (value) {
        "done" -> if (guardian) "Tamamladığını bildirdi" else "Yanıtınız: Tamamladım"
        "skipped" -> if (guardian) "Yapmadığını bildirdi" else "Yanıtınız: Yapmadım"
        else -> null
    }
    val confirmed = report != null && time != null
    LaunchedEffect(ref, routine.minute, confirmed, guardian) {
        if (confirmed && !guardian && FirebaseAuth.getInstance().currentUser?.uid == link.owner) {
            RoutineReminder.cancelAnswered(context, RoutineOccurrence(link.owner, link.room, routine.id, today, routine.minute))
        }
    }
    val status = when {
        loadError -> "Yanıt okunamadı."
        report != null -> if (time == null) report else "$report · $time"
        !routine.scheduled(today) -> null
        saved == null -> "Yanıt eşitleniyor…"
        else -> "Bugün henüz yanıt yok."
    }
    status?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = CepMuted) }
    if (!guardian && saved != null && (!saved.exists() || confirmed) &&
        routine.scheduled(today) && LocalDate.now(routineZone) == today) {
        fun answer(next: String) {
            if (busy) return
            busy = true
            writeError = null
            scope.launch {
                try {
                    val applied = ref.firestore.runTransaction { tx ->
                        check(FirebaseAuth.getInstance().currentUser?.uid == link.owner &&
                            familyDeviceMode(context, link.owner)?.needsPair == true &&
                            LocalDate.now(routineZone) == today && routine.scheduled(today))
                        val active = tx.get(link.reference()).familyLink()
                        check(active?.room == link.room && active.guardian == link.guardian)
                        val current = tx.get(routineRef)
                        check(current.exists() && current.routine() == routine)
                        val latest = tx.get(ref)
                        if (latest.getString("answer") == next) return@runTransaction true
                        if (latest.exists() != saved.exists() || latest.getTimestamp("at") != savedAt ||
                            latest.getString("answer") != value) return@runTransaction false
                        val fields = mutableMapOf<String, Any>("answer" to next, "at" to FieldValue.serverTimestamp())
                        if (savedAt != null) fields["previousAt"] = savedAt
                        tx.set(ref, fields)
                        true
                    }.await()
                    if (!applied) writeError = "Yanıt başka bir cihazda değişti. Güncel yanıtı kontrol edin."
                } catch (e: CancellationException) { throw e } catch (_: Exception) {
                    writeError = "Yanıt kaydedilemedi. Rutini ve bağlantınızı kontrol edin."
                }
                finally { busy = false }
            }
        }
        if (!saved.exists()) {
            Button(enabled = !busy, onClick = { answer("done") }) { Text("Tamamladım") }
            TextButton(enabled = !busy, onClick = { answer("skipped") }) { Text("Yapmadım") }
            reminderAction?.invoke(!busy)
        } else {
            val wasDone = value == "done"
            OutlinedButton(enabled = !busy, onClick = { answer(if (wasDone) "skipped" else "done") }) {
                Text(if (wasDone) "“Yapmadım” olarak düzelt" else "“Tamamladım” olarak düzelt")
            }
        }
    }
    writeError?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RoutineEditor(link: FamilyLink, item: FamilyRoutine, close: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(item.title) }
    var detail by remember { mutableStateOf(item.detail) }
    var once by remember(item) { mutableStateOf(item.onDay != null) }
    var date by remember(item) {
        mutableStateOf(item.onDay?.let { LocalDate.ofEpochDay(it) } ?: LocalDate.now(routineZone))
    }
    var days by remember(item) { mutableIntStateOf(if (item.days == 0) 127 else item.days) }
    var minute by remember { mutableIntStateOf(item.minute) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val ref = remember(item, link) { if (item.id.isEmpty()) link.routines().document() else link.routines().document(item.id) }
    fun save(remove: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val fields = mutableMapOf<String, Any>(
                    "title" to name.trim(), "detail" to detail.trim(),
                    "minute" to minute, "days" to if (once) 0 else days,
                )
                if (once) fields["onDay"] = date.toEpochDay()
                if (item.id.isEmpty()) {
                    ref.set(fields).await()
                } else {
                    ref.firestore.runTransaction { tx ->
                        val current = tx.get(ref)
                        check(current.exists() && current.routine() == item)
                        if (remove) tx.delete(ref) else {
                            if (!once && item.onDay != null) fields["onDay"] = FieldValue.delete()
                            tx.update(ref, fields)
                        }
                    }.await()
                }
                close()
            } catch (e: CancellationException) { throw e } catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text(if (deleting) "Rutin silinsin mi?" else "Rutin bilgileri") },
        text = { Column(Modifier.verticalDialogScroll(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (deleting) Text(item.title)
            else {
                OutlinedTextField(name, { name = it.take(100) }, label = { Text("Rutin adı") }, singleLine = true)
                OutlinedTextField(detail, { detail = it.take(160) }, label = { Text("Miktar veya açıklama") })
                TextButton(onClick = { TimePickerDialog(ctx, { _, h, m -> minute = h * 60 + m }, minute / 60, minute % 60, true).show() }) { Text(routineTime(minute) + " · Türkiye saati") }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !once, onClick = { once = false }, label = { Text("Haftalık") })
                    FilterChip(selected = once, onClick = { once = true }, label = { Text("Tek sefer") })
                }
                if (once) {
                    TextButton(onClick = {
                        DatePickerDialog(ctx, { _, year, month, day ->
                            date = LocalDate.of(year, month + 1, day)
                        }, date.year, date.monthValue - 1, date.dayOfMonth).show()
                    }) { Text("Tarih seç · " + date.format(routineDateFormat)) }
                } else FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    dayNames.forEachIndexed { i, day -> val mask = 1 shl i
                        FilterChip(days and mask != 0, { days = days xor mask }, label = { Text(day) })
                    }
                }
                if (item.id.isNotEmpty()) TextButton(onClick = { deleting = true }) { Text("Rutini sil") }
            }
            if (once && !deleting && date.isBefore(LocalDate.now(routineZone))) Text("Bugün veya daha sonraki bir tarihi seç.")
            if (error) Text("Değişiklik kaydedilemedi. Rutini yeniden açıp tekrar dene.")
        } }, confirmButton = { TextButton(
            enabled = !busy && (deleting || (name.isNotBlank() && if (once) !date.isBefore(LocalDate.now(routineZone)) else days != 0)),
            onClick = { save(deleting) },
        ) { Text(if (deleting) "Sil" else "Kaydet") } },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Vazgeç") } })
}

@Composable private fun Modifier.verticalDialogScroll() = this.verticalScroll(rememberScrollState())
