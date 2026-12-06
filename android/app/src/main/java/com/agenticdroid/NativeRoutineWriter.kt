package com.agenticdroid

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class RoutineWriteRequest(
    val operation: String,
    val targetTitle: String? = null,
    val title: String? = null,
    val detail: String? = null,
    val minute: Int? = null,
    val days: Int? = null,
    val onDay: Long? = null,
    val useRecent: Boolean = false,
    val recipient: String? = null,
    val healthRelated: Boolean = false,
)

internal class RoutineWriteSession(val link: FamilyLink, val nonce: UUID = UUID.randomUUID(), val guardian: Boolean = false)

internal enum class RoutineWriteIssue(val code: String) {
    UNAVAILABLE("routine_unavailable"),
    INVALID("routine_plan_invalid"),
    AMBIGUOUS("routine_target_ambiguous"),
    NOT_FOUND("routine_target_missing"),
    TOO_MANY("routine_list_too_large"),
    READ_ONLY("routine_not_self_created"),
    ALREADY_EXISTS("routine_already_exists"),
    UNCHANGED("routine_unchanged"),
}

internal sealed interface RoutineWriteResolution {
    data class Ready(val proposal: RoutineWriteProposal) : RoutineWriteResolution
    data class Rejected(val reason: RoutineWriteIssue) : RoutineWriteResolution
}

internal class RoutineWriteProposal(
    val session: RoutineWriteSession,
    val before: FamilyRoutine?,
    val after: FamilyRoutine,
    internal val beforeFields: Map<String, Any>?,
) {
    val spokenReview: String
        get() = listOfNotNull(
            session.link.label.takeIf { session.guardian && it.isNotBlank() }?.let { "$it için" },
            after.title, after.detail.takeIf { it.isNotBlank() },
            "${schedule(after)}, saat ${routineTime(after.minute)}",
            if (before == null) "Bu rutini ekleyeyim mi?" else "Rutini böyle değiştireyim mi?",
        ).joinToString(". ")

    val details: String
        get() = buildString {
            appendLine(if (before == null) "Rutin ekleme" else "Rutin düzenleme")
            appendLine(if (session.guardian) "Hedef ${session.link.label.ifBlank { "Eşleşmiş yakının" }}" else "Hedef Kendi rutinlerim")
            if (before != null) {
                appendLine()
                appendLine("Önce")
                appendLine(description(before))
                appendLine()
                appendLine("Sonra")
            } else {
                appendLine()
            }
            append(description(after))
        }

    private fun schedule(routine: FamilyRoutine): String {
        routine.onDay?.let { return LocalDate.ofEpochDay(it).format(DateTimeFormatter.ofPattern("d MMMM uuuu", turkish)) }
        if (routine.days == 127) return "Her gün"
        return DayOfWeek.values()
            .filter { routine.days and (1 shl (it.value - 1)) != 0 }
            .joinToString { it.getDisplayName(TextStyle.FULL, turkish) }
    }

    private fun description(routine: FamilyRoutine): String = buildString {
        appendLine(routine.title)
        appendLine(routine.detail.ifEmpty { "Miktar veya açıklama boş" })
        appendLine(schedule(routine))
        append(String.format(Locale.ROOT, "%02d:%02d · Türkiye saati", routine.minute / 60, routine.minute % 60))
    }
}

private val turkish = Locale.forLanguageTag("tr-TR")
private const val MAX_ROUTINE_ROWS = 200L

private fun routineName(value: String): String = value.trim().lowercase(turkish)

// Turkish case endings attach to a spoken name. Match the whole name, never an arbitrary prefix.
private fun routineTitlePattern(title: String): String =
    Regex.escape(routineName(title)) + "(?:['’]?(?:[yn]?[ıiuü]|[yn]?[ae]|[ndt][ae]n?|n?[ıiuü]n))?"

internal fun routineTitleWasSpoken(text: String, title: String): Boolean =
    title.isNotBlank() && title == title.trim() && title.none(Char::isISOControl) &&
        Regex("(?<![\\p{L}\\p{N}])${routineTitlePattern(title)}(?![\\p{L}\\p{N}])").containsMatchIn(routineName(text))

private val medicalTerms = Regex("""(?iu)(?<![\p{L}])(?:ila[çc]|doz|insülin|enjeksiyon|şurup|tansiyon|tedavi|reçete|tablet|kapsül|hap|mg\b|ml\b)""")
internal fun medicalRoutine(title: String) = medicalTerms.containsMatchIn(title)

