package com.agenticdroid.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable

/**
 * Hareket belirteçleri. Tüm animasyonlar buradaki yaylardan, sürelerden ve eğrilerden türer.
 * Azaltılmış hareket (animasyon ölçeği 0) için [motionSpec] kullanın.
 */
internal object Motion {
    /** Alt öğelerin kademeli girişinde adım aralığı. */
    const val StaggerStepMillis = 70
    const val ShortMillis = 150
    const val MediumMillis = 300
    const val LongMillis = 520

    /** Standart ve vurgulu eğriler (Material 3 hareket eğrileriyle uyumlu). */
    val Standard = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

    /** Basma geri bildirimi, küçük geçişler. */
    fun <T> snappy(visibilityThreshold: T? = null): SpringSpec<T> = spring(0.6f, 800f, visibilityThreshold)

    /** Yaren'in yüz ve poz geçişleri: hafif aşım, yaklaşık 380 ms'de oturur. */
    fun <T> bouncy(visibilityThreshold: T? = null): SpringSpec<T> = spring(0.5f, 400f, visibilityThreshold)

    /** Yerleşim, panel girişi ve boyut değişimleri. */
    fun <T> gentle(visibilityThreshold: T? = null): SpringSpec<T> = spring(0.9f, 200f, visibilityThreshold)
}

/** Azaltılmış harekette anında geçen, aksi halde [spec] kullanan animasyon belirtimi. */
@Composable
internal fun <T> motionSpec(spec: FiniteAnimationSpec<T>): FiniteAnimationSpec<T> =
    if (LocalReducedMotion.current) snap() else spec
