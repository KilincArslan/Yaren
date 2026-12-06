package com.agenticdroid

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import com.agenticdroid.ui.AssistantContent
import kotlinx.coroutines.flow.MutableStateFlow
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

class AssistantActivity : AssistantHostActivity() {
    internal override val taskSurface = TaskSurface.SYSTEM

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        currentPanel?.get()?.finish()
        currentPanel = WeakReference(this)
        val density = resources.displayMetrics.density
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        window.attributes = window.attributes.apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (8 * density).roundToInt()
        }
        sizePanel(compact = false)
    }

    private fun sizePanel(compact: Boolean) {
        val config = resources.configuration
        val maxWidth = if (compact && config.fontScale < 1.5f) 296 else 480
        val width = ((config.screenWidthDp - 24).coerceIn(1, maxWidth) * resources.displayMetrics.density).roundToInt()
        if (window.attributes.width != width) window.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
    }

    override fun onResume() {
        super.onResume()
        if (deviceLocked()) finish()
    }

    override fun onDestroy() {
        if (currentPanel?.get() === this) currentPanel = null
        super.onDestroy()
    }

    @Composable
    internal override fun Render(
        assistant: AssistantUiState,
        assistantActions: AssistantUiActions,
        settings: SettingsUiState,
        settingsActions: SettingsUiActions,
    ) {
        val promptId = (assistant.phase as? AssistantPhase.AwaitingUser)?.prompt?.id
        val maxHeightFraction = if (promptId != null) 0.9f else 0.7f
        val scroll = key(assistant.phase::class, promptId, assistant.taskDialogue != null) { rememberScrollState() }
        AssistantContent(
            state = assistant,
            actions = assistantActions,
            modifier = Modifier.fillMaxWidth()
                .heightIn(max = LocalConfiguration.current.screenHeightDp.dp * maxHeightFraction)
                .verticalScroll(scroll),
            systemPanel = true, onCompactChange = ::sizePanel,
        )
    }

    internal override fun dismissForTask() = finish()

    companion object {
        internal const val ACTION_INVOKE = "com.agenticdroid.assistant.INVOKE"
        internal const val EXTRA_ENTRY = "com.agenticdroid.assistant.ENTRY"
        private var currentPanel: WeakReference<AssistantActivity>? = null

        internal fun commandIntent(context: Context, entry: AssistantEntry = AssistantEntry.PANEL): Intent =
            presentationIntent(context).setAction(ACTION_INVOKE).putExtra(EXTRA_ENTRY, entry.name)

        internal fun presentationIntent(context: Context): Intent = Intent(context, AssistantActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}

internal enum class TaskSurface { MAIN, SYSTEM }

internal enum class AssistantEntry {
    PANEL, SYSTEM_ASSISTANT, WAKE_WORD, VOICE_BUTTON, KEYBOARD;

    fun startsDictation(wakeWordEnabled: Boolean): Boolean = when (this) {
        KEYBOARD -> false
        PANEL, SYSTEM_ASSISTANT, VOICE_BUTTON -> true
        WAKE_WORD -> wakeWordEnabled
    }
}

/** The edge button and wake microphone yield while any of Yaren's own windows is visible. */
internal val visibleAssistantHosts = MutableStateFlow(0)

internal fun ComponentActivity.trackYarenWindow() {
    lifecycle.addObserver(object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) { visibleAssistantHosts.value += 1 }
        override fun onStop(owner: LifecycleOwner) { visibleAssistantHosts.value -= 1 }
    })
}