internal fun routinePhraseIsSpoken(command: String, phrase: String, ignoreCase: Boolean): Boolean {
    if (phrase.isEmpty() || phrase != phrase.trim() || phrase.any { it.isISOControl() }) return false
    val text = if (ignoreCase) command.lowercase(turkish) else command
    val fragment = if (ignoreCase) phrase.lowercase(turkish) else phrase
    val boundary = "[\\p{L}\\p{N}\\p{M}]"
    val partialNumberLeft = if (fragment.first().isDigit()) "(?<![\\p{N}][.,:/])" else ""
    val partialNumberRight = if (fragment.last().isDigit()) "(?![.,:/][\\p{N}])" else ""
    return Regex("(?<!$boundary)$partialNumberLeft${Regex.escape(fragment)}(?!$boundary)$partialNumberRight")
        .containsMatchIn(text)
}

internal fun routinePlan(
    request: RoutineWriteRequest,
    before: FamilyRoutine?,
    today: LocalDate,
): FamilyRoutine? {
    val title = request.title ?: before?.title ?: return null
    val detail = request.detail ?: before?.detail.orEmpty()
    val minute = request.minute ?: before?.minute ?: return null
    val days = request.days ?: if (request.onDay != null) 0 else before?.days ?: return null
    val onDay = if (days == 0) request.onDay ?: before?.onDay ?: return null else request.onDay
    if (title.length !in 1..100 || title.isBlank() || detail.length > 160 || minute !in 0..1439) return null
    if (onDay == null && days !in 1..127 || onDay != null && (days != 0 || onDay !in 0L..2_932_896L)) return null
    if (onDay != null && onDay != before?.onDay && onDay < today.toEpochDay()) return null
    return FamilyRoutine(before?.id.orEmpty(), title, detail, minute, days, onDay)
}

private fun FamilyRoutine.fields(author: String?): Map<String, Any> = buildMap {
    put("title", title)
    put("detail", detail)
    put("minute", minute.toLong())
    put("days", days.toLong())
    onDay?.let { put("onDay", it) }
    author?.let { put("createdBy", it) }
}

internal object NativeRoutineWriter {
    private fun eligible(context: Context, session: RoutineWriteSession): Boolean {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return false
        val link = session.link
        return if (session.guardian) uid == link.guardian && familyDeviceMode(context, uid) == FamilyMode.FAMILY &&
            GuardianRoutineTarget.matches(context, link)
        else uid == link.owner && familyDeviceMode(context, uid)?.needsPair == true
    }

    private fun DocumentSnapshot.confirmed() = !metadata.isFromCache && !metadata.hasPendingWrites()

    private fun FamilyLink.samePair(expected: FamilyLink) =
        owner == expected.owner && room == expected.room && guardian == expected.guardian

