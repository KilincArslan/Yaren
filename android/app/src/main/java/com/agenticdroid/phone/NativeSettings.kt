package com.agenticdroid.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.provider.Settings
import androidx.annotation.MainThread
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

internal object NativeSettings {
    private val mediaAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
    private val brightnessSteps = SettingSteps(1, 255)

    @MainThread
    fun execute(context: Context, args: JSONObject, canWrite: () -> Boolean): JSONObject {
        val fields = args.keys().asSequence().associateWith { key ->
            args.opt(key).takeUnless { it === JSONObject.NULL }
        }
        val request = SettingRequest.parse(fields) ?: return outcome("invalid_arguments")
        val setting = request.setting
        val before = read(context, setting) ?: return outcome("unsupported", setting)
        val value = request.value ?: return outcome("read", setting, before, before)
        val target = before.steps?.toNative(value)?.toDouble() ?: closestFontScale(value)
        val writeBlock = before.writeBlock
        if (writeBlock != null) return outcome(writeBlock, setting, before, target = target)
        if (before.native == target) return outcome("already_at_value", setting, before, before, target)
        if (!hasWritePermission(context, setting)) return outcome("permission_required", setting, before, target = target)
        val current = read(context, setting)
        if (current != before) return outcome(current?.writeBlock ?: "state_changed", setting, before, current, target)
        if (!canWrite()) return outcome("cancelled", setting, before, target = target)

        val accepted = try {
            when (setting) {
                NativeSetting.FONT_SCALE -> Settings.System.putFloat(
                    context.contentResolver, Settings.System.FONT_SCALE, target.toFloat(),
                )
                NativeSetting.BRIGHTNESS -> Settings.System.putInt(
                    context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, target.toInt(),
                )
                NativeSetting.MEDIA_VOLUME -> {
                    val audio = context.getSystemService(AudioManager::class.java)
                    audio?.setStreamVolume(AudioManager.STREAM_MUSIC, target.toInt(), 0)
                    audio != null
                }
            }
        } catch (_: RuntimeException) {
            false
        }
        val after = read(context, setting)
        val reason = when {
            !accepted -> "write_failed"
            after == null || !before.verifiesChangeTo(after, target) -> "verification_failed"
            else -> "verified_changed"
        }
        return outcome(reason, setting, before, after, target).put("attempted", true)
    }

    private fun hasWritePermission(context: Context, setting: NativeSetting): Boolean = try {
        if (setting == NativeSetting.MEDIA_VOLUME) {
            context.checkSelfPermission(Manifest.permission.MODIFY_AUDIO_SETTINGS) == PackageManager.PERMISSION_GRANTED
        } else {
            Settings.System.canWrite(context)
        }
    } catch (_: RuntimeException) {
        false
    }

    private fun read(context: Context, setting: NativeSetting): SettingSample? {
        val resolver = context.contentResolver
        return try {
            when (setting) {
                NativeSetting.FONT_SCALE -> {
                    val scale = Settings.System.getFloat(
                        resolver, Settings.System.FONT_SCALE, context.resources.configuration.fontScale,
                    )
                    scale.takeIf { it.isFinite() && it > 0f }?.let { SettingSample(it.toString().toDouble()) }
                }
                NativeSetting.BRIGHTNESS -> {
                    val value = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, -1)
                    val mode = when (Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, -1)) {
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL -> "manual"
                        Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC -> "adaptive"
                        else -> "unknown"
                    }
                    val blocker = when (mode) {
                        "manual" -> null
                        "adaptive" -> "adaptive_brightness"
                        else -> "unsupported"
                    }
                    value.takeIf { it in 0..brightnessSteps.max }?.let {
                        SettingSample(it.toDouble(), brightnessSteps, writeBlock = blocker, brightnessMode = mode)
                    }
                }
                NativeSetting.MEDIA_VOLUME -> readMediaVolume(context)
            }
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun readMediaVolume(context: Context): SettingSample? {
        val audio = context.getSystemService(AudioManager::class.java) ?: return null
        val stream = AudioManager.STREAM_MUSIC
        val min = audio.getStreamMinVolume(stream)
        val max = audio.getStreamMaxVolume(stream)
        val current = audio.getStreamVolume(stream)
        if (min < 0 || max <= min || current !in 0..max) return null
        val route = audio.getAudioDevicesForAttributes(mediaAttributes).map { it.id }.sorted()
        val blocker = when {
            audio.isVolumeFixed -> "fixed_volume"
            route.isEmpty() -> "unsupported"
            else -> null
        }
        return SettingSample(current.toDouble(), SettingSteps(min, max), writeBlock = blocker, route = route)
    }

