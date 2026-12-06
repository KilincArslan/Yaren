package com.agenticdroid

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import com.agenticdroid.phone.PhoneService

internal fun screenServiceEnabled(context: Context): Boolean? {
    val service = ComponentName(context, PhoneService::class.java)
    return try {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            .orEmpty().splitToSequence(':').any { ComponentName.unflattenFromString(it) == service }
    } catch (_: SecurityException) {
        null
    }
}

/** A late first connection is usable. An observation or approval from an earlier connection never is. */
internal class TaskScreenBinding<T : Any>(private val read: () -> T?) {
    private var first = read()

    @Synchronized fun current(): T? {
        val now = read() ?: return null
        if (first == null) first = now
        return now.takeIf { it === first }
    }
}

internal enum class MissingScreen(val code: String, val guidance: String) {
    DISABLED("disabled", "Bu adım için Android’de Ayarlar → Erişilebilirlik → Yüklü uygulamalar bölümünden Yaren’i açabilirsin."),
    UNBOUND("unbound", "Ekran iznin açık, ancak Android henüz Yaren’i bağlamadı. Bağlantı dönmezse erişilebilirlik ayarlarında Yaren’i kapatıp açabilirsin."),
    RECONNECTED("reconnected", "Ekran bağlantısı yenilendi. Bu işlemi yeniden isteyebilirsin."),
    UNKNOWN("unknown", "Bu adımda ekrana bağlanamadım. Android’in erişilebilirlik ayarından Yaren’in durumuna bakabilirsin.");

    companion object {
        fun forTask(context: Context): MissingScreen {
            if (PhoneService.instance != null) return RECONNECTED
            return when (screenServiceEnabled(context)) {
                true -> UNBOUND
                false -> DISABLED
                null -> UNKNOWN
            }
        }
    }
}
