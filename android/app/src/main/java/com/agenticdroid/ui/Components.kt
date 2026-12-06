package com.agenticdroid.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.agenticdroid.AssistantOutcome
import com.agenticdroid.ui.theme.LocalReducedMotion
import com.agenticdroid.ui.theme.Motion
import com.agenticdroid.ui.theme.YarenColors
import com.agenticdroid.ui.theme.motionSpec
import kotlinx.coroutines.delay

internal val PanelShape = RoundedCornerShape(28.dp)
internal val CardShape = RoundedCornerShape(24.dp)
private val ButtonShape = RoundedCornerShape(50)

// region Press feedback

/** Basılıyken 0.94'e küçülen, bırakınca yaylanarak dönen ölçek değeri. */
@Composable
internal fun rememberPressScale(source: InteractionSource, pressedScale: Float = 0.94f): State<Float> {
    val pressed by source.collectIsPressedAsState()
    return animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = motionSpec(Motion.snappy()),
        label = "press-scale",
    )
}

/** [scale] değeri yalnızca çizim aşamasında okunur; basış sırasında yeniden oluşturma yoktur. */
internal fun Modifier.scaleBy(scale: State<Float>): Modifier = graphicsLayer {
    scaleX = scale.value
    scaleY = scale.value
}

// endregion

// region Icons

internal enum class IconKind { Mic, Send, Stop, Chevron, Chat, Speaker }

@Composable
internal fun YarenIcon(kind: IconKind, tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        scale(size.width / 24f, Offset.Zero) { drawIcon(kind, tint) }
    }
}

