package com.marcus.kmmapper.core

/** Kinds of on-screen controls a physical key/mouse can be mapped to. */
enum class ControlType {
    /** Single touch point, held while the key is held. */
    KEY,

    /** Virtual stick driven by up to four keys (W/S/A/D style). */
    JOYSTICK,

    /** Mouse relative movement -> finger drag (camera look). */
    MOUSE_LOOK,

    /** Mouse button -> touch point. */
    MOUSE_BUTTON
}

data class Control(
    var id: Int = 0,
    var type: ControlType = ControlType.KEY,
    var label: String = "",
    /** Normalized center X in 0..1 of the profile base width. */
    var nx: Float = 0.5f,
    /** Normalized center Y in 0..1 of the profile base height. */
    var ny: Float = 0.5f,
    /** Normalized radius relative to the base width. */
    var radius: Float = 0.055f,
    /**
     * Bound Android key codes.
     * KEY / MOUSE_BUTTON: any of them triggers the point.
     * JOYSTICK: order is [up, down, left, right] (+ optional 5th = sprint modifier).
     */
    var keys: MutableList<Int> = mutableListOf(),
    /** -1 = not bound, 0 = left, 1 = right, 2 = middle. */
    var mouseButton: Int = -1,
    /** 0 = hold, 1 = single tap, 2 = repeat tap while held. */
    var tapMode: Int = 0,
    /** Tap repeat rate in Hz (used when tapMode == 2). */
    var repeatHz: Int = 8,
    /** Per-control sensitivity multiplier (MOUSE_LOOK). */
    var sensitivity: Float = 1f,
    /** Free-form numeric extras, keeps JSON forward compatible. */
    var extra: MutableMap<String, Float> = mutableMapOf()
) {
    /** Radius is relative to the shorter screen edge, so it looks the same in both orientations. */
    fun radiusPx(w: Int, h: Int): Float = radius * kotlin.math.min(w, h)
}

/** Transient response curve for camera movement, used by MOUSE_LOOK. */
enum class AccelCurve { LINEAR, POWER, CLASSIC }

data class Profile(
    var packageName: String = "",
    var appLabel: String = "",
    /** Reference resolution the normalized coordinates were authored against. */
    var baseWidth: Int = 1080,
    var baseHeight: Int = 2400,
    /** True when the game runs in landscape: the editor then author against a 16:9 canvas. */
    var landscape: Boolean = false,
    var mouseSensitivityX: Float = 1.6f,
    var mouseSensitivityY: Float = 1.6f,
    /** 0 = none, 0.5 = mild, 1.0 = aggressive. */
    var mouseAccel: Float = 0.12f,
    var accelCurve: AccelCurve = AccelCurve.LINEAR,
    /** 0 = clamp at the edge, 1 = warp back to center (recommended for FPS). */
    var lookWarpMode: Int = 1,
    var invertY: Boolean = false,
    /** Fraction of the look radius the finger may travel before warping. */
    var lookWarpThreshold: Float = 0.85f,
    /** Aim-down-sights multiplier applied while the right mouse button is held. */
    var adsSensitivity: Float = 0.55f,
    var joystickDeadzone: Float = 0.12f,
    var joystickEightWay: Boolean = true,
    /** Release the camera finger after this many ms without mouse movement (0 = never). */
    var lookIdleReleaseMs: Int = 1200,
    var frameRate: Int = 120,
    var controls: MutableList<Control> = mutableListOf()
) {
    fun copyDeep(): Profile {
        val p = this.copy(controls = mutableListOf())
        controls.forEach { c ->
            p.controls.add(c.copy(keys = c.keys.toMutableList(), extra = c.extra.toMutableMap()))
        }
        return p
    }

    fun nextId(): Int = (controls.maxOfOrNull { it.id } ?: 0) + 1

    companion object {
        /** FPS starter template: WASD stick + camera area + fire/aim/jump. */
        fun template(packageName: String, label: String, w: Int, h: Int): Profile {
            val p = Profile(packageName = packageName, appLabel = label, baseWidth = w, baseHeight = h)
            p.controls.add(
                Control(
                    id = p.nextId(), type = ControlType.JOYSTICK, label = "WASD",
                    nx = 0.13f, ny = 0.74f, radius = 0.13f,
                    // Android key codes: W=51 S=47 A=29 D=32.
                    keys = mutableListOf(
                        android.view.KeyEvent.KEYCODE_W, android.view.KeyEvent.KEYCODE_S,
                        android.view.KeyEvent.KEYCODE_A, android.view.KeyEvent.KEYCODE_D
                    )
                )
            )
            p.controls.add(
                Control(
                    id = p.nextId(), type = ControlType.MOUSE_LOOK, label = "视角",
                    nx = 0.72f, ny = 0.40f, radius = 0.30f
                )
            )
            p.controls.add(
                Control(
                    id = p.nextId(), type = ControlType.MOUSE_BUTTON, label = "开火",
                    nx = 0.88f, ny = 0.78f, radius = 0.062f, mouseButton = 0
                )
            )
            p.controls.add(
                Control(
                    id = p.nextId(), type = ControlType.MOUSE_BUTTON, label = "瞄准",
                    nx = 0.72f, ny = 0.86f, radius = 0.055f, mouseButton = 1
                )
            )
            p.controls.add(
                Control(
                    id = p.nextId(), type = ControlType.KEY, label = "跳跃",
                    nx = 0.60f, ny = 0.90f, radius = 0.05f,
                    // 62 was KEYCODE_F4, so Space did nothing. Jump is Space.
                    keys = mutableListOf(android.view.KeyEvent.KEYCODE_SPACE)
                )
            )
            p.controls.add(
                Control(
                    id = p.nextId(), type = ControlType.KEY, label = "换弹",
                    nx = 0.50f, ny = 0.85f, radius = 0.045f,
                    // 46 is KEYCODE_C; reload is R.
                    keys = mutableListOf(android.view.KeyEvent.KEYCODE_R)
                )
            )
            return p
        }
    }
}
