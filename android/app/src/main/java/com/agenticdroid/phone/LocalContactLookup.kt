package com.agenticdroid.phone

import android.Manifest.permission.READ_CONTACTS
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.os.CancellationSignal
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Directory
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.util.Locale
import kotlin.coroutines.resume

internal suspend fun matchesLocalContact(
    context: Context,
    displayName: String,
    appAddress: String,
    originalCommand: String,
    draft: String,
): Boolean = lookupLocalContact(context, displayName, originalCommand, draft) { rows, countryIso ->
    val phone = fullPhoneNumber(appAddress, countryIso) ?: return@lookupLocalContact false
    rows.any { row ->
        if (!row.matchesIdentity) return@lookupLocalContact false
        val stored = if (row.normalized != null) row.normalized.takeIf(E164_NUMBER::matches)
            else row.raw?.let { fullPhoneNumber(it, countryIso) }
        stored == phone
    }
} == true

internal sealed interface LocalContactResolution {
    val status: String

    data class Unique(val displayName: String, val lookupKey: String, val number: String) : LocalContactResolution {
        override val status = "unique"
        override fun toString() = "LocalContactResolution.Unique"
    }

    enum class Failure(override val status: String) : LocalContactResolution {
        PERMISSION_REQUIRED("permission_required"),
        NOT_FOUND("not_found"),
        AMBIGUOUS("ambiguous"),
        MULTIPLE_NUMBERS("multiple_numbers"),
        NO_NUMBER("no_number"),
        UNAVAILABLE("unavailable"),
        QUERY_NOT_GROUNDED("query_not_grounded"),
    }
}

internal suspend fun resolveLocalContact(
    context: Context, query: String, userInputs: List<String>,
): LocalContactResolution {
    val mention = groundedContactMention(query, userInputs)
        ?: return LocalContactResolution.Failure.QUERY_NOT_GROUNDED
    if (!context.canReadContacts()) return LocalContactResolution.Failure.PERMISSION_REQUIRED

    return withContactCancellation { signal ->
        val resolver = context.contentResolver
        val resolution = resolver.withLocalContacts(signal) { contacts ->
            selectLocalContact(query, contacts, mention) { contact ->
                resolver.query(
                    Phone.CONTENT_URI, arrayOf(DISPLAY_NAME, LOOKUP_KEY, Phone.NORMALIZED_NUMBER, Phone.NUMBER),
                    "$LOOKUP_KEY = ?", arrayOf(contact.lookupKey), null, signal,
                )?.use { rows ->
                    val countryIso = context.contactCountryIso()
                    val numbers = rows.numberRows(contact.lookupKey, canonicalIdentity(contact.displayName), signal)
                    resolveContactNumber(contact, numbers) { fullPhoneNumber(it, countryIso) }
                } ?: LocalContactResolution.Failure.UNAVAILABLE
            }
        }
        if (context.canReadContacts()) resolution else LocalContactResolution.Failure.PERMISSION_REQUIRED
    } ?: if (context.canReadContacts()) LocalContactResolution.Failure.UNAVAILABLE
        else LocalContactResolution.Failure.PERMISSION_REQUIRED
}

internal fun groundedContactMention(query: String, userInputs: List<String>): String? {
    val name = query.trim()
    if (name.length !in 2..100 || name.count(Char::isLetter) < 2 ||
        !CONTACT_QUERY.matches(name) || isFullIdentifier(name) || hasUnsafeContactText(query, false)
    ) return null
    val input = userInputs.lastOrNull()?.takeUnless { hasUnsafeContactText(it, true) } ?: return null
    val unquoted = QUOTED_CONTACT_TEXT.replace(input, " \n ")
    // Preserve punctuation as a boundary. In particular, a Turkish suffix after an apostrophe
    // is outside the name, and a phrase cannot bridge a removed quotation.
    val normalized = foldContactName(unquoted).replace(CONTACT_SPACES, " ")
    val foldedQuery = foldContactName(name).replace(CONTACT_SPACES, " ")
    if (normalized.containsContactMention(foldedQuery)) return foldedQuery
    // Speech recognition can omit the apostrophe before the Turkish accusative ending.
    val inflected = foldedQuery + foldContactName(turkishAccusativeSuffix(name) ?: return null)
    return inflected.takeIf(normalized::containsContactMention)
}

private fun String.containsContactMention(name: String): Boolean {
    val phrase = Regex.escape(name)
    return Regex("""(?<![\p{L}\p{M}\p{N}_@])$phrase(?![\p{L}\p{M}\p{N}_@])""").containsMatchIn(this)
}

private fun turkishAccusativeSuffix(name: String): String? {
    val word = name.trimEnd { !it.isLetter() }.takeLastWhile { it.isLetter() }.lowercase(TURKISH)
    val vowel = word.lastOrNull { it in TURKISH_VOWELS } ?: return null
    val suffix = when (vowel) {
        'a', 'ı', 'â' -> "ı"
        'o', 'u', 'û' -> "u"
        'ö', 'ü' -> "ü"
        else -> "i"
    }
    return if (word.last() in TURKISH_VOWELS) "y$suffix" else suffix
}