    suspend fun propose(
        context: Context,
        session: RoutineWriteSession,
        command: String,
        request: RoutineWriteRequest,
    ): RoutineWriteResolution {
        val link = session.link
        fun reject(issue: RoutineWriteIssue) = RoutineWriteResolution.Rejected(issue)
        if (!eligible(context, session)) return reject(RoutineWriteIssue.UNAVAILABLE)
        if (request.recipient != null && (!session.guardian || routineName(request.recipient) != routineName(link.label) ||
                !routinePhraseIsSpoken(command, request.recipient, ignoreCase = true))) return reject(RoutineWriteIssue.AMBIGUOUS)
        if (!verifiesRequest(command, request)) return reject(RoutineWriteIssue.INVALID)
        return try {
            withTimeoutOrNull(4_000L) {
                val linked = link.reference().get(Source.SERVER).await()
                val current = linked.familyLink()
                if (!linked.confirmed() || current?.samePair(link) != true || (session.guardian && current.label != link.label)) {
                    return@withTimeoutOrNull reject(RoutineWriteIssue.UNAVAILABLE)
                }
                val rows = link.routines().limit(MAX_ROUTINE_ROWS + 1).get(Source.SERVER).await()
                if (rows.metadata.isFromCache || rows.metadata.hasPendingWrites() || !eligible(context, session)) {
                    return@withTimeoutOrNull reject(RoutineWriteIssue.UNAVAILABLE)
                }
                if (rows.size() > MAX_ROUTINE_ROWS) return@withTimeoutOrNull reject(RoutineWriteIssue.TOO_MANY)
                resolve(session, request, rows.documents)
            } ?: reject(RoutineWriteIssue.UNAVAILABLE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            reject(RoutineWriteIssue.UNAVAILABLE)
        }
    }

    private fun verifiesRequest(command: String, request: RoutineWriteRequest): Boolean {
        if (request.operation !in setOf("create", "edit")) return false
        if (request.operation == "create" && (request.useRecent || request.targetTitle != null || request.title == null)) return false
        if (request.operation == "edit") {
            if ((request.targetTitle != null) == request.useRecent) return false
            if (request.targetTitle != null && !routineTitleWasSpoken(command, request.targetTitle)) return false
        }
        if (request.title != null && !routineTitleWasSpoken(command, request.title)) return false
        if (!request.detail.isNullOrEmpty() && !routinePhraseIsSpoken(command, request.detail, ignoreCase = false)) {
            return false
        }
        return true
    }

    private fun resolve(
        session: RoutineWriteSession,
        request: RoutineWriteRequest,
        rows: List<DocumentSnapshot>,
    ): RoutineWriteResolution {
        fun reject(issue: RoutineWriteIssue) = RoutineWriteResolution.Rejected(issue)
        val target = request.targetTitle?.let { title ->
            val name = routineName(title)
            val exact = rows.filter { it.getString("title")?.let(::routineName) == name }
            val matches = exact.ifEmpty {
                rows.filter { row -> row.getString("title")?.let { Regex(routineTitlePattern(it)).matches(name) } == true }
            }
            if (matches.size > 1) return reject(RoutineWriteIssue.AMBIGUOUS)
            val row = matches.singleOrNull() ?: return reject(RoutineWriteIssue.NOT_FOUND)
            row
        } ?: if (request.useRecent) {
            val recent = RecentRoutine.get(session.link) ?: return reject(RoutineWriteIssue.NOT_FOUND)
            rows.singleOrNull { it.id == recent.id && it.routine() == recent } ?: return reject(RoutineWriteIssue.NOT_FOUND)
        } else null
        if (target != null && !session.guardian && target.getString("createdBy") != session.link.owner)
            return reject(RoutineWriteIssue.READ_ONLY)
        val before = target?.routine()
        val after = routinePlan(request, before, LocalDate.now(routineZone)) ?: return reject(RoutineWriteIssue.INVALID)
        if (before == after) return reject(RoutineWriteIssue.UNCHANGED)
        if (target != null) {
            val fields = target.data?.toMap() ?: return reject(RoutineWriteIssue.UNAVAILABLE)
            return RoutineWriteResolution.Ready(RoutineWriteProposal(session, before, after, fields))
        }

        // Keep a single ID for the same proposed plan during retries of this assistant conversation.
        val samePlan = rows.any { row -> row.routine().copy(id = "") == after }
        if (samePlan) return reject(RoutineWriteIssue.ALREADY_EXISTS)
        val idSource = listOf(session.nonce, after.title, after.detail, after.minute, after.days, after.onDay)
            .joinToString(separator = "\u0000")
        val id = UUID.nameUUIDFromBytes(idSource.toByteArray(Charsets.UTF_8)).toString()
        return RoutineWriteResolution.Ready(RoutineWriteProposal(session, null, after.copy(id = id), null))
    }

    suspend fun commit(context: Context, proposal: RoutineWriteProposal, sensitive: Boolean, authorized: () -> Boolean): Boolean {
        val link = proposal.session.link
        val writeOpen = AtomicBoolean(true)
        fun canWrite() = writeOpen.get() && authorized() && eligible(context, proposal.session)
        if (!canWrite()) return false
        return try {
            withTimeoutOrNull(8_000L) {
                val linkDocument = link.reference()
                val ref = link.routines().document(proposal.after.id)
                val author = if (proposal.session.guardian) proposal.beforeFields?.get("createdBy") as? String else link.owner
                val fields = proposal.after.fields(author) + ("healthRelated" to (sensitive || proposal.beforeFields?.get("healthRelated") == true))
                ref.firestore.runTransaction { tx ->
                    val activeLink = tx.get(linkDocument).familyLink()
                    if (!canWrite() || activeLink?.samePair(link) != true ||
                        (proposal.session.guardian && activeLink.label != link.label)) return@runTransaction false
                    val current = tx.get(ref)
                    if (!canWrite()) return@runTransaction false
                    if (current.data == fields) return@runTransaction true
                    if (proposal.beforeFields == null) {
                        if (current.exists()) return@runTransaction false
                        tx.set(ref, fields)
                    } else {
                        if (current.data != proposal.beforeFields || (!proposal.session.guardian && current.getString("createdBy") != link.owner))
                            return@runTransaction false
                        val changes = fields.filter { (field, value) -> current.get(field) != value }.toMutableMap()
                        if (proposal.before?.onDay != null && proposal.after.onDay == null) changes["onDay"] = FieldValue.delete()
                        tx.update(ref, changes)
                    }
                    true
                }.await()
            } == true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        } finally {
            writeOpen.set(false)
        }
    }
}
