package com.agenticdroid

import com.agenticdroid.ui.YarenWordmark
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agenticdroid.ui.theme.CepDisplayFamily
import com.agenticdroid.ui.theme.YarenColors
import com.agenticdroid.ui.theme.YarenTheme

internal val CepPaper: Color
    @Composable @ReadOnlyComposable get() = YarenColors.current.panel
internal val CepInk: Color
    @Composable @ReadOnlyComposable get() = YarenColors.current.text
internal val CepMuted: Color
    @Composable @ReadOnlyComposable get() = YarenColors.current.muted
internal val CepLine: Color
    @Composable @ReadOnlyComposable get() = YarenColors.current.outline

@Composable
internal fun CepFamilyTheme(content: @Composable () -> Unit) = YarenTheme(content = content)

@Composable
internal fun CepFamilyPage(
    section: String,
    onBack: (() -> Unit)? = null,
    onManage: (() -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(Modifier.fillMaxSize(), color = CepPaper, contentColor = CepInk) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().fillMaxHeight()) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (onBack == null) {
                            YarenWordmark { Text("Yaren", fontFamily = CepDisplayFamily, fontWeight = FontWeight.ExtraBold, fontSize = 23.sp) }
                        } else {
                            TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 0.dp)) {
                                CepMark(CepMarkType.Back, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Geri")
                            }
                        }
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        if (onManage == null) {
                            Text(section, style = MaterialTheme.typography.bodyMedium, color = CepMuted, textAlign = TextAlign.End)
                        } else {
                            TextButton(onClick = onManage, contentPadding = PaddingValues(start = 10.dp)) {
                                CepMark(CepMarkType.Person, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(section, textAlign = TextAlign.End)
                            }
                        }
                    }
                }
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(start = 24.dp, end = 24.dp, top = 22.dp, bottom = 26.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    content = content,
                )
                footer?.let {
                    CepRule()
                    Box(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 12.dp)) { it() }
                }
            }
        }
    }
}

@Composable
internal fun CepHeading(text: String, modifier: Modifier = Modifier, size: Int = 34, textAlign: TextAlign = TextAlign.Start) {
    Text(
        text, modifier.semantics { heading() },
        fontFamily = CepDisplayFamily, fontWeight = FontWeight.SemiBold, textAlign = textAlign,
        fontSize = size.sp, lineHeight = (size + 2).sp, letterSpacing = (-size * 0.027f).sp,
    )
}

@Composable
internal fun CepRule() = HorizontalDivider(color = CepLine)

@Composable
internal fun CepAction(
    label: String,
    onClick: () -> Unit,
    mark: CepMarkType = CepMarkType.Next,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick, enabled = enabled, shape = RoundedCornerShape(34.dp),
        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
        contentPadding = PaddingValues(horizontal = 21.dp, vertical = 12.dp),
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.width(10.dp))
        CepMark(mark, Modifier.size(20.dp), color = LocalContentColor.current)
    }
}

@Composable
internal fun CepPhoto(resource: Int, modifier: Modifier, tilt: Float, scale: ContentScale = ContentScale.Crop) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxSize().padding(5.dp).rotate(-tilt / 2).background(YarenColors.current.card))
        Image(
            painterResource(resource), null, contentScale = scale,
            modifier = Modifier.fillMaxSize().padding(4.dp).rotate(tilt)
                .shadow(6.dp, RoundedCornerShape(1.dp)).background(CepPaper).padding(4.dp),
        )
    }
}

internal enum class CepMarkType { Back, Next, Up, Down, Add, Person, Family, Time, Scan, More }

@Composable
internal fun CepMark(mark: CepMarkType, modifier: Modifier = Modifier, color: Color = CepInk) {
    Canvas(modifier) {
        val unit = size.minDimension / 24f
        val stroke = unit * 1.7f
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            drawLine(color, Offset(x1 * unit, y1 * unit), Offset(x2 * unit, y2 * unit), stroke, StrokeCap.Round)
        fun outline(radius: Float, x: Float, y: Float) =
            drawCircle(color, radius * unit, Offset(x * unit, y * unit), style = Stroke(stroke))
        fun shoulders(x: Float, y: Float) {
            line(x - 5f, y + 5f, x - 3.5f, y + 1.8f)
            line(x - 3.5f, y + 1.8f, x, y)
            line(x, y, x + 3.5f, y + 1.8f)
            line(x + 3.5f, y + 1.8f, x + 5f, y + 5f)
        }
        when (mark) {
            CepMarkType.Back -> {
                line(14f, 5f, 7f, 12f)
                line(7f, 12f, 14f, 19f)
            }
            CepMarkType.Next -> {
                line(3f, 12f, 20f, 12f)
                line(14f, 6f, 20f, 12f)
                line(20f, 12f, 14f, 18f)
            }
            CepMarkType.Up, CepMarkType.Down -> {
                val edgeY = if (mark == CepMarkType.Up) 15f else 9f
                val centerY = if (mark == CepMarkType.Up) 9f else 15f
                line(5f, edgeY, 12f, centerY)
                line(12f, centerY, 19f, edgeY)
            }
            CepMarkType.Add -> {
                line(12f, 3f, 12f, 21f)
                line(3f, 12f, 21f, 12f)
            }
            CepMarkType.Person -> { outline(3.2f, 12f, 7f); shoulders(12f, 14f) }
            CepMarkType.Family -> {
                outline(3.1f, 8f, 7f)
                outline(2.5f, 17f, 8f)
                shoulders(8f, 14f)
                line(16f, 14f, 20f, 16f)
                line(20f, 16f, 22f, 19f)
            }
            CepMarkType.Time -> {
                outline(8.5f, 12f, 12f)
                line(12f, 7f, 12f, 12f)
                line(12f, 12f, 15.8f, 14.2f)
            }
            CepMarkType.Scan -> {
                for (x in listOf(3f, 21f)) for (y in listOf(3f, 21f)) {
                    val towardX = if (x < 12f) 6f else -6f
                    val towardY = if (y < 12f) 6f else -6f
                    line(x, y, x + towardX, y)
                    line(x, y, x, y + towardY)
                }
            }
            CepMarkType.More -> for (x in listOf(6f, 12f, 18f)) drawCircle(color, unit, Offset(x * unit, 12f * unit))
        }
    }
}
