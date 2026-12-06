package com.agenticdroid.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.annotation.MainThread
import androidx.annotation.RequiresPermission
import java.util.concurrent.atomic.AtomicBoolean

internal object NativeCall {
    enum class Mode { VOICE, VIDEO }
    enum class Request { DIRECT, REVIEW_DESTINATION, NOT_REQUESTED }
    enum class UnavailableReason {
        UNVERIFIED_NUMBER, UNSUPPORTED_VIDEO, PERMISSION_REQUIRED, CARRIER_UNAVAILABLE, EMERGENCY_NUMBER,
    }
    enum class Dispatch { REQUESTED, UNAVAILABLE, CANCELLED, FAILED }

    sealed interface Preparation {
        data class Ready(val target: Target) : Preparation
        data class Unavailable(val reason: UnavailableReason) : Preparation
    }

    sealed interface Target {
        val number: String
        val mode: Mode
    }

    private class VerifiedTarget(
        override val number: String,
        val telecom: TelecomManager,
        val account: PhoneAccountHandle,
        val subscriptionId: Int,
    ) : Target {
        override val mode = Mode.VOICE
        val submitted = AtomicBoolean(false)
    }

    private val ordinaryCarrierNumber = Regex("""(?:\+90|0)[2345][0-9]{9}""")
    private val spaces = Regex("""\s+""")
    private val callEnding = Regex(
        """(?:^| )(?:ara|arasana|arayin|arar misin(?:iz)?|arayabilir misin(?:iz)?|aramani istiyorum|""" +
            """(?:aramasi(?:ni)?|arama(?:yi)?|gorusme(?:yi)?) (?:yap|baslat|baslatir misin(?:iz)?|baslatabilir misin(?:iz)?))$"""
    )
    private val videoWord = Regex("""(?<!\S)(?:goruntulu|video)(?!\S)""")
    private val nameEnding = Regex("""'y?(?:[iu]|l[ae])$""")
    private val speechComma = Regex("""(?<=\p{L}),\s+(?=\p{L})""")

    private fun speechWords(text: String) = foldContactName(text).trim().trimEnd('.', '!', '?')
        .trim().replace(spaces, " ").replace(speechComma, " ")

    /** Return only the addressed target of a current, explicit request in the selected mode. */
    private fun callTarget(text: String, mode: Mode, appLabel: String?): String? {
        if (hasHiddenControls(text, allowMultiline = false)) return null
        val words = speechWords(text).removePrefix("lutfen ").removeSuffix(" lutfen")
        val ending = callEnding.find(words)
        var target = when {
            ending != null -> words.take(ending.range.first)
            words.startsWith("ara ") -> words.removePrefix("ara ")
            else -> return null
        }.trim()
        if (videoWord.containsMatchIn(target) != (mode == Mode.VIDEO)) return null
        target = videoWord.replace(target, " ")
        if (!appLabel.isNullOrBlank()) {
            val app = Regex.escape(foldContactName(appLabel).trim())
            val route = Regex("""(?<!\S)$app(?:\s+(?:uzerinden|araciligiyla|uygulamasindan)|'?\s*[dt][ae]n?)?(?!\S)""")
            target = route.replace(target, " ")
        }
        return target.trim().replace(spaces, " ").removeSuffix(" sesli").removeSuffix(" ile").trim()
    }

    /** A person can answer with a name or repeat the requested action with the full name. */
    internal fun contactChoice(answer: String, mode: Mode, appLabel: String? = null): String {
        val target = callTarget(answer, mode, appLabel) ?: speechWords(answer)
        return target.replace(nameEnding, "")
    }

    private fun matchesName(target: String, name: String) =
        Regex(Regex.escape(name) + """(?:'?y?[iu]|'?y?l[ae])?""").matches(target)

