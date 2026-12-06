@file:OptIn(ExperimentalTextApi::class)

package com.agenticdroid.ui.theme

import androidx.annotation.FontRes
import androidx.compose.material3.Typography
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.agenticdroid.R

private fun variableFamily(@FontRes resource: Int): FontFamily {
    val weights = listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold, FontWeight.ExtraBold)
    return FontFamily(weights.map { weight ->
        Font(resource, weight = weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))
    })
}

internal val CepDisplayFamily = variableFamily(R.font.cep_archivo)
internal val CepBodyFamily = variableFamily(R.font.cep_dm_sans)

private fun display(size: Int, line: Int, weight: FontWeight) = TextStyle(
    fontFamily = CepDisplayFamily, fontWeight = weight, fontSize = size.sp,
    lineHeight = line.sp, letterSpacing = (-0.025f * size).sp,
)

private fun body(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
    fontFamily = CepBodyFamily, fontWeight = weight, fontSize = size.sp, lineHeight = line.sp,
)

internal val YarenTypography = Typography(
    displayLarge = display(48, 52, FontWeight.SemiBold),
    displayMedium = display(40, 45, FontWeight.SemiBold),
    displaySmall = display(34, 39, FontWeight.SemiBold),
    headlineLarge = display(34, 39, FontWeight.SemiBold),
    headlineMedium = display(29, 34, FontWeight.SemiBold),
    headlineSmall = display(24, 30, FontWeight.SemiBold),
    titleLarge = display(22, 29, FontWeight.SemiBold),
    titleMedium = body(18, 24, FontWeight.SemiBold),
    titleSmall = body(16, 22, FontWeight.SemiBold),
    bodyLarge = body(17, 25),
    bodyMedium = body(16, 23),
    bodySmall = body(14, 20),
    labelLarge = body(16, 22, FontWeight.SemiBold),
    labelMedium = body(14, 20, FontWeight.SemiBold),
    labelSmall = body(13, 18, FontWeight.Medium),
)