private fun DrawScope.drawIcon(kind: IconKind, tint: Color) {
    val stroke = Stroke(width = 2f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    when (kind) {
        IconKind.Mic -> {
            drawRoundRect(tint, Offset(9f, 2.5f), Size(6f, 12.5f), CornerRadius(3f, 3f))
            drawArc(tint, 0f, 180f, false, Offset(5.5f, 5.5f), Size(13f, 13f), style = stroke)
            drawLine(tint, Offset(12f, 18.5f), Offset(12f, 21.5f), 2f, StrokeCap.Round)
        }
        IconKind.Chat -> {
            val bubble = Path().apply {
                moveTo(8f, 4f)
                lineTo(16f, 4f)
                cubicTo(19.5f, 4f, 21f, 6.5f, 21f, 10f)
                lineTo(21f, 12f)
                cubicTo(21f, 15.4f, 18.8f, 18f, 15.5f, 18f)
                lineTo(10f, 18f)
                lineTo(5f, 21f)
                lineTo(5.5f, 16.8f)
                cubicTo(3.6f, 15.7f, 3f, 14f, 3f, 12f)
                lineTo(3f, 10f)
                cubicTo(3f, 6.5f, 4.5f, 4f, 8f, 4f)
                close()
            }
            drawPath(bubble, tint, style = stroke)
            for (x in listOf(8f, 12f, 16f)) drawCircle(tint, 1f, Offset(x, 11f))
        }
        IconKind.Send -> {
            val plane = Path().apply {
                moveTo(3f, 20f)
                lineTo(21f, 12f)
                lineTo(3f, 4f)
                lineTo(3f, 10f)
                lineTo(15f, 12f)
                lineTo(3f, 14f)
                close()
            }
            drawPath(plane, tint)
        }
        IconKind.Speaker -> {
            val speaker = Path().apply {
                moveTo(3f, 9f)
                lineTo(7f, 9f)
                lineTo(12f, 5f)
                lineTo(12f, 19f)
                lineTo(7f, 15f)
                lineTo(3f, 15f)
                close()
            }
            drawPath(speaker, tint, style = stroke)
            drawArc(tint, -45f, 90f, false, Offset(9f, 7f), Size(10f, 10f), style = stroke)
            drawArc(tint, -45f, 90f, false, Offset(5f, 3f), Size(18f, 18f), style = stroke)
        }
        IconKind.Stop -> drawRoundRect(tint, Offset(6f, 6f), Size(12f, 12f), CornerRadius(2.5f, 2.5f))
        IconKind.Chevron -> {
            val chevron = Path().apply {
                moveTo(6f, 9f)
                lineTo(12f, 15f)
                lineTo(18f, 9f)
            }
            drawPath(chevron, tint, style = Stroke(width = 2.4f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

// endregion

// region Buttons

internal enum class ButtonKind { Primary, Outlined, Tonal, Danger, DangerOutlined, Neutral, Approve }

/**
 * Basınca küçülen düğme. [text] görünür etiket olarak kalır
 * ve erişilebilirlik adı olarak doğrudan kullanılır.
 */
@Composable
internal fun YarenButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ButtonKind = ButtonKind.Primary,
    enabled: Boolean = true,
    icon: IconKind? = null,
    minHeight: Dp = 56.dp,
) {
    val c = YarenColors.current
    val source = remember { MutableInteractionSource() }
    val scale = rememberPressScale(source)
    val buttonModifier = modifier
        .fillMaxWidth()
        .heightIn(min = minHeight)
        .scaleBy(scale)
    val padding = PaddingValues(horizontal = 20.dp, vertical = 12.dp)
    val disabledContainer = c.muted.copy(alpha = 0.16f)
    val disabledContent = c.muted.copy(alpha = 0.7f)
    val content: @Composable RowScope.(Color) -> Unit = { tint ->
        if (icon != null) {
            YarenIcon(icon, tint, Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
    }
    when (kind) {
        ButtonKind.Outlined, ButtonKind.DangerOutlined -> {
            val tint = if (kind == ButtonKind.Outlined) c.text else c.danger
            val border = if (kind == ButtonKind.Outlined) c.muted else c.danger
            OutlinedButton(
                onClick = onClick,
                modifier = buttonModifier,
                enabled = enabled,
                shape = ButtonShape,
                border = BorderStroke(if (c.name == "Yüksek kontrast") 2.dp else 1.dp, if (enabled) border else disabledContent),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = tint,
                    disabledContentColor = disabledContent,
                ),
                contentPadding = padding,
                interactionSource = source,
            ) { content(if (enabled) tint else disabledContent) }
        }
        else -> {
            val container = when (kind) {
                ButtonKind.Primary -> c.accent
                ButtonKind.Tonal -> c.accentSoft
                ButtonKind.Neutral -> lerp(c.panel, c.text, 0.12f)
                ButtonKind.Approve -> c.ok
                else -> c.danger
            }
            val tint = when (kind) {
                ButtonKind.Primary -> c.onAccent
                ButtonKind.Tonal, ButtonKind.Neutral -> c.text
                ButtonKind.Approve -> if (c.dark) c.panel else Color.White
                else -> c.onDanger
            }
            Button(
                onClick = onClick,
                modifier = buttonModifier,
                enabled = enabled,
                shape = ButtonShape,
                border = if (kind == ButtonKind.Neutral || kind == ButtonKind.Approve) {
                    BorderStroke(2.dp, if (kind == ButtonKind.Neutral) c.muted else container)
                } else {
                    null
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = container,
                    contentColor = tint,
                    disabledContainerColor = disabledContainer,
                    disabledContentColor = disabledContent,
                ),
                contentPadding = padding,
                interactionSource = source,
            ) { content(if (enabled) tint else disabledContent) }
        }
    }
}

/** Büyük, yuvarlak mikrofon düğmesi. Etiketi görünür metin olarak altında durur. */
@Composable
internal fun MicButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = YarenColors.current
    val reduced = LocalReducedMotion.current
    val source = remember { MutableInteractionSource() }
    val scale = rememberPressScale(source, 0.92f)
    val haptic = LocalHapticFeedback.current
    val halo: State<Float> = if (reduced) {
        remember { Animatable(0f).asState() }
    } else {
        rememberInfiniteTransition(label = "mic-halo").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1800, easing = FastOutSlowInEasing)),
            label = "mic-halo",
        )
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier
                .size(88.dp)
                .drawBehind {
                    val t = halo.value
                    if (t > 0f) {
                        drawCircle(
                            c.accent.copy(alpha = 0.28f * (1f - t)),
                            radius = size.minDimension / 2f * (1f + 0.3f * t),
                        )
                    }
                }
                .scaleBy(scale)
                .clip(CircleShape)
                .background(c.accent, CircleShape)
                .clickable(
                    interactionSource = source,
                    indication = LocalIndication.current,
                    role = Role.Button,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onClick()
                    },
                )
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            YarenIcon(IconKind.Mic, c.onAccent, Modifier.size(40.dp))
        }
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = c.text,
            textAlign = TextAlign.Center,
            modifier = Modifier.clearAndSetSemantics { },
        )
    }
}