    /** Look up the specificity the user supplied, even if the model expanded or abbreviated the name. */
    internal fun lookupName(proposed: String, input: String, mode: Mode, appLabel: String? = null): String {
        val target = callTarget(input, mode, appLabel) ?: return proposed
        val parts = proposed.trim().split(spaces)
        for (length in parts.size downTo 1) {
            val prefix = parts.take(length).joinToString(" ")
            if (matchesName(target, speechWords(prefix)) && groundedContactMention(prefix, listOf(input)) != null) {
                return prefix
            }
        }
        val spoken = target.replace(nameEnding, "")
        return if (spoken.startsWith(speechWords(proposed) + " ") && groundedContactMention(spoken, listOf(input)) != null)
            spoken else proposed
    }

    /** The command must bind the target before the destination's tariff can require a separate review. */
    internal fun assessRequest(
        command: String, name: String, number: String, destination: String, mode: Mode = Mode.VOICE,
        appLabel: String? = null, clarification: String? = null,
    ): Request {
        val target = callTarget(command, mode, appLabel) ?: return Request.NOT_REQUESTED
        val requestedName = speechWords(name)
        val bound: Boolean
        if (number.isNotBlank()) {
            val digits = normalizeDialNumber(number) ?: return Request.NOT_REQUESTED
            if (digits != normalizeDialNumber(destination)) return Request.NOT_REQUESTED
            val literalTarget = normalizeDialNumber(target) == digits && literalCallNumber(target, number) != null
            bound = if (clarification == null) literalTarget else
                normalizeDialNumber(clarification.trim()) == digits &&
                    (literalTarget || requestedName.isNotBlank() && matchesName(target, requestedName))
        } else {
            if (requestedName.isBlank()) return Request.NOT_REQUESTED
            bound = if (clarification == null) matchesName(target, requestedName) else {
                if (hasHiddenControls(clarification, allowMultiline = false)) return Request.NOT_REQUESTED
                val selection = contactChoice(clarification, mode, appLabel)
                val parts = requestedName.split(' ')
                matchesName(selection, requestedName) &&
                    (target in setOf("", "birini", "bir kisiyi") ||
                        parts.indices.any { matchesName(target, parts.take(it + 1).joinToString(" ")) })
            }
        }
        if (!bound) return Request.NOT_REQUESTED
        return if (appLabel == null && !ordinaryCarrierNumber.matches(destination)) Request.REVIEW_DESTINATION
            else Request.DIRECT
    }

    internal fun isDirectRequest(
        command: String, name: String, number: String, destination: String, mode: Mode = Mode.VOICE,
        appLabel: String? = null, clarification: String? = null,
    ) = assessRequest(command, name, number, destination, mode, appLabel, clarification) == Request.DIRECT

    @MainThread
    fun prepare(context: Context, command: String, number: String, mode: Mode): Preparation {
        // Android can downgrade a video request to audio after dispatch.
        if (mode == Mode.VIDEO) return Preparation.Unavailable(UnavailableReason.UNSUPPORTED_VIDEO)
        val verifiedNumber = literalCallNumber(command, number)
            ?: return Preparation.Unavailable(UnavailableReason.UNVERIFIED_NUMBER)
        return verifyCarrier(context, verifiedNumber)
    }

    // The caller has matched this whole number against a unique local contact and the current command.
    @MainThread
    fun prepareVerifiedLocalContact(context: Context, number: String): Preparation =
        if (number.startsWith("+") && normalizeDialNumber(number) == number) verifyCarrier(context, number)
        else Preparation.Unavailable(UnavailableReason.UNVERIFIED_NUMBER)

