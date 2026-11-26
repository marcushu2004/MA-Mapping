package com.marcus.kmmapper.engine

import android.os.SystemClock
import com.marcus.kmmapper.core.AccelCurve
import com.marcus.kmmapper.core.Control
import com.marcus.kmmapper.core.ControlType
import com.marcus.kmmapper.core.KeyMap
import com.marcus.kmmapper.core.Profile
import com.marcus.kmmapper.input.InputBackend
import com.marcus.kmmapper.input.RawInputEvent
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

/**
 * Translates physical keyboard / mouse input into synthetic multi-touch events.
 *
 * Runs its own steady frame loop (default 120 Hz) so camera movement is smooth even when the
 * mouse reports events in bursts, an important detail for FPS aiming.
 */
class MappingEngine(
    private val backend: InputBackend,
    @Volatile var profile: Profile,
    @Volatile var screenW: Int,
    @Volatile var screenH: Int
) {

    interface Callback {
        fun onLog(msg: String)
    }

    private companion object {
        /** Finger hold time for tap / auto-repeat, long enough for a 60 Hz game to sample it. */
        const val TAP_HOLD_MS = 40L

        /** Pause after a single click so holding the key down does not machine-gun the game. */
        const val TAP_SINGLE_GAP_MS = 300L

        /** Full pointer snapshot cadence, keeps the injector in sync with the engine. */
        const val SYNC_INTERVAL_MS = 500L
    }

    var callback: Callback? = null

    @Volatile
    private var running = false
    private var thread: Thread? = null

    private val pressedKeys = ConcurrentHashMap.newKeySet<Int>()
    private val pressedMouse = ConcurrentHashMap.newKeySet<Int>()

    private val mouseLock = Any()
    private var mouseDx = 0f
    private var mouseDy = 0f

    private val states = ArrayList<State>()

    /**
     * Every flush sends a full snapshot of the control states instead of only the changed ones,
     * so a finger that got stuck in the injector is released on the next frame instead of
     * staying pressed in the game forever.
     */
    @Volatile
    private var dirty = false
    private var lastSyncAt = 0L

    @Volatile
    var lastFrameCostMs: Int = 0

    private var diagAt: Long = 0L
    private var rawEventCount: Long = 0L
        private set

    private inner class State(val c: Control, val pid: Int) {
        var down = false
        var sentX = Float.NaN
        var sentY = Float.NaN
        var offX = 0f
        var offY = 0f
        var lastMoveAt = 0L
        var nextTapAt = 0L
        var tapped = false
        var waitingCenterFrame = false
    }

    fun start() {
        if (running) return
        rebuild()
        running = true
        val t = Thread({ loop() }, "kmm-engine")
        t.isDaemon = true
        t.priority = Thread.MAX_PRIORITY
        thread = t
        t.start()
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        runCatching { backend.clearPointers() }
        pressedKeys.clear()
        pressedMouse.clear()
        synchronized(mouseLock) {
            mouseDx = 0f
            mouseDy = 0f
        }
        states.forEach {
            it.down = false
            it.offX = 0f
            it.offY = 0f
        }
    }

    fun updateProfile(p: Profile) {
        profile = p
        rebuild()
    }

    fun updateScreen(w: Int, h: Int) {
        if (w == screenW && h == screenH) return
        screenW = w
        screenH = h
        // Normalized positions map onto a different pixel grid after a rotation: release and
        // re-press from scratch instead of sliding the held fingers to their new spots.
        runCatching { backend.resetInput() }
        states.forEach {
            it.down = false
            it.offX = 0f
            it.offY = 0f
            it.sentX = Float.NaN
            it.sentY = Float.NaN
            it.waitingCenterFrame = false
        }
        dirty = true
        lastSyncAt = 0L
    }

    private fun rebuild() {
        states.clear()
        // One pointer id per control: reusing ids (index % 10) made two controls fight over the
        // same finger, which shows up in game as the stick jumping to the button position.
        profile.controls.forEachIndexed { index, c ->
            states.add(State(c, index))
        }
        // Fingers injected for the old layout match no state any more: lift them now, otherwise
        // the game keeps a frozen touch (auto fire, blocked other buttons) after an edit.
        runCatching { backend.resetInput() }
        dirty = true
        lastSyncAt = 0L
    }

    // region input

    fun onRawEvent(e: RawInputEvent) {
        rawEventCount++
        when (e.type) {
            KeyMap.EV_KEY -> {
                val down = e.value != 0
                if (KeyMap.isMouseButton(e.code)) {
                    val idx = KeyMap.mouseButtonIndex(e.code)
                    if (idx >= 0) {
                        if (down) pressedMouse.add(idx) else pressedMouse.remove(idx)
                    }
                } else {
                    val ak = KeyMap.androidFromLinux(e.code)
                    if (ak != 0) {
                        if (down) pressedKeys.add(ak) else pressedKeys.remove(ak)
                    }
                }
            }

            KeyMap.EV_REL -> when (e.code) {
                KeyMap.REL_X -> synchronized(mouseLock) { mouseDx += e.value }
                KeyMap.REL_Y -> synchronized(mouseLock) { mouseDy += e.value }
            }
        }
    }

    /** Lets the host forward key events when the backend cannot capture them globally. */
    fun onAndroidKey(androidKeyCode: Int, down: Boolean) {
        if (down) pressedKeys.add(androidKeyCode) else pressedKeys.remove(androidKeyCode)
    }

    fun onAndroidMouseMove(dx: Float, dy: Float) {
        synchronized(mouseLock) {
            mouseDx += dx
            mouseDy += dy
        }
    }

    // endregion

    private fun loop() {
        while (running) {
            val t0 = SystemClock.uptimeMillis()
            try {
                step()
            } catch (t: Throwable) {
                callback?.onLog("engine: ${t.message}")
            }
            lastFrameCostMs = (SystemClock.uptimeMillis() - t0).toInt()
            // Diagnostics: one line every 5 s so a real device session can be analysed from
            // logcat without guessing whether events arrive or frames are late.
            val nowMs = SystemClock.uptimeMillis()
            if (nowMs - diagAt >= 5000L) {
                diagAt = nowMs
                callback?.onLog(
                    "diag keys=${pressedKeys.joinToString(",")} mouse=${pressedMouse.joinToString(",")}" +
                        " raw=$rawEventCount cost=${lastFrameCostMs}ms"
                )
            }
            if (lastFrameCostMs > 40) {
                callback?.onLog("engine slow frame: ${lastFrameCostMs}ms")
            }
            val interval = 1000L / max(30, min(360, profile.frameRate))
            val used = SystemClock.uptimeMillis() - t0
            val sleep = interval - used
            if (sleep > 0) {
                try {
                    Thread.sleep(sleep)
                } catch (e: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun step() {
        val mdx: Float
        val mdy: Float
        synchronized(mouseLock) {
            mdx = mouseDx
            mdy = mouseDy
            mouseDx = 0f
            mouseDy = 0f
        }
        val now = SystemClock.uptimeMillis()

        for (st in states) {
            when (st.c.type) {
                ControlType.JOYSTICK -> handleJoystick(st)
                ControlType.MOUSE_LOOK -> handleLook(st, mdx, mdy, now)
                ControlType.KEY, ControlType.MOUSE_BUTTON -> handleButton(st, now)
            }
        }
        flush()
    }

    // region control handlers

    private fun handleJoystick(st: State) {
        val c = st.c
        val kUp = c.keys.getOrNull(0) ?: 0
        val kDown = c.keys.getOrNull(1) ?: 0
        val kLeft = c.keys.getOrNull(2) ?: 0
        val kRight = c.keys.getOrNull(3) ?: 0
        val kSlow = c.keys.getOrNull(4) ?: 0

        var vx = 0f
        var vy = 0f
        if (kUp != 0 && pressedKeys.contains(kUp)) vy -= 1f
        if (kDown != 0 && pressedKeys.contains(kDown)) vy += 1f
        if (kLeft != 0 && pressedKeys.contains(kLeft)) vx -= 1f
        if (kRight != 0 && pressedKeys.contains(kRight)) vx += 1f

        val len = hypot(vx, vy)
        val active = len > 0.01f
        val cx = c.nx * screenW
        val cy = c.ny * screenH

        if (!active) {
            if (st.down) {
                push(st.pid, false, cx, cy)
                st.down = false
                st.sentX = Float.NaN
                st.sentY = Float.NaN
            }
            st.waitingCenterFrame = false
            return
        }

        vx /= len
        vy /= len
        if (profile.joystickEightWay) {
            val step = (Math.PI / 4).toFloat()
            val angle = kotlin.math.atan2(vy, vx)
            val snapped = (angle / step).roundToInt() * step
            vx = cos(snapped)
            vy = sin(snapped)
        }

        // First frame only presses the center so the game registers a fresh touch on the stick.
        if (!st.down) {
            st.down = true
            st.sentX = cx
            st.sentY = cy
            push(st.pid, true, cx, cy)
            st.waitingCenterFrame = true
            return
        }
        if (st.waitingCenterFrame) {
            st.waitingCenterFrame = false
        }

        val r = c.radiusPx(screenW, screenH)
        val magnitude = if (kSlow != 0 && pressedKeys.contains(kSlow)) 0.55f else 1f
        val tx = cx + vx * magnitude * r
        val ty = cy + vy * magnitude * r
        if (abs(tx - st.sentX) > 0.5f || abs(ty - st.sentY) > 0.5f) {
            st.sentX = tx
            st.sentY = ty
            push(st.pid, true, tx, ty)
        }
    }

    private fun handleLook(st: State, mdxRaw: Float, mdyRaw: Float, now: Long) {
        val c = st.c
        val cx = c.nx * screenW
        val cy = c.ny * screenH
        val moved = mdxRaw != 0f || mdyRaw != 0f

        if (!moved) {
            if (profile.lookIdleReleaseMs > 0 && st.down &&
                now - st.lastMoveAt > profile.lookIdleReleaseMs
            ) {
                push(st.pid, false, cx + st.offX, cy + st.offY)
                st.down = false
                st.offX = 0f
                st.offY = 0f
                st.sentX = Float.NaN
            }
            return
        }

        val ads = pressedMouse.contains(1)
        val adsScale = if (ads && profile.adsSensitivity > 0f) profile.adsSensitivity else 1f
        val dx = curve(mdxRaw) * profile.mouseSensitivityX * c.sensitivity * adsScale
        val dyRaw = if (profile.invertY) -mdyRaw else mdyRaw
        val dy = curve(dyRaw) * profile.mouseSensitivityY * c.sensitivity * adsScale

        // Camera finger is pressed lazily, on the first movement.
        if (!st.down) {
            st.down = true
            st.offX = 0f
            st.offY = 0f
            st.sentX = cx
            st.sentY = cy
            push(st.pid, true, cx, cy)
            st.lastMoveAt = now
            return
        }

        st.offX += dx
        st.offY += dy
        st.lastMoveAt = now

        val r = c.radiusPx(screenW, screenH)
        val limit = max(6f, r * profile.lookWarpThreshold)
        if (abs(st.offX) > limit || abs(st.offY) > limit) {
            if (profile.lookWarpMode == 1) {
                // Lift and re-press at the center: the game sees no camera jump, unlike clamping.
                // The state flag has to flip too - flush() reads st.down, so without it both
                // frames were sent as "held", which teleported the finger (and the camera) to the
                // center instead of restarting the gesture.
                st.down = false
                push(st.pid, false, cx + st.offX, cy + st.offY)
                flush(true)
                st.down = true
                st.offX = 0f
                st.offY = 0f
                st.sentX = cx
                st.sentY = cy
                push(st.pid, true, cx, cy)
                flush(true)
                return
            } else {
                st.offX = st.offX.coerceIn(-limit, limit)
                st.offY = st.offY.coerceIn(-limit, limit)
            }
        }

        val tx = cx + st.offX
        val ty = cy + st.offY
        if (abs(tx - st.sentX) > 0.4f || abs(ty - st.sentY) > 0.4f) {
            st.sentX = tx
            st.sentY = ty
            push(st.pid, true, tx, ty)
        }
    }

    private fun handleButton(st: State, now: Long) {
        val c = st.c
        var active = false
        for (k in c.keys) {
            if (k != 0 && pressedKeys.contains(k)) {
                active = true
                break
            }
        }
        if (!active && c.mouseButton >= 0) {
            active = pressedMouse.contains(c.mouseButton)
        }
        val cx = c.nx * screenW
        val cy = c.ny * screenH

        if (c.tapMode == 0) {
            if (active && !st.down) {
                st.down = true
                push(st.pid, true, cx, cy)
            } else if (!active && st.down) {
                st.down = false
                push(st.pid, false, cx, cy)
            }
            return
        }

        // Tap / auto-repeat: press and release must sit in *different* frames. Emitting both in
        // one batch collapses to "down then up" inside a single sample, so the game sees no tap.
        if (!active) {
            if (st.down) {
                st.down = false
                push(st.pid, false, cx, cy)
            }
            st.nextTapAt = 0L
            st.tapped = false
            return
        }
        if (c.tapMode == 1) {
            // Single shot: one tap per physical press. The old code re-armed itself while the
            // button was still held, so a single click kept spraying for as long as the press
            // lasted - and if the matching release event was ever lost, it never stopped.
            if (st.tapped) return
            if (!st.down) {
                st.down = true
                push(st.pid, true, cx, cy)
                st.nextTapAt = now + TAP_HOLD_MS
                return
            }
            if (now >= st.nextTapAt) {
                st.down = false
                push(st.pid, false, cx, cy)
                st.tapped = true
            }
            return
        }
        // Auto-repeat: keep re-tapping while the button is held.
        if (now < st.nextTapAt) return
        if (!st.down) {
            st.down = true
            push(st.pid, true, cx, cy)
            st.nextTapAt = now + TAP_HOLD_MS
        } else {
            st.down = false
            push(st.pid, false, cx, cy)
            val gap = max(20L, 1000L / max(1, c.repeatHz) - TAP_HOLD_MS)
            st.nextTapAt = now + gap
        }
    }

    private fun curve(v: Float): Float {
        if (v == 0f) return 0f
        val accel = profile.mouseAccel
        if (accel <= 0.001f) return v
        return when (profile.accelCurve) {
            AccelCurve.LINEAR -> v
            AccelCurve.POWER -> {
                val a = abs(v)
                if (a < 1f) v else v * (1f + accel)
            }

            AccelCurve.CLASSIC -> v * (1f + accel * min(6f, abs(v) / 2f))
        }.let { if (it == 0f) sign(v) * 0.0001f else it }
    }

    // endregion

    private fun push(id: Int, down: Boolean, x: Float, y: Float) {
        dirty = true
    }

    /**
     * Sends every control's state in one binder call. Releases are ordered first so that a
     * re-press (camera warp, tap re-arm) lands after the previous finger was lifted.
     * A periodic resync also runs while nothing changes, which self-heals the injector when an
     * UP event was lost on the way to the game.
     */
    private fun flush(force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (states.isEmpty()) {
            dirty = false
            return
        }
        if (!force && !dirty && now - lastSyncAt < SYNC_INTERVAL_MS) return

        val n = states.size
        val ids = IntArray(n)
        val downs = BooleanArray(n)
        val xs = FloatArray(n)
        val ys = FloatArray(n)
        var i = 0
        // pass 1: fingers that must be up
        for (st in states) {
            if (!st.down) {
                ids[i] = st.pid
                downs[i] = false
                xs[i] = st.c.nx * screenW
                ys[i] = st.c.ny * screenH
                i++
            }
        }
        // pass 2: fingers that must be down
        for (st in states) {
            if (st.down) {
                ids[i] = st.pid
                downs[i] = true
                xs[i] = if (st.sentX.isNaN()) st.c.nx * screenW else st.sentX
                ys[i] = if (st.sentY.isNaN()) st.c.ny * screenH else st.sentY
                i++
            }
        }
        backend.setPointers(ids, downs, xs, ys)
        dirty = false
        lastSyncAt = now
    }
}
