package com.agenticdroid.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.agenticdroid.AssistantOutcome
import com.agenticdroid.AssistantPhase
import com.agenticdroid.AssistantPromptKind
import com.agenticdroid.AssistantUiState
import com.agenticdroid.SpeechInputPhase
import com.agenticdroid.ui.theme.LocalReducedMotion
import kotlinx.coroutines.isActive

internal enum class YarenMood(val spoken: String) {
    IDLE("hazır"), LISTENING("dinliyor"), THINKING("düşünüyor"), ASKING("soruyor"),
    HANDOFF("sıra sizde"), HAPPY("mutlu"), WORRIED("endişeli"), SLEEPY("uykulu"),
}

internal fun yarenMoodFor(state: AssistantUiState): YarenMood {
    if (state.inputPhase == SpeechInputPhase.PROCESSING) return YarenMood.THINKING
    if (state.listening) return YarenMood.LISTENING
    return when (val phase = state.phase) {
        AssistantPhase.Ready -> YarenMood.IDLE
        AssistantPhase.Running -> YarenMood.THINKING
        is AssistantPhase.AwaitingUser -> when (phase.prompt.kind) {
            AssistantPromptKind.HANDOFF -> YarenMood.HANDOFF
            AssistantPromptKind.QUESTION, AssistantPromptKind.CONFIRM -> YarenMood.ASKING
        }
        is AssistantPhase.Finished -> when (phase.outcome) {
            AssistantOutcome.VERIFIED -> YarenMood.HAPPY
            AssistantOutcome.OBSERVED, AssistantOutcome.DISPATCHED, AssistantOutcome.REPLIED -> YarenMood.IDLE
            AssistantOutcome.UNVERIFIED, AssistantOutcome.FAILED -> YarenMood.WORRIED
            AssistantOutcome.STOPPED, AssistantOutcome.CONVERSATION_ENDED -> YarenMood.SLEEPY
        }
    }
}

@Composable
internal fun YarenAvatar(
    mood: YarenMood = YarenMood.IDLE,
    modifier: Modifier = Modifier,
    size: Dp = 144.dp,
    decorative: Boolean = false,
) {
    val resources = LocalContext.current.resources
    val painter = remember(resources) { YarenPainter(resources) }
    val elapsed = remember { mutableLongStateOf(0L) }
    val move = !LocalReducedMotion.current && !LocalInspectionMode.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(move, lifecycle) {
        if (move) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var last = withFrameNanos { it }
            while (isActive) withFrameNanos { now ->
                elapsed.longValue += now - last
                last = now
            }
        }
    }
    val description = if (decorative) Modifier else Modifier.semantics { contentDescription = "Yaren, ${mood.spoken}" }
    Canvas(modifier.size(size).then(description)) {
        val side = this.size.minDimension
        drawIntoCanvas {
            val canvas = it.nativeCanvas
            canvas.save()
            canvas.translate((this.size.width - side) / 2, (this.size.height - side) / 2)
            painter.draw(canvas, side, mood, elapsed.longValue / 1e9, move)
            canvas.restore()
        }
    }
}

@Composable
internal fun YarenWordmark(content: @Composable () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        YarenAvatar(size = 32.dp, decorative = true)
        content()
    }
}