    private fun outcome(
        reason: String,
        setting: NativeSetting? = null,
        before: SettingSample? = null,
        after: SettingSample? = null,
        target: Double? = null,
    ): JSONObject = JSONObject()
        .put("ok", reason in setOf("read", "already_at_value", "verified_changed"))
        .put("reason", reason)
        .put("setting", setting?.id ?: JSONObject.NULL)
        .put("unit", setting?.unit ?: JSONObject.NULL)
        .put("source", setting?.source ?: JSONObject.NULL)
        .put("min", setting?.minimum ?: JSONObject.NULL)
        .put("max", setting?.maximum ?: JSONObject.NULL)
        .put("before", before?.value ?: JSONObject.NULL)
        .put("after", after?.value ?: JSONObject.NULL)
        .put("effectiveTarget", target?.let { before?.steps?.toPercent(it) ?: it } ?: JSONObject.NULL)
        .put("verifiedChanged", reason == "verified_changed")
        .put("nativeMin", before?.steps?.min ?: JSONObject.NULL)
        .put("nativeMax", before?.steps?.max ?: JSONObject.NULL)
        .put("nativeBefore", before?.native ?: JSONObject.NULL)
        .put("nativeAfter", after?.native ?: JSONObject.NULL)
        .put("brightnessMode", (after ?: before)?.brightnessMode ?: JSONObject.NULL)
}

internal enum class NativeSetting(
    val id: String,
    val unit: String,
    val minimum: Double,
    val maximum: Double,
    val source: String,
) {
    FONT_SCALE("font_scale", "scale", 0.85, 2.0, "system_settings"),
    MEDIA_VOLUME("media_volume", "percent", 0.0, 100.0, "media_stream"),
    BRIGHTNESS("brightness", "percent", 0.0, 100.0, "system_settings"),
}

internal data class SettingRequest(val setting: NativeSetting, val value: Double?) {
    companion object {
        fun parse(fields: Map<String, Any?>): SettingRequest? {
            if (fields.keys.any { it != "setting" && it != "value" }) return null
            val setting = NativeSetting.entries.firstOrNull { it.id == fields["setting"] } ?: return null
            val value = fields["value"]?.let {
                (it as? Number)?.toDouble()?.takeIf { number -> number in setting.minimum..setting.maximum }
                    ?: return null
            }
            return SettingRequest(setting, value)
        }
    }
}

internal data class SettingSteps(val min: Int, val max: Int) {
    fun toNative(percent: Double): Int = min + ((max - min) * percent / 100).roundToInt()

    fun toPercent(native: Double): Double = (100 * (native - min) / (max - min)).coerceIn(0.0, 100.0)
}

internal data class SettingSample(
    val native: Double,
    val steps: SettingSteps? = null,
    val writeBlock: String? = null,
    val brightnessMode: String? = null,
    val route: List<Int>? = null,
) {
    val value = steps?.toPercent(native) ?: native

    fun verifiesChangeTo(after: SettingSample, target: Double): Boolean =
        native != after.native && after.native == target && steps == after.steps &&
            brightnessMode == after.brightnessMode && route == after.route && after.writeBlock == null
}

// Android's baseline accessibility settings steps. The device's current value is read independently.
private val fontScales = listOf(0.85, 1.0, 1.15, 1.30, 1.50, 1.80, 2.0)

internal fun closestFontScale(scale: Double): Double = fontScales.minBy { abs(it - scale) }
