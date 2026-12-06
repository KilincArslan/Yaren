package com.agenticdroid.ui

import android.animation.ValueAnimator
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.SystemClock
import com.agenticdroid.R
import java.lang.ref.WeakReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

// Bloub (MIT, JÃ©rÃ©my Perret): spherical eye tangents, capsule cutouts, radial contours,
// gaze drift and blink timing. The colour field and base contour are Yaren's supplied artwork.
private const val TAU = 2 * PI
private const val DEGREES = PI / 180

private data class Eye(val w: Float, val h: Float, val tilt: Float = 0f)
private data class Pose(
    val yaw: Float, val pitch: Float, val roll: Float, val split: Float,
    val left: Eye, val right: Eye = left, val open: Float = 1f,
    val roundness: Float = 0f, val stretch: Float = 1f,
)

private val expressions = mapOf(
    YarenMood.IDLE to Pose(4f, 5f, -4f, 16f, Eye(.21f, .44f), roundness = .19f, stretch = 1.035f),
    YarenMood.LISTENING to Pose(1f, 8f, -3f, 16.5f, Eye(.24f, .49f), roundness = .23f, stretch = 1.045f),
    YarenMood.THINKING to Pose(-14f, 3f, 8f, 16.5f, Eye(.2f, .44f, -18f), Eye(.28f, .17f, 14f), roundness = .09f),
    YarenMood.ASKING to Pose(16f, -9f, -15f, 16.5f, Eye(.24f, .46f, -8f), Eye(.2f, .38f, -8f), stretch = 1.025f),
    YarenMood.HANDOFF to Pose(4f, 5f, -4f, 16f, Eye(.21f, .44f), stretch = .98f),
    YarenMood.HAPPY to Pose(5f, 9f, 0f, 17f, Eye(.27f, .17f, 14f), Eye(.27f, .17f, -14f), roundness = .12f, stretch = .96f),
    YarenMood.WORRIED to Pose(3f, -13f, 0f, 16f, Eye(.22f, .4f, -28f), Eye(.22f, .4f, 28f)),
    YarenMood.SLEEPY to Pose(6f, -9f, -3f, 16f, Eye(.24f, .36f), open = .46f, stretch = .94f),
)

private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
private fun Eye.blend(b: Eye, t: Float) = Eye(mix(w, b.w, t), mix(h, b.h, t), mix(tilt, b.tilt, t))
private fun Pose.blend(b: Pose, t: Float) = Pose(
    mix(yaw, b.yaw, t), mix(pitch, b.pitch, t), mix(roll, b.roll, t), mix(split, b.split, t),
    left.blend(b.left, t), right.blend(b.right, t), mix(open, b.open, t),
    mix(roundness, b.roundness, t), mix(stretch, b.stretch, t),
)

private val contour = floatArrayOf(
        0.9813f, 1.0055f, 1.0105f, 1.0004f, 0.9735f, 0.9290f, 0.8628f, 0.7743f,
        0.7731f, 0.7973f, 0.8203f, 0.8374f, 0.8530f, 0.8635f, 0.8682f, 0.8674f,
        0.8616f, 0.8480f, 0.8285f, 0.8066f, 0.7805f, 0.7462f, 0.7431f, 0.8269f,
        0.9041f, 0.9614f, 0.9996f, 1.0265f, 1.0390f, 1.0378f, 1.0203f, 0.9821f,
        0.9248f, 0.8487f, 0.7860f, 0.8035f, 0.8257f, 0.8343f, 0.8285f, 0.8140f,
        0.7883f, 0.7489f, 0.6959f, 0.6452f, 0.6643f, 0.7045f, 0.7450f, 0.7852f,
        0.8207f, 0.8519f, 0.8784f, 0.9002f, 0.9111f, 0.9193f, 0.9166f, 0.9076f,
        0.8943f, 0.8760f, 0.8542f, 0.8253f, 0.7942f, 0.8016f, 0.8834f, 0.9411f,
)
private val cosines = FloatArray(contour.size) { cos(TAU * it / contour.size).toFloat() }
private val sines = FloatArray(contour.size) { sin(TAU * it / contour.size).toFloat() }

private fun noise(time: Double, period: Double, seed: Double): Double {
    val p = TAU * time / period
    return .55 * sin(p + seed) + .30 * sin(2 * p + seed * 1.7 + 1.1) + .15 * sin(3 * p + seed * 2.3 + 2.4)
}

