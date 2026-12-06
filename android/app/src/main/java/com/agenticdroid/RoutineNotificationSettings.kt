package com.agenticdroid

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect

internal const val ROUTINE_CHANNEL = "routines"
internal const val FAMILY_ALERT_CHANNEL = "family-alerts"

internal enum class RoutineNotificationStatus(val description: String) {
    ENABLED("Açık."),
    PERMISSION_REQUIRED("Bildirim izni kapalı."),
    APP_DISABLED("Yaren bildirimleri kapalı."),
    CHANNEL_DISABLED("Rutin bildirimleri Android ayarlarında kapalı."),
}

internal fun routineNotificationStatus(context: Context, channelId: String = ROUTINE_CHANNEL): RoutineNotificationStatus {
    if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
        return RoutineNotificationStatus.PERMISSION_REQUIRED
    }
    val manager = context.getSystemService(NotificationManager::class.java)
    return when {
        !manager.areNotificationsEnabled() -> RoutineNotificationStatus.APP_DISABLED
        manager.getNotificationChannel(channelId)?.importance == NotificationManager.IMPORTANCE_NONE ->
            RoutineNotificationStatus.CHANNEL_DISABLED
        else -> RoutineNotificationStatus.ENABLED
    }
}

@Composable
internal fun rememberRoutineNotificationStatus(
    context: Context,
    channelId: String = ROUTINE_CHANNEL,
): MutableState<RoutineNotificationStatus> {
    val status = remember(context, channelId) { mutableStateOf(routineNotificationStatus(context, channelId)) }
    LifecycleResumeEffect(context, channelId) {
        status.value = routineNotificationStatus(context, channelId)
        onPauseOrDispose { }
    }
    return status
}

internal fun openRoutineNotificationSettings(context: Context, channelId: String = ROUTINE_CHANNEL) {
    val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel(channelId)
    val intent = when (routineNotificationStatus(context, channelId)) {
        RoutineNotificationStatus.CHANNEL_DISABLED, RoutineNotificationStatus.ENABLED ->
            if (channel != null) {
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, channelId)
            } else {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            }
        else -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
    }.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    if (context !is Activity) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        runCatching { context.startActivity(fallback) }
    }
}

@Composable
internal fun EnableRoutineNotifications() = EnableNotifications(ROUTINE_CHANNEL, "Rutin bildirimlerini aç")

@Composable
internal fun EnableFamilyAlertNotifications() = EnableNotifications(FAMILY_ALERT_CHANNEL, "Aile uyarısı bildirimlerini aç")

@Composable
private fun EnableNotifications(channelId: String, label: String) {
    val context = LocalContext.current
    val status = rememberRoutineNotificationStatus(context, channelId)
    if (status.value == RoutineNotificationStatus.ENABLED) return
    val activity = LocalActivity.current
    val preferences = remember(context) { context.getSharedPreferences("routine-notification-permission", Context.MODE_PRIVATE) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        status.value = routineNotificationStatus(context, channelId)
        if (granted) RoutinePushRegistration.request(context.applicationContext)
    }
    TextButton(onClick = {
        val canRequestPermission = !preferences.getBoolean("requested", false) ||
            activity?.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) == true
        if (status.value == RoutineNotificationStatus.PERMISSION_REQUIRED && canRequestPermission) {
            preferences.edit().putBoolean("requested", true).apply()
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            openRoutineNotificationSettings(context, channelId)
        }
    }) { Text(label) }
}