    @MainThread
    fun place(context: Context, target: Target, canDispatch: () -> Boolean): Dispatch {
        val approved = target as? VerifiedTarget ?: return Dispatch.UNAVAILABLE
        if (approved.submitted.get()) return Dispatch.CANCELLED
        val refreshed = (verifyCarrier(context, approved.number) as? Preparation.Ready)?.target as? VerifiedTarget
            ?: return Dispatch.UNAVAILABLE
        if (approved.account != refreshed.account || approved.subscriptionId != refreshed.subscriptionId) {
            return Dispatch.UNAVAILABLE
        }
        val address = Uri.fromParts(PhoneAccount.SCHEME_TEL, approved.number, null)
        val extras = Bundle().apply {
            putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, approved.account)
            putInt(TelecomManager.EXTRA_START_CALL_WITH_VIDEO_STATE, VideoProfile.STATE_AUDIO_ONLY)
        }
        if (context.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            return Dispatch.UNAVAILABLE
        }
        if (!canDispatch() || !approved.submitted.compareAndSet(false, true)) return Dispatch.CANCELLED
        return try {
            refreshed.telecom.placeCall(address, extras)
            Dispatch.REQUESTED
        } catch (_: RuntimeException) {
            // Telecom may have received the request before the failure reached the caller.
            Dispatch.FAILED
        }
    }

    private fun verifyCarrier(context: Context, number: String): Preparation {
        if (context.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED
        ) return Preparation.Unavailable(UnavailableReason.PERMISSION_REQUIRED)

        val packages = context.packageManager
        val unavailable = Preparation.Unavailable(UnavailableReason.CARRIER_UNAVAILABLE)
        if (!packages.hasSystemFeature(PackageManager.FEATURE_TELECOM) ||
            !packages.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING) ||
            !packages.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION)
        ) return unavailable

        val telecom = context.getSystemService(TelecomManager::class.java) ?: return unavailable
        val telephony = context.getSystemService(TelephonyManager::class.java) ?: return unavailable
        val subscriptions = context.getSystemService(SubscriptionManager::class.java) ?: return unavailable
        return try {
            if (telephony.isEmergencyNumber(number) || telephony.isEmergencyNumber(number.removePrefix("+"))) {
                Preparation.Unavailable(UnavailableReason.EMERGENCY_NUMBER)
            } else {
                findVoiceTarget(number, telecom, telephony, subscriptions)?.let { Preparation.Ready(it) } ?: unavailable
            }
        } catch (_: SecurityException) {
            Preparation.Unavailable(UnavailableReason.PERMISSION_REQUIRED)
        } catch (_: RuntimeException) {
            unavailable
        }
    }

    @RequiresPermission(Manifest.permission.READ_PHONE_STATE)
    private fun findVoiceTarget(
        number: String,
        telecom: TelecomManager,
        telephony: TelephonyManager,
        subscriptions: SubscriptionManager,
    ): VerifiedTarget? {
        val account = telecom.getDefaultOutgoingPhoneAccount(PhoneAccount.SCHEME_TEL) ?: return null
        val subscription = SubscriptionManager.getDefaultVoiceSubscriptionId()
        if (!SubscriptionManager.isValidSubscriptionId(subscription) ||
            telephony.getSubscriptionId(account) != subscription ||
            !subscriptions.isActiveSubscriptionId(subscription) || telecom.isInCall
        ) return null
        // isOutgoingCallPermitted requires ownership of the account. Telecom checks whether
        // the SIM call can proceed when this app calls placeCall with CALL_PHONE.
        return VerifiedTarget(number, telecom, account, subscription)
    }
}

private val PHONE_TOKEN = Regex("""[+0-9(][+0-9().\p{Zs}-]*[0-9)]""")

internal fun literalCallNumber(command: String, number: String): String? {
    if (hasHiddenControls(command, allowMultiline = true)) return null
    val requested = normalizeDialNumber(number) ?: return null
    return requested.takeIf {
        PHONE_TOKEN.findAll(command).any { candidate ->
            val before = command.getOrNull(candidate.range.first - 1)
            val after = command.getOrNull(candidate.range.last + 1)
            val afterPunctuation = command.getOrNull(candidate.range.last + 2)
            val endsSentence = after == '.' && (afterPunctuation == null || afterPunctuation.isWhitespace())
            // Boundaries keep URIs, IDs, short-code prefixes and carrier extensions out of the match.
            (before == null || before.isWhitespace() || before in "\"'“‘[<") &&
                (after == null || after.isWhitespace() || after in "\"'”’]>!?" || endsSentence) &&
                normalizeDialNumber(candidate.value) == requested
        }
    }
}