private val blinkTimes = buildList {
    var seed = 0x5eed
    fun next(): Double {
        seed += 0x6d2b79f5
        var t = (seed xor (seed ushr 15)) * (1 or seed)
        t = (t + ((t xor (t ushr 7)) * (61 or t))) xor t
        return (t xor (t ushr 14)).toUInt().toDouble() / 4294967296.0
    }
    var time = 1.4
    while (time < 900) {
        add(time)
        time += 1.9 + next() * 2.7
        if (next() < .18) {
            add(time)
            time += .24
        }
    }
}.toDoubleArray()

private fun eyelid(time: Double): Float {
    val clock = time % 900
    val hit = blinkTimes.binarySearch(clock)
    val index = if (hit >= 0) hit else - hit - 2
    if (index < 0) return 1f
    val k = (clock - blinkTimes[index]) / .18
    return when {
        k >= 1 -> 1f
        k < .45 -> (1 - k / .45).toFloat()
        else -> ((k - .45) / .55).toFloat()
    }
}

internal class YarenPainter(resources: Resources) {
    private companion object {
        // This nodpi artwork is identical across themes. The bitmap may be released with the last visible mark.
        private var cachedTexture = WeakReference<Bitmap>(null)
        @Synchronized fun texture(resources: Resources): Bitmap =
            cachedTexture.get() ?: BitmapFactory.decodeResource(resources, R.drawable.yaren_colour).also {
                cachedTexture = WeakReference(it)
            }
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        val texture = texture(resources)
        shader = BitmapShader(texture, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(Matrix().apply {
                setScale(224f / texture.width, 224f / texture.height)
                postTranslate(-112f, -112f)
            })
        }
    }
    private val path = Path()
    private val capsule = Path()
    private val tangent = Matrix()
    private val matrix = FloatArray(9).apply { this[8] = 1f }
    private val x = FloatArray(contour.size)
    private val y = FloatArray(contour.size)
    private var lastMood: YarenMood? = null
    private var previous = expressions.getValue(YarenMood.IDLE)
    private var target = previous
    private var changedAt = Double.NEGATIVE_INFINITY
    private var blinkAt = Double.NEGATIVE_INFINITY

    private fun poseAt(time: Double): Pose {
        val dt = ((time - changedAt) / .45).coerceIn(0.0, 1.0)
        return if (dt == 1.0) target else previous.blend(target, (1 - (1 - dt).pow(5)).toFloat())
    }

    fun draw(canvas: Canvas, side: Float, mood: YarenMood, time: Double, motion: Boolean) {
        if (side <= 0f) return
        if (lastMood != mood || !motion) {
            val next = expressions.getValue(mood)
            val jump = !motion || lastMood == null
            previous = if (jump) next else poseAt(time)
            target = next
            changedAt = if (jump) Double.NEGATIVE_INFINITY else time
            if (jump) blinkAt = Double.NEGATIVE_INFINITY
            else if (time - blinkAt >= .2) blinkAt = time
            lastMood = mood
        }
        val pose = poseAt(time)
        val t = if (motion) time else 0.0
        val yaw = pose.yaw + if (motion) noise(t, 11.3, .4) * 5.5 + noise(t, 3.7, 2.1) * 1.6 else 0.0
        val pitch = pose.pitch + if (motion) noise(t, 9.1, 1.3) * 4.2 + noise(t, 4.3, .7) * 1.3 else 0.0
        val roll = pose.roll + if (motion) noise(t, 13.7, 3.2) * 2.2 else 0.0
        val breath = if (motion) 1 + .005 * sin(t / 3.4 * TAU) else 1.0
        val dx = if (motion) noise(t, 7.9, 1.9) * .6 else 0.0
        val dy = if (motion) noise(t, 5.3, .3) * .7 else 0.0
        val transitionBlink = abs(((time - blinkAt) / .2).coerceIn(0.0, 1.0) * 2 - 1).toFloat()
        val lid = .06f + .94f * min(pose.open, if (motion) min(transitionBlink, eyelid(t)) else 1f)

        outline(pose.roundness)
        addEyes(yaw * DEGREES, pitch * DEGREES, roll * DEGREES, pose, lid)
        canvas.save()
        canvas.translate(side / 2, side / 2)
        canvas.scale(side / 224f, side / 224f)
        canvas.translate(dx.toFloat(), dy.toFloat())
        canvas.scale(1f / pose.stretch, pose.stretch * breath.toFloat())
        canvas.drawPath(path, paint)
        canvas.restore()
    }

