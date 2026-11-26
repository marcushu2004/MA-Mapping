package com.marcus.kmmapper.input

import android.content.Context
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import com.marcus.kmmapper.core.PermissionState
import com.marcus.kmmapper.service.MapperAccessibilityService

/**
 * Fallback backend for devices without Shizuku.
 *
 * Limitations (by platform design, not by choice):
 *  - keyboard/mouse events can only be captured while our own overlay has focus, and
 *  - touches can only be dispatched as discrete gestures, so hold-and-drag camera control
 *    and virtual sticks degrade to taps.
 */
class AccessibilityBackend(private val ctx: Context) : InputBackend {

    override val id: String = "accessibility"
    override val displayName: String = "无障碍服务 (降级)"

    /** The accessibility backend cannot drop a capture session on its own; kept for the contract. */
    override var onCaptureFailed: ((String) -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private val activePointers = HashMap<Int, Boolean>()

    override fun isAvailable(): Boolean =
        PermissionState.accessibilityEnabled(ctx) && MapperAccessibilityService.instance != null

    override fun start(onEvent: (RawInputEvent) -> Unit, onStatus: (String) -> Unit): Boolean {
        if (!isAvailable()) {
            onStatus("无障碍服务未启用")
            return false
        }
        onStatus("无障碍模式：仅支持点按类映射")
        return true
    }

    override fun stop() {
        activePointers.clear()
    }

    override fun setPointers(ids: IntArray, downs: BooleanArray, xs: FloatArray, ys: FloatArray) {
        val svc = MapperAccessibilityService.instance ?: return
        for (i in ids.indices) {
            val id = ids[i]
            val down = downs[i]
            val wasDown = activePointers[id] == true
            if (down && !wasDown) {
                activePointers[id] = true
                tap(svc, xs[i], ys[i])
            } else if (!down && wasDown) {
                activePointers[id] = false
            }
        }
    }

    override fun clearPointers() {
        activePointers.clear()
    }

    private fun tap(svc: MapperAccessibilityService, x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 40)
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(stroke)
            .build()
        handler.post {
            runCatching { svc.dispatchGesture(gesture, null, null) }
        }
    }

    /**
     * Accessibility cannot observe hardware keys globally; the caller may forward key events
     * received by our own window here so the engine behaves consistently in both modes.
     */
    fun forwardKey(event: KeyEvent) {
        // Intentionally empty: keys are routed by the host activity when in fallback mode.
    }
}