/** Çalışırken hafifçe nabız atan durdurma düğmesi. */
@Composable
internal fun StopButton(onClick: () -> Unit, modifier: Modifier = Modifier, pulse: Boolean = true) {
    val reduced = LocalReducedMotion.current
    val pulseScale: State<Float> = if (pulse && !reduced) {
        rememberInfiniteTransition(label = "stop-pulse").animateFloat(
            initialValue = 1f,
            targetValue = 1.04f,
            animationSpec = infiniteRepeatable(
                tween(900, easing = FastOutSlowInEasing),
                RepeatMode.Reverse,
            ),
            label = "stop-pulse",
        )
    } else {
        remember { Animatable(1f).asState() }
    }
    YarenButton(
        text = "Durdur",
        onClick = onClick,
        modifier = modifier.scaleBy(pulseScale),
        kind = ButtonKind.Danger,
        icon = IconKind.Stop,
        minHeight = 64.dp,
    )
}

// endregion

// region Layout helpers

/**
 * İçeriği [index] x 70 ms gecikmeyle yaylanarak yukarı kayıp belirir. [trigger] değişince yeniden oynar.
 * Azaltılmış harekette içerik anında görünür.
 */
@Composable
internal fun Staggered(
    index: Int,
    modifier: Modifier = Modifier,
    trigger: Any? = Unit,
    content: @Composable () -> Unit,
) {
    val reduced = LocalReducedMotion.current
    val progress = remember(trigger, reduced) { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(progress) {
        if (progress.value < 1f) {
            delay((index * Motion.StaggerStepMillis).toLong())
            progress.animateTo(1f, Motion.gentle())
        }
    }
    val rise = with(LocalDensity.current) { 18.dp.toPx() }
    Box(
        modifier.graphicsLayer {
            alpha = progress.value.coerceIn(0f, 1f)
            translationY = (1f - progress.value) * rise
        },
    ) { content() }
}

@Composable
internal fun YarenCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val c = YarenColors.current
    Column(
        modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(c.card, CardShape)
            .border(if (c.outline == c.text) 2.dp else 1.dp, c.outline, CardShape)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) { content() }
}

@Composable
internal fun YarenTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    singleLine: Boolean = false,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else 5,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    trailingIcon: (@Composable () -> Unit)? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    val c = YarenColors.current
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        textStyle = MaterialTheme.typography.bodyLarge,
        singleLine = singleLine,
        minLines = minLines,
        maxLines = maxLines,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        trailingIcon = trailingIcon,
        visualTransformation = visualTransformation,
        shape = RoundedCornerShape(18.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = c.text,
            unfocusedTextColor = c.text,
            focusedBorderColor = c.accent,
            unfocusedBorderColor = c.muted,
            focusedLabelColor = c.text,
            unfocusedLabelColor = c.muted,
            cursorColor = c.accent,
            focusedPlaceholderColor = c.muted,
            unfocusedPlaceholderColor = c.muted,
        ),
    )
}

/** Alıntıyı kenar çizgisi ve hafif bir zeminle gösterir. */
@Composable
internal fun QuoteBlock(text: String, modifier: Modifier = Modifier) {
    val c = YarenColors.current
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(shape)
            .background(c.accentSoft, shape),
    ) {
        Box(
            Modifier
                .width(5.dp)
                .fillMaxHeight()
                .background(c.accent),
        )
        Text(
            text,
            style = MaterialTheme.typography.bodyLarge,
            color = c.text,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        )
    }
}