internal data class LocalContactRow(val displayName: String, val lookupKey: String)

internal fun selectLocalContact(
    query: String, rows: Sequence<LocalContactRow>, mention: String = query,
    readNumber: (LocalContactRow) -> LocalContactResolution,
): LocalContactResolution {
    val queryTokens = contactNameTokens(query)
    if (queryTokens.isEmpty()) return LocalContactResolution.Failure.QUERY_NOT_GROUNDED
    val spokenTokens = contactNameTokens(mention)
    var candidate: LocalContactRow? = null
    var competingLiteral = false
    for (row in rows) {
        if (hasUnsafeContactText(row.displayName, false)) continue
        // An ending-free name and a distinct stored name matching the full transcript are competing targets.
        val prefix = contactNameTokens(row.displayName).take(queryTokens.size)
        if (prefix != queryTokens) {
            competingLiteral = competingLiteral || prefix == spokenTokens
            continue
        }
        if (row.lookupKey.isBlank()) return LocalContactResolution.Failure.UNAVAILABLE
        if (candidate != null && candidate.lookupKey != row.lookupKey) return LocalContactResolution.Failure.AMBIGUOUS
        if (candidate != null && canonicalIdentity(candidate.displayName) != canonicalIdentity(row.displayName)) {
            return LocalContactResolution.Failure.UNAVAILABLE
        }
        candidate = row
    }
    if (candidate == null) return LocalContactResolution.Failure.NOT_FOUND
    if (competingLiteral) return LocalContactResolution.Failure.AMBIGUOUS
    return readNumber(candidate)
}

internal fun resolveContactNumber(
    contact: LocalContactRow, rows: Sequence<ContactNumberRow>, normalize: (String) -> String?,
): LocalContactResolution {
    val numbers = mutableSetOf<String>()
    var missingNumber = false
    for (row in rows) {
        if (!row.matchesIdentity) return LocalContactResolution.Failure.UNAVAILABLE
        if (row.raw.isNullOrBlank() && row.normalized == null) {
            missingNumber = true
            continue
        }
        val number = verifiedContactNumber(row, normalize) ?: return LocalContactResolution.Failure.UNAVAILABLE
        numbers.add(number)
        if (numbers.size > 1) return LocalContactResolution.Failure.MULTIPLE_NUMBERS
    }
    val number = numbers.singleOrNull() ?: return LocalContactResolution.Failure.NO_NUMBER
    if (missingNumber) return LocalContactResolution.Failure.UNAVAILABLE
    return LocalContactResolution.Unique(contact.displayName, contact.lookupKey, number)
}

internal data class ContactNumberRow(val matchesIdentity: Boolean, val raw: String?, val normalized: String?)

private fun verifiedContactNumber(row: ContactNumberRow, normalize: (String) -> String?): String? {
    if (!row.matchesIdentity) return null
    val number = row.raw?.let(normalize)?.takeIf(E164_NUMBER::matches) ?: return null
    return number.takeIf { row.normalized == null || row.normalized == it }
}

private suspend fun <T> lookupLocalContact(
    context: Context, displayName: String, originalCommand: String, draft: String,
    read: (Sequence<ContactNumberRow>, String) -> T?,
): T? {
    if (!context.canReadContacts() || !requestedRecipient(displayName, originalCommand, draft)) return null

    return withContactCancellation { signal ->
        val countryIso = context.contactCountryIso()
        val resolver = context.contentResolver
        resolver.uniqueLookupKey(displayName, signal)?.let { key ->
            resolver.query(
                Phone.CONTENT_URI, arrayOf(DISPLAY_NAME, LOOKUP_KEY, Phone.NORMALIZED_NUMBER, Phone.NUMBER),
                "$LOOKUP_KEY = ?", arrayOf(key), null, signal,
            )?.use { contacts ->
                read(contacts.numberRows(key, canonicalIdentity(displayName), signal), countryIso)
            }
        }?.takeIf { context.canReadContacts() }
    }
}

private fun Context.canReadContacts(): Boolean = checkSelfPermission(READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

private fun Context.contactCountryIso(): String {
    val country = if (packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION)) {
        getSystemService(TelephonyManager::class.java)?.simCountryIso.orEmpty()
    } else ""
    return country.uppercase(Locale.ROOT).ifEmpty { "ZZ" }
}

private suspend fun <T> withContactCancellation(read: (CancellationSignal) -> T?): T? = withContext(Dispatchers.IO) {
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        val result = try {
            read(signal)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            null
        }
        continuation.resume(result)
    }
}