    private fun outline(roundness: Float) {
        for (i in contour.indices) {
            val radius = mix(contour[i], .90f, roundness) * 100
            x[i] = cosines[i] * radius
            y[i] = sines[i] * radius
        }
        path.rewind()
        path.fillType = Path.FillType.EVEN_ODD
        path.moveTo(x[0], y[0])
        val n = contour.size
        for (i in contour.indices) {
            val before = (i + n - 1) % n
            val next = (i + 1) % n
            val after = (i + 2) % n
            path.cubicTo(
                x[i] + (x[next] - x[before]) / 6f, y[i] + (y[next] - y[before]) / 6f,
                x[next] - (x[after] - x[i]) / 6f, y[next] - (y[after] - y[i]) / 6f, x[next], y[next],
            )
        }
        path.close()
    }

    private fun addEyes(yaw: Double, pitch: Double, roll: Double, pose: Pose, lid: Float) {
        val cy = cos(yaw)
        val sy = sin(yaw)
        val cp = cos(pitch)
        val sp = sin(pitch)
        val cr = cos(roll)
        val sr = sin(roll)
        // The face and its tangent basis are projected together, keeping the far eye foreshortened.
        val fx = sy * cp
        val fy = -sp
        val rx = cy * cr + sy * sp * sr
        val ry = cp * sr
        val downX = sy * sp * cr - cy * sr
        val downY = cp * cr
        for (i in 0..1) {
            val side = if (i == 0) -1 else 1
            val eye = if (i == 0) pose.left else pose.right
            val split = side * pose.split * DEGREES
            val c = cos(split)
            val s = sin(split)
            val eyeX = fx * c + rx * s
            val eyeY = fy * c + ry * s
            val coordinate = ((atan2(eyeY, eyeX) / TAU + 1) % 1) * contour.size
            val idx = coordinate.toInt()
            val fit = mix(mix(contour[idx], contour[(idx + 1)%contour.size], (coordinate - idx).toFloat()), .90f, pose.roundness)
            val ex = rx * c - fx * s
            val ey = ry * c - fy * s
            val ct = cos(eye.tilt * DEGREES)
            val st = sin(eye.tilt * DEGREES)
            matrix[0] = (ex * ct + downX * st).toFloat()
            matrix[1] = (-ex * st + downX * ct).toFloat()
            matrix[2] = eyeX.toFloat() * fit * 100
            matrix[3] = (ey * ct + downY * st).toFloat() * lid
            matrix[4] = (-ey * st + downY * ct).toFloat() * lid
            matrix[5] = eyeY.toFloat() * fit * 100
            tangent.setValues(matrix)
            val hw = eye.w * 50
            val hh = eye.h * 50
            capsule.rewind()
            capsule.addRoundRect(-hw, -hh, hw, hh, min(hw, hh), min(hw, hh), Path.Direction.CW)
            path.addPath(capsule, tangent)
        }
    }

    fun setAlpha(alpha: Int) { paint.alpha = alpha }
    fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
}

/** Accessibility overlays are Android Views; they share the Compose painter and schedule only visible draws. */
internal class YarenMarkDrawable(resources: Resources, private val mood: YarenMood) : Drawable() {
    private val painter = YarenPainter(resources)
    private val started = SystemClock.uptimeMillis()
    private val nextFrame = Runnable { invalidateSelf() }

    override fun draw(canvas: Canvas) {
        val side = min(bounds.width(), bounds.height()).toFloat()
        val motion = isVisible && ValueAnimator.areAnimatorsEnabled()
        canvas.save()
        canvas.translate(bounds.exactCenterX() - side / 2, bounds.exactCenterY() - side / 2)
        painter.draw(canvas, side, mood, (SystemClock.uptimeMillis() - started) / 1000.0, motion)
        canvas.restore()
        unscheduleSelf(nextFrame)
        if (motion) scheduleSelf(nextFrame, SystemClock.uptimeMillis() + 33)
    }

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        if (!visible) unscheduleSelf(nextFrame)
        return super.setVisible(visible, restart)
    }
    override fun setAlpha(alpha: Int) {
        painter.setAlpha(alpha)
        invalidateSelf()
    }
    override fun setColorFilter(colorFilter: ColorFilter?) {
        painter.setColorFilter(colorFilter)
        invalidateSelf()
    }
    @Deprecated("Deprecated in Android")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
