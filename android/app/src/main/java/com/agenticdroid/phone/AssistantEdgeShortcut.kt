package com.agenticdroid.phone

import com.agenticdroid.ui.YarenMarkDrawable
import com.agenticdroid.ui.YarenMood
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.PowerManager
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import com.agenticdroid.AgentController
import com.agenticdroid.AssistantActivity
import com.agenticdroid.AssistantConfiguration
import com.agenticdroid.visibleAssistantHosts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** One touchable window the size of the icon. Window operations run on the service's main thread. */
internal class AssistantEdgeShortcut(
    private val service: AccessibilityService,
    private val hasStopControl: () -> Boolean,
) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val configuration = AssistantConfiguration(service)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var icon: ImageButton? = null
    private val size get() = dp(52)
    private val insetsTypes = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
    private val screenChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) hide() else refresh()
        }
    }

    fun attach() {
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        service.registerReceiver(screenChanges, filter, Context.RECEIVER_NOT_EXPORTED)
        scope.launch {
            combine(configuration.edgeShortcutChanges, visibleAssistantHosts,
                AgentController.state.map { it.active }.distinctUntilChanged()
            ) { enabled, hosts, active -> enabled && hosts == 0 && !active }
                .distinctUntilChanged().collect { refresh() }
        }
    }

    private fun available() = configuration.edgeShortcutEnabled && visibleAssistantHosts.value == 0 &&
        !AgentController.state.value.active && !hasStopControl() &&
        service.getSystemService(PowerManager::class.java).isInteractive &&
        !service.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    fun refresh() {
        if (!available()) {
            hide()
            return
        }
        if (icon != null) return
        val params = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // Coordinates are stored relative to the physical edges, including in RTL layouts.
            gravity = Gravity.TOP or if (service.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL)
                Gravity.END else Gravity.START
            fitInsetsTypes = insetsTypes
            setTitle("YarenEdgeShortcut")
        }
        anchor(params)
        val button = EdgeButton(service) {
            if (!available()) false else {
                service.startActivity(AssistantActivity.commandIntent(service))
                true
            }
        }.apply {
            contentDescription = "Yaren’i aç"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            isFocusable = true
            filterTouchesWhenObscured = true
            addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                // A side-to-side drag starts inside the system's Back gesture region.
                view.systemGestureExclusionRects = listOf(Rect(0, 0, view.width, view.height))
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(5), dp(5), dp(5), dp(5))
            setImageDrawable(YarenMarkDrawable(resources, YarenMood.IDLE))
            val disc = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xffffffff.toInt())
                setStroke(dp(1), 0xff89afc4.toInt())
            }
            background = RippleDrawable(ColorStateList.valueOf(0x33166591), disc, null)
        }
        bindDrag(button, params)
        try {
            wm.addView(button, params)
            icon = button
        } catch (e: WindowManager.BadTokenException) {
            Log.w("YarenEdge", "Accessibility window token unavailable")
        } catch (e: WindowManager.InvalidDisplayException) {
            Log.w("YarenEdge", "Accessibility display unavailable")
        }
    }

    private fun dp(value: Int) = (service.resources.displayMetrics.density * value).roundToInt()

    private fun travel(): Point {
        val display = wm.currentWindowMetrics
        val bars = display.windowInsets.getInsetsIgnoringVisibility(insetsTypes)
        return Point(
            (display.bounds.width() - bars.left - bars.right - size).coerceAtLeast(0),
            (display.bounds.height() - bars.top - bars.bottom - size).coerceAtLeast(0),
        )
    }

    private fun anchor(params: WindowManager.LayoutParams) {
        val range = travel()
        params.x = if (configuration.edgeOnRight) range.x else 0
        params.y = (configuration.edgeHeight * range.y).roundToInt()
    }

    private class EdgeButton(context: Context, private val openPanel: () -> Boolean) : ImageButton(context) {
        init { isClickable = true }

        // Touch, TalkBack and switch access all activate the same guarded entry point.
        override fun performClick(): Boolean {
            if (!openPanel()) return false
            super.performClick()
            return true
        }
    }

    private fun bindDrag(button: EdgeButton, params: WindowManager.LayoutParams) {
        val slop = ViewConfiguration.get(service).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var cancelled = false
        var range = Point()
        button.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    range = travel()
                    moved = false
                    cancelled = false
                    view.isPressed = true
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                    cancelled = true
                    view.isPressed = false
                    anchor(params)
                    wm.updateViewLayout(button, params)
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> if (!cancelled) {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    moved = moved || abs(dx) > slop || abs(dy) > slop
                    if (moved) {
                        view.isPressed = false
                        params.x = (startX + dx.roundToInt()).coerceIn(0, range.x)
                        params.y = (startY + dy.roundToInt()).coerceIn(0, range.y)
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            val right = params.x >= range.x / 2
                            params.x = if (right) range.x else 0
                            configuration.saveEdgePosition(right, params.y.toFloat() / range.y.coerceAtLeast(1))
                        }
                        wm.updateViewLayout(button, params)
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        view.isPressed = false
                        view.performClick()
                    }
                }
            }
            true
        }
    }

    fun hide() {
        val view = icon ?: return
        icon = null
        wm.removeViewImmediate(view)
    }

    fun close() {
        scope.cancel()
        service.unregisterReceiver(screenChanges)
        hide()
    }
}