private fun ContentResolver.withLocalContacts(
    signal: CancellationSignal, read: (Sequence<LocalContactRow>) -> LocalContactResolution,
): LocalContactResolution {
    fun openDirectory(directory: Long): Cursor? {
        val uri = Contacts.CONTENT_URI.buildUpon()
            .appendQueryParameter(ContactsContract.DIRECTORY_PARAM_KEY, directory.toString())
            .build()
        return query(uri, arrayOf(DISPLAY_NAME, LOOKUP_KEY), null, null, null, signal)
    }
    return openDirectory(Directory.DEFAULT)?.use { visible ->
        openDirectory(Directory.LOCAL_INVISIBLE)?.use { invisible ->
            read(visible.contactRows(signal) + invisible.contactRows(signal))
        }
    } ?: LocalContactResolution.Failure.UNAVAILABLE
}

private fun Cursor.contactRows(signal: CancellationSignal) = sequence {
    while (moveToNext()) {
        signal.throwIfCanceled()
        val label = getString(0) ?: continue
        yield(LocalContactRow(label, getString(1).orEmpty()))
    }
}

private fun ContentResolver.uniqueLookupKey(displayName: String, signal: CancellationSignal): String? {
    val name = canonicalIdentity(displayName)
    // Check names before reading phone rows so a same-name contact without a number still counts.
    var matchedKey: String? = null
    for (directory in LOCAL_DIRECTORIES) {
        val filter = Contacts.CONTENT_FILTER_URI.buildUpon()
            .appendPath(displayName.trim())
            .appendQueryParameter(ContactsContract.DIRECTORY_PARAM_KEY, directory.toString())
            .build()
        val matches = query(filter, arrayOf(DISPLAY_NAME, LOOKUP_KEY), null, null, null, signal) ?: return null
        matches.use { contacts ->
            while (contacts.moveToNext()) {
                signal.throwIfCanceled()
                val label = contacts.getString(0) ?: continue
                if (hasHiddenControls(label, false) || canonicalIdentity(label) != name) continue
                val key = contacts.getString(1)?.takeIf(String::isNotBlank) ?: return null
                if (matchedKey != null && matchedKey != key) return null
                matchedKey = key
            }
        }
    }
    return matchedKey
}

private fun Cursor.numberRows(lookupKey: String, name: String, signal: CancellationSignal) = sequence {
    while (moveToNext()) {
        signal.throwIfCanceled()
        val label = getString(0)
        val matches = label != null && !hasHiddenControls(label, false) && canonicalIdentity(label) == name &&
            getString(1) == lookupKey
        yield(ContactNumberRow(matches, getString(3), getString(2)?.takeIf(String::isNotBlank)))
    }
}

private fun fullPhoneNumber(value: String, countryIso: String): String? {
    val number = value.replace(SPACE_SEPARATOR, " ").trim()
    if (hasHiddenControls(value, false) || !PHONE_NUMBER.matches(number) || number.count { it in '0'..'9' } !in 8..15) {
        return null
    }
    return PhoneNumberUtils.formatNumberToE164(number, countryIso)?.takeIf(E164_NUMBER::matches)
}

private fun hasUnsafeContactText(value: String, allowMultiline: Boolean): Boolean =
    hasHiddenControls(value, allowMultiline) || value.codePoints().anyMatch { Character.getType(it) == Character.FORMAT.toInt() }

internal fun foldContactName(value: String): String =
    CONTACT_MARKS.replace(Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD), "")
        .replace('ı', 'i').replace('’', '\'')

private fun contactNameTokens(value: String): List<String> =
    CONTACT_TOKEN.findAll(foldContactName(value)).map(MatchResult::value).toList()

private const val DISPLAY_NAME = Contacts.DISPLAY_NAME_PRIMARY
private const val LOOKUP_KEY = Contacts.LOOKUP_KEY
private val LOCAL_DIRECTORIES = longArrayOf(Directory.DEFAULT, Directory.LOCAL_INVISIBLE)
private val SPACE_SEPARATOR = Regex("""\p{Zs}""")
private val PHONE_NUMBER = Regex("""\+?[0-9(). -]{8,30}""")
private val E164_NUMBER = Regex("""\+[1-9][0-9]{7,14}""")
private val CONTACT_MARKS = Regex("""\p{M}+""")
private val CONTACT_TOKEN = Regex("""[\p{L}\p{N}]+(?:'[\p{L}\p{N}]+)*""")
private val TURKISH = Locale.forLanguageTag("tr")
private const val TURKISH_VOWELS = "aıeioöuüâîû"
private val CONTACT_QUERY = Regex("""[\p{L}\p{M}\p{N}.'’\p{Pd}\p{Zs}]+""")
private val CONTACT_SPACES = Regex("""\p{Zs}+""")
private val QUOTED_CONTACT_TEXT = Regex(
    """"[^"\n]*"|“[^”\n]*”|‘[^’\n]*’|(?<![\p{L}\p{N}])'[^'\n]*'(?![\p{L}\p{N}])""",
)
