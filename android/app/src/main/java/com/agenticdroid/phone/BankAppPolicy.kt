package com.agenticdroid.phone

import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import java.text.Normalizer
import java.util.Locale

internal object BankAppPolicy {
    const val REASON = "bank_app_protected"
    const val USER_MESSAGE = "Güvenliğiniz için banka uygulamalarını açamıyorum ve bu uygulamalarda işlem yapamıyorum."

    // Android does not expose Google Play's Finance classification to installed apps.
    private val knownPackages = setOf(
        "com.akbank.android.apps.akbank_direkt", "com.denizbank.mobildeniz", "com.finansbank.mobile.cepsube",
        "com.garanti.cepsubesi", "com.pozitron.iscep", "com.tmobtech.halkbank", "com.vakifbank.mobile",
        "com.ykb.android", "com.ziraat.ziraatmobil",
    )
    private val knownNames = setOf(
        "akbank", "albaraka", "cepteteb", "denizbank", "enpara", "enpara.com", "enpara com", "fibabanka",
        "finansbank", "garanti bbva", "halkbank", "hayat finans", "hsbc", "ing mobil", "is bankasi", "iscep",
        "kuveyt turk", "kuveytturk", "mobil deniz", "mobildeniz", "odeabank", "qnb", "qnb finansbank", "teb mobil",
        "turkiye finans", "vakifbank", "vakif katilim", "yapi kredi", "ziraat bankasi", "ziraat mobil", "ziraat katilim",
    )
    private val bankingWords = Regex("""\b(?:bankacilik|banking)\b|\bbankasi (?:mobil|bireysel)\b|^bank of\b""")
    private val genericNames = setOf("banka", "bank", "bank app", "banka uygulamasi", "bankamin uygulamasi", "mobil banka")
    private val appSuffix = Regex(""" (?:mobil|mobile|bireysel)$""")
    private val launcherSuffix = Regex("""(?:[,\n]\s*\d.*|\s*\(\d[^)]*\))$""")
    private val marks = Regex("\\p{M}+")
    private val spaces = Regex("\\s+")

    fun isBankPackage(packageName: String): Boolean = packageName.lowercase(Locale.ROOT) in knownPackages

    fun isBankName(name: String): Boolean {
        val normalized = normalize(name.replace(launcherSuffix, ""))
        return normalized in genericNames || normalized in knownNames ||
            normalized.replace(appSuffix, "") in knownNames || bankingWords.containsMatchIn(normalized)
    }

    /** Null means package visibility did not allow Android to identify this foreground owner. */
    fun classify(packages: PackageManager, packageName: String): Boolean? {
        if (isBankPackage(packageName)) return true
        val app = try {
            packages.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        }
        return isBankName(app.loadLabel(packages).toString())
    }

    fun isBankApp(packages: PackageManager, packageName: String): Boolean = classify(packages, packageName) == true

    fun isBlockedIntent(packages: PackageManager, intent: Intent): Boolean {
        val explicit = intent.component?.packageName ?: intent.`package`
        if (explicit != null && isBankApp(packages, explicit)) return true

        val flags = PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
        val resolution = packages.resolveActivity(intent, flags)
        if (resolution != null && isBankActivity(packages, resolution)) return true
        if (explicit != null) return false

        val candidates = packages.queryIntentActivities(intent, flags)
        val resolved = resolution?.activityInfo
        if (resolved != null && candidates.any {
                it.activityInfo.packageName == resolved.packageName && it.activityInfo.name == resolved.name
            }) return false // A concrete non-bank default will handle the intent.

        // A resolver may choose any candidate when there is no concrete default.
        return candidates.any { isBankActivity(packages, it) }
    }

    fun isBankActivity(packages: PackageManager, route: ResolveInfo): Boolean {
        val activity = route.activityInfo ?: return false
        return isBankPackage(activity.packageName) || isBankName(route.loadLabel(packages).toString()) ||
            isBankName(activity.applicationInfo.loadLabel(packages).toString())
    }

    fun isLauncherIcon(labels: List<String>, bankAppLabels: List<String>): Boolean {
        val installedNames = bankAppLabels.map(::normalize).filter(String::isNotEmpty).toSet()
        return labels.any { candidate ->
            isBankName(candidate) || normalize(candidate.replace(launcherSuffix, "")) in installedNames
        }
    }

    private fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
        .replace(marks, "").lowercase(Locale.ROOT).replace('ı', 'i').trim().replace(spaces, " ")
}
