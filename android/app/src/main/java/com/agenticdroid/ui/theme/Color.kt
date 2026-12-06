package com.agenticdroid.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp

@Immutable
internal class YarenPalette(
    val name: String,
    val dark: Boolean,
    val canvas: Color,
    val panel: Color,
    val text: Color,
    val muted: Color,
    val outline: Color,
    val accent: Color,
    val onAccent: Color,
    val ok: Color,
    val warn: Color,
    val danger: Color,
    val onDanger: Color,
    val bodyHi: Color = Color(0xFFDFD0EB),
    val body: Color = Color(0xFF846994),
    val bodyLo: Color = Color(0xFF543B61),
    val cheek: Color = Color(0xFFE0B8BA),
    val sprout: Color = Color(0xFF9278A2),
    val ink: Color = Color(0xFF2A2030),
) {
    val card = lerp(panel, text, if (dark) 0.08f else 0.035f)
    val accentSoft = lerp(panel, accent, if (dark) 0.16f else 0.07f)
}

internal val CepPalette = YarenPalette(
    name = "Cep", dark = false, canvas = Color.White, panel = Color.White,
    text = Color(0xFF201E20), muted = Color(0xFF605A5E), outline = Color(0xFFDBD7D5),
    accent = Color(0xFF191719), onAccent = Color.White, ok = Color(0xFF316746),
    warn = Color(0xFF8D4A1C), danger = Color(0xFFA52D36), onDanger = Color.White,
)

internal val CepGecePalette = YarenPalette(
    name = "Gece", dark = true, canvas = Color(0xFF1A191B), panel = Color(0xFF252326),
    text = Color(0xFFF7F5F4), muted = Color(0xFFD1CACE), outline = Color(0xFF575055),
    accent = Color(0xFFEEE8ED), onAccent = Color(0xFF201E20), ok = Color(0xFF9BD5AE),
    warn = Color(0xFFFFCCA7), danger = Color(0xFFFFADB1), onDanger = Color(0xFF32171B),
)

internal val AssistantDayPalette = YarenPalette(
    name = "Yaren", dark = false, canvas = Color.White, panel = Color(0xFFFAFDFF),
    text = Color(0xFF102A40), muted = Color(0xFF435F73), outline = Color(0xFFC6DCE8),
    accent = Color(0xFF075F91), onAccent = Color.White, ok = CepPalette.ok,
    warn = CepPalette.warn, danger = CepPalette.danger, onDanger = CepPalette.onDanger,
)

internal val AssistantNightPalette = YarenPalette(
    name = "Yaren gece", dark = true, canvas = Color(0xFF0A1925), panel = Color(0xFF102532),
    text = Color(0xFFEEFAFF), muted = Color(0xFFB0CAD7), outline = Color(0xFF466575),
    accent = Color(0xFF83DDFF), onAccent = Color(0xFF062B40), ok = CepGecePalette.ok,
    warn = CepGecePalette.warn, danger = CepGecePalette.danger, onDanger = CepGecePalette.onDanger,
)

internal val KontrastPalette = YarenPalette(
    name = "Yüksek kontrast", dark = true, canvas = Color.Black, panel = Color.Black,
    text = Color.White, muted = Color.White, outline = Color.White, accent = Color.White,
    onAccent = Color.Black, ok = Color(0xFFA2FFBD), warn = Color(0xFFFFE393),
    danger = Color(0xFFFFA1A8), onDanger = Color.Black,
)
