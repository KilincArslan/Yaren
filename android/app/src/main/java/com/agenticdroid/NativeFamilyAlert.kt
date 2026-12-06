package com.agenticdroid

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

internal data class FamilyAlertSession(
    val owner: String,
    val room: String,
    val guardian: String,
    val riskEnabled: Boolean,
    val riskEventId: String = UUID.randomUUID().toString(),
    val helpEventId: String = UUID.randomUUID().toString(),
)

internal enum class FamilyAlertKind(val requiresRiskPermission: Boolean) {
    RISK(true), HELP(false);

    companion object {
        fun stored(fieldPresent: Boolean, value: Any?): FamilyAlertKind? = when {
            !fieldPresent -> RISK
            value == "help" -> HELP
            else -> null
        }
    }
}

internal fun DocumentSnapshot.familyAlertKind(): FamilyAlertKind? =
    FamilyAlertKind.stored(contains("kind"), get("kind"))

internal fun familyAlertQuote(command: String, quote: String): Boolean =
    quote.length in 1..300 && quote == quote.trim() && command.contains(quote) &&
        quote.none { it.isISOControl() }

internal fun linkedFamilyChoice(question: String?, answer: String?): Boolean =
    question == "Eşleşmiş aile üyeni mi kastediyorsun?" &&
        answer?.trim()?.trimEnd('.', '!')?.lowercase(java.util.Locale.forLanguageTag("tr-TR")) in
            setOf("evet", "evet, eşleşmiş aile üyemi", "eşleşmiş aile üyemi")

internal class FamilyHelpProposal private constructor(
    val recipient: FamilyAlertSession, val quote: String, val explicitDestination: Boolean,
) {
    val details: String get() = "Uygulama Yaren\nAlıcı Eşleşmiş aile üyeniz\n\nMesaj\n$quote"

    companion object {
        fun fromCommand(recipient: FamilyAlertSession, command: String, quote: String): FamilyHelpProposal? {
            if (!familyAlertQuote(command, quote)) return null
            // For a direct disclosure the user's own instruction must address the verified family link.
            // The text left outside the literal message must itself be a complete addressed directive.
            val text = command.trim().trimEnd('.', '!', '?').trimEnd()
            val body = quote.trimEnd('.', '!', '?').trimEnd()
            fun explicit(value: String) = familyDirective.matches(value.trim(' ', ',', ':', '.', ';'))
            val spans = setOf(quote, body).flatMap { listOf(it, "“$it”", "\"$it\"", "‘$it’", "'$it'") }
            val direct = (text == body && explicit(text)) || spans.any { span ->
                val index = text.indexOf(span)
                if (index < 0 || span.isBlank() || index != text.lastIndexOf(span)) return@any false
                val before = text.substring(0, index)
                val after = text.substring(index + span.length)
                if (before.lastOrNull()?.isLetterOrDigit() == true || after.firstOrNull()?.isLetterOrDigit() == true) return@any false
                val remaining = before.trimEnd(' ', ':', ',') + " " + after.trimStart(' ', ':', ',').removePrefix("diye ")
                explicit(remaining)
            }
            return FamilyHelpProposal(recipient, quote, direct)
        }

        private val familyDirective = Regex(
            """(?iu)(?:lütfen\s+)?(?:aileme|yakınıma|aile\s+[üu]yeme|(?:eşleşmiş|eşleştiğim)\s+(?:aile\s+üyeme|yakınıma))\s+""" +
                """(?:(?:şunu|bunu|şu\s+mesajı|bu\s+mesajı)\s+)?(?:haber\s+ver|ilet|bildir|gönder|söyle)(?:\s+lütfen)?"""
        )
    }
}

private fun isNativeFamilyOwner(context: Context, owner: String) =
    FirebaseAuth.getInstance().currentUser?.uid == owner && familyDeviceMode(context, owner)?.needsPair == true

internal suspend fun verifiedPairedOwnerLink(context: Context): FamilyLink? {
    val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return null
    if (!isNativeFamilyOwner(context, uid)) return null
    return try {
        withTimeoutOrNull(2_000L) {
            val ref = FirebaseFirestore.getInstance().collection("familyLinks").document(uid)
            val snapshot = ref.get(Source.SERVER).await()
            val link = snapshot.familyLink() ?: return@withTimeoutOrNull null
            link.takeIf {
                isNativeFamilyOwner(context, uid) && !snapshot.metadata.isFromCache &&
                    !snapshot.metadata.hasPendingWrites() && link.guardian != uid
            }
        }
    } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
}

internal object NativeFamilyAlert {
    suspend fun prepare(context: Context, link: FamilyLink): FamilyAlertSession? {
        if (!isNativeFamilyOwner(context, link.owner)) return null
        val riskEnabled = try {
            withTimeoutOrNull(1_200L) {
                val permission = link.riskSharingDocument().get(Source.SERVER).await()
                !permission.metadata.isFromCache && !permission.metadata.hasPendingWrites() &&
                    permission.getBoolean("enabled") == true
            } == true
        } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { false }
        if (!isNativeFamilyOwner(context, link.owner)) return null
        return FamilyAlertSession(link.owner, link.room, link.guardian, riskEnabled)
    }

    suspend fun record(context: Context, session: FamilyAlertSession, command: String, quote: String): Boolean =
        session.riskEnabled && record(context, session, command, quote, FamilyAlertKind.RISK) { true }

    suspend fun recordHelp(
        context: Context,
        proposal: FamilyHelpProposal,
        command: String,
        approvalIsCurrent: () -> Boolean,
    ): Boolean = record(context, proposal.recipient, command, proposal.quote, FamilyAlertKind.HELP, approvalIsCurrent)

    private suspend fun record(
        context: Context,
        session: FamilyAlertSession,
        command: String,
        quote: String,
        kind: FamilyAlertKind,
        approvalIsCurrent: () -> Boolean,
    ): Boolean {
        fun canWrite() = approvalIsCurrent() && isNativeFamilyOwner(context, session.owner) && familyAlertQuote(command, quote)
        if (!canWrite()) return false
        return try {
            withTimeoutOrNull(8_000) {
                val db = FirebaseFirestore.getInstance()
                val link = db.collection("familyLinks").document(session.owner)
                val room = link.collection("sessions").document(session.room)
                val eventId = if (kind == FamilyAlertKind.HELP) session.helpEventId else session.riskEventId
                val event = room.collection("alerts").document(eventId)
                db.runTransaction { tx ->
                    val current = tx.get(link).familyLink()
                    if (current == null || current.room != session.room || current.guardian != session.guardian ||
                        current.guardian == session.owner || !canWrite()
                    ) {
                        return@runTransaction false
                    }
                    if (kind.requiresRiskPermission && tx.get(current.riskSharingDocument()).getBoolean("enabled") != true) {
                        return@runTransaction false
                    }
                    val existing = tx.get(event)
                    if (!canWrite()) return@runTransaction false
                    if (existing.exists()) {
                        return@runTransaction existing.familyAlertKind() == kind && existing.getString("message") == quote
                    }
                    val fields = mutableMapOf<String, Any>("message" to quote, "at" to FieldValue.serverTimestamp())
                    if (kind == FamilyAlertKind.HELP) {
                        tx.set(room.collection("membership").document("guardian"), mapOf("guardian" to current.guardian))
                        fields["kind"] = "help"
                    }
                    tx.set(event, fields)
                    true
                }.await()
            } ?: false
        } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { false }
    }
}
