package com.agenticdroid.ui.theme

import android.app.UiModeManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext

internal enum class YarenThemeChoice { Auto, Cep, Gece, Kontrast }

internal val LocalYarenPalette = staticCompositionLocalOf { CepPalette }
internal val LocalYarenThemeChoice = staticCompositionLocalOf { YarenThemeChoice.Auto }
internal val LocalReducedMotion = staticCompositionLocalOf { false }

internal object YarenColors {
    val current: YarenPalette
        @Composable @ReadOnlyComposable get() = LocalYarenPalette.current
}

@Composable
internal fun YarenTheme(
    choice: YarenThemeChoice = LocalYarenThemeChoice.current,
    assistantSurface: Boolean = false,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val uiMode = remember(context) { context.getSystemService(UiModeManager::class.java) }
    val resolver = context.contentResolver
    fun motionOff() = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    var reducedMotion by remember(context) { mutableStateOf(motionOff()) }
    var contrast by remember(context) { mutableFloatStateOf(uiMode?.contrast ?: 0f) }
    DisposableEffect(context) {
        val changes = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { reducedMotion = motionOff() }
        }
        val listener = UiModeManager.ContrastChangeListener { contrast = it }
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, changes)
        uiMode?.addContrastChangeListener(context.mainExecutor, listener)
        onDispose {
            resolver.unregisterContentObserver(changes)
            uiMode?.removeContrastChangeListener(listener)
        }
    }
    val chosen = when (choice) {
        YarenThemeChoice.Auto -> if (contrast >= .5f) KontrastPalette else CepPalette
        YarenThemeChoice.Cep -> CepPalette
        YarenThemeChoice.Gece -> CepGecePalette
        YarenThemeChoice.Kontrast -> KontrastPalette
    }
    val palette = when {
        !assistantSurface || chosen == KontrastPalette -> chosen
        chosen.dark -> AssistantNightPalette
        else -> AssistantDayPalette
    }
    val scheme = remember(palette) {
        val base = if (palette.dark) darkColorScheme() else lightColorScheme()
        base.copy(
            primary = palette.accent, onPrimary = palette.onAccent,
            primaryContainer = palette.accentSoft, onPrimaryContainer = palette.text,
            secondary = palette.text, onSecondary = palette.panel,
            secondaryContainer = palette.card, onSecondaryContainer = palette.text,
            surfaceTint = palette.panel, background = palette.canvas, onBackground = palette.text,
            surface = palette.panel, onSurface = palette.text, surfaceVariant = palette.card,
            surfaceContainer = palette.panel, surfaceContainerHigh = palette.card, surfaceContainerHighest = palette.card,
            onSurfaceVariant = palette.muted, outline = palette.muted, outlineVariant = palette.outline,
            error = palette.danger, onError = palette.onDanger,
        )
    }
    MaterialTheme(colorScheme = scheme, typography = YarenTypography) {
        CompositionLocalProvider(
            LocalYarenPalette provides palette, LocalYarenThemeChoice provides choice,
            LocalReducedMotion provides reducedMotion, LocalContentColor provides palette.text,
        ) {
            ProvideTextStyle(MaterialTheme.typography.bodyLarge, content)
        }
    }
}