// endregion

// region Outcome badge

/** Sonuç rozeti: halka çizilir, ardından simge (onay, !, duraklat, X) yol kırpılarak belirir. */
@Composable
internal fun OutcomeBadge(outcome: AssistantOutcome, modifier: Modifier = Modifier) {
    val c = YarenColors.current
    val reduced = LocalReducedMotion.current
    val progress = remember(outcome, reduced) { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(progress) {
        if (progress.value < 1f) progress.animateTo(1f, tween(720, easing = Motion.Standard))
    }
    val color = when (outcome) {
        AssistantOutcome.VERIFIED -> c.ok
        AssistantOutcome.OBSERVED, AssistantOutcome.DISPATCHED, AssistantOutcome.REPLIED -> c.text
        AssistantOutcome.UNVERIFIED -> c.warn
        AssistantOutcome.STOPPED, AssistantOutcome.CONVERSATION_ENDED -> c.muted
        AssistantOutcome.FAILED -> c.danger
    }
    Spacer(
        modifier.drawWithCache {
            val unit = size.minDimension / 72f
            val segments = badgeGlyph(outcome)
            val measure = PathMeasure()
            val trimmed = Path()
            onDrawBehind {
                val p = progress.value
                val ring = (p / 0.45f).coerceIn(0f, 1f)
                val glyph = ((p - 0.4f) / 0.6f).coerceIn(0f, 1f)
                val strokeWidth = 4f * unit
                drawCircle(color.copy(alpha = 0.14f * ring), radius = size.minDimension / 2f)
                drawArc(
                    color = color,
                    startAngle = -90f,
                    sweepAngle = 360f * ring,
                    useCenter = false,
                    topLeft = Offset(strokeWidth / 2f, strokeWidth / 2f),
                    size = Size(size.width - strokeWidth, size.height - strokeWidth),
                    style = Stroke(strokeWidth, cap = StrokeCap.Round),
                )
                scale(unit, Offset.Zero) {
                    segments.forEachIndexed { i, segment ->
                        val fraction = (glyph * segments.size - i).coerceIn(0f, 1f)
                        if (fraction > 0f) {
                            measure.setPath(segment, false)
                            trimmed.rewind()
                            measure.getSegment(0f, measure.length * fraction, trimmed, true)
                            drawPath(
                                trimmed,
                                color,
                                style = Stroke(5f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                            )
                        }
                    }
                }
            }
        },
    )
}

private fun badgeGlyph(outcome: AssistantOutcome): List<Path> = when (outcome) {
    AssistantOutcome.OBSERVED, AssistantOutcome.DISPATCHED, AssistantOutcome.REPLIED -> listOf(
        Path().apply {
            moveTo(36f, 23f)
            lineTo(36f, 23.2f)
        },
        Path().apply {
            moveTo(36f, 33f)
            lineTo(36f, 49f)
        },
    )
    AssistantOutcome.VERIFIED -> listOf(
        Path().apply {
            moveTo(22f, 37f)
            lineTo(32f, 47f)
            lineTo(51f, 26f)
        },
    )
    AssistantOutcome.UNVERIFIED -> listOf(
        Path().apply {
            moveTo(36f, 21f)
            lineTo(36f, 39f)
        },
        Path().apply {
            moveTo(36f, 49f)
            lineTo(36f, 49.2f)
        },
    )
    AssistantOutcome.STOPPED, AssistantOutcome.CONVERSATION_ENDED -> listOf(
        Path().apply {
            moveTo(29f, 24f)
            lineTo(29f, 48f)
        },
        Path().apply {
            moveTo(43f, 24f)
            lineTo(43f, 48f)
        },
    )
    AssistantOutcome.FAILED -> listOf(
        Path().apply {
            moveTo(25f, 25f)
            lineTo(47f, 47f)
        },
        Path().apply {
            moveTo(47f, 25f)
            lineTo(25f, 47f)
        },
    )
}

// endregion
