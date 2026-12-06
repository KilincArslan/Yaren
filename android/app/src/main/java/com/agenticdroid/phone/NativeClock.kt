package com.agenticdroid.phone

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.provider.AlarmClock
import androidx.annotation.MainThread
import java.util.concurrent.atomic.AtomicBoolean

internal object NativeClock {
    enum class Operation { ALARM, TIMER }
    enum class Dispatch { REQUESTED, UNAVAILABLE, CANCELLED, FAILED }

    sealed interface Target {
        val operation: Operation
        val displayValue: String
    }

    private data class ClockHandler(val component: ComponentName, val updatedAt: Long, val label: String)

    private class VerifiedTarget(val request: ClockRequest, val handler: ClockHandler) : Target {
        override val operation = request.operation
        override val displayValue = "${request.displayValue}\nUygulama ${handler.label}\n${handler.component.packageName}"
        val submitted = AtomicBoolean(false)
    }

    @MainThread
    fun prepare(context: Context, request: ClockRequest): Target? =
        resolveDefaultHandler(context, request)?.let { VerifiedTarget(request, it) }

    @MainThread
    fun place(context: Context, target: Target, canDispatch: () -> Boolean): Dispatch {
        val approved = target as? VerifiedTarget ?: return Dispatch.UNAVAILABLE
        if (approved.submitted.get()) return Dispatch.CANCELLED
        val request = approved.request
        if (resolveDefaultHandler(context, request) != approved.handler) return Dispatch.UNAVAILABLE
        val intent = Intent(request.action)
            .setComponent(approved.handler.component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (BankAppPolicy.isBlockedIntent(context.packageManager, intent)) return Dispatch.UNAVAILABLE
        request.label?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        when (request) {
            is ClockRequest.Alarm -> {
                intent.putExtra(AlarmClock.EXTRA_HOUR, request.hour)
                intent.putExtra(AlarmClock.EXTRA_MINUTES, request.minute)
            }
            is ClockRequest.Timer -> intent.putExtra(AlarmClock.EXTRA_LENGTH, request.seconds)
        }
        if (!canDispatch() || !approved.submitted.compareAndSet(false, true)) return Dispatch.CANCELLED
        return try {
            context.startActivity(intent)
            Dispatch.REQUESTED
        } catch (_: RuntimeException) {
            // The system may have received the request before the failure reached the caller.
            Dispatch.FAILED
        }
    }

    private fun resolveDefaultHandler(context: Context, request: ClockRequest): ClockHandler? {
        if (context.checkSelfPermission(Manifest.permission.SET_ALARM) != PackageManager.PERMISSION_GRANTED) return null
        return try {
            val packages = context.packageManager
            val intent = Intent(request.action)
            val flags = PackageManager.MATCH_DEFAULT_ONLY
            val candidates = packages.queryIntentActivities(intent, flags).mapNotNull { it.activityInfo }
                .associateBy { it.clockComponent }
            val preferred = packages.resolveActivity(intent, flags)?.activityInfo?.clockComponent
            val component = selectClockComponent(candidates.keys, preferred, ComponentName::getPackageName) {
                val showAction = when (request) {
                    is ClockRequest.Alarm -> AlarmClock.ACTION_SHOW_ALARMS
                    is ClockRequest.Timer -> AlarmClock.ACTION_SHOW_TIMERS
                }
                val showIntent = Intent(showAction)
                val show = packages.resolveActivity(showIntent, flags)?.activityInfo
                    ?: return@selectClockComponent null
                show.packageName.takeIf {
                    context.canStart(show) && packages.queryIntentActivities(showIntent, flags)
                        .any { it.activityInfo?.clockComponent == show.clockComponent }
                }
            } ?: return null
            val activity = candidates.getValue(component)
            if (!context.canStart(activity)) return null
            val packageInfo = packages.getPackageInfo(activity.packageName, PackageManager.PackageInfoFlags.of(0))
            val label = packages.getApplicationLabel(activity.applicationInfo).toString().trim().take(100)
                .takeIf { it.isNotBlank() && !hasHiddenControls(it, allowMultiline = false) }
                ?: activity.packageName
            ClockHandler(component, packageInfo.lastUpdateTime, label)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private val ActivityInfo.clockComponent get() = ComponentName(packageName, name)

    private fun Context.canStart(activity: ActivityInfo): Boolean = activity.exported && activity.enabled &&
        activity.permission?.let { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED } != true

    internal fun handlesClockActions(context: Context, appPackage: String, operation: Operation? = null): Boolean {
        val actions = when (operation) {
            Operation.ALARM -> listOf(AlarmClock.ACTION_SET_ALARM)
            Operation.TIMER -> listOf(AlarmClock.ACTION_SET_TIMER)
            null -> listOf(AlarmClock.ACTION_SET_ALARM, AlarmClock.ACTION_SET_TIMER)
        }
        return actions.any { action ->
            context.packageManager.queryIntentActivities(
                Intent(action).setPackage(appPackage), PackageManager.MATCH_DEFAULT_ONLY,
            ).any { it.activityInfo?.let { activity ->
                activity.packageName == appPackage && (operation == null || context.canStart(activity))
            } == true }
        }
    }

    private val ClockRequest.action: String
        get() = when (this) {
            is ClockRequest.Alarm -> AlarmClock.ACTION_SET_ALARM
            is ClockRequest.Timer -> AlarmClock.ACTION_SET_TIMER
        }
}

internal fun <T> selectClockComponent(
    candidates: Set<T>, preferred: T?, packageOf: (T) -> String, showClockPackage: () -> String?,
): T? {
    if (preferred != null && preferred in candidates) return preferred
    if (candidates.isEmpty()) return null
    val clockPackage = showClockPackage() ?: return null
    return candidates.singleOrNull { packageOf(it) == clockPackage }
}

internal sealed interface ClockRequest {
    val operation: NativeClock.Operation
    val label: String?
    val timeValue: String
    val displayValue: String get() = withLabel(timeValue, label)
    val spokenDispatch: String get() = when (this) {
        is Timer -> "Saat’ten $timeValue için geri sayım istedim."
        is Alarm -> "Saat’ten $timeValue için alarm istedim."
    }

    data class Alarm(val hour: Int, val minute: Int, override val label: String?) : ClockRequest {
        override val operation = NativeClock.Operation.ALARM
        override val timeValue = "${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"
    }

    data class Timer(val seconds: Int, override val label: String?) : ClockRequest {
        override val operation = NativeClock.Operation.TIMER
        override val timeValue = buildList {
            val hours = seconds / 3_600
            val minutes = seconds / 60 % 60
            val remainder = seconds % 60
            if (hours > 0) add("$hours saat")
            if (minutes > 0) add("$minutes dakika")
            if (remainder > 0) add("$remainder saniye")
        }.joinToString(" ")
    }

    companion object {
        fun parse(fields: Map<String, Any?>): ClockRequest? {
            val label = if (fields.containsKey("label")) {
                (fields["label"] as? String)?.takeIf {
                    it.isNotBlank() && it.length <= 120 && !hasHiddenControls(it, allowMultiline = false) &&
                        '\u2028' !in it && '\u2029' !in it
                } ?: return null
            } else null
            val supplied = fields.keys - setOf("action", "label")
            return when (fields["action"]) {
                "alarm" -> {
                    if (supplied != setOf("hour", "minute")) return null
                    val hour = (fields["hour"] as? Int)?.takeIf { it in 0..23 } ?: return null
                    val minute = (fields["minute"] as? Int)?.takeIf { it in 0..59 } ?: return null
                    Alarm(hour, minute, label)
                }
                "timer" -> {
                    if (supplied != setOf("seconds")) return null
                    val seconds = (fields["seconds"] as? Int)?.takeIf { it in 1..86_400 } ?: return null
                    Timer(seconds, label)
                }
                else -> null
            }
        }

        private fun withLabel(value: String, label: String?): String = if (label == null) value else "$value · “$label”"
    }
}
