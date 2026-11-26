package com.marcus.kmmapper.core

import android.view.KeyEvent

/**
 * Bridges Linux evdev codes (as delivered by /dev/input/event*) and Android key codes
 * (used by the UI and by state tracking inside the mapping engine).
 */
object KeyMap {

    const val EV_SYN = 0
    const val EV_KEY = 1
    const val EV_REL = 2
    const val EV_ABS = 3

    const val REL_X = 0
    const val REL_Y = 1
    const val REL_HWHEEL = 6
    const val REL_WHEEL = 8

    const val BTN_LEFT = 272
    const val BTN_RIGHT = 273
    const val BTN_MIDDLE = 274
    const val BTN_SIDE = 275
    const val BTN_EXTRA = 276

    /** Linux code -> Android key code. Only the codes a mapper realistically needs. */
    private val LINUX_TO_ANDROID: Map<Int, Int> = mapOf(
        1 to KeyEvent.KEYCODE_ESCAPE,
        2 to KeyEvent.KEYCODE_1, 3 to KeyEvent.KEYCODE_2, 4 to KeyEvent.KEYCODE_3,
        5 to KeyEvent.KEYCODE_4, 6 to KeyEvent.KEYCODE_5, 7 to KeyEvent.KEYCODE_6,
        8 to KeyEvent.KEYCODE_7, 9 to KeyEvent.KEYCODE_8, 10 to KeyEvent.KEYCODE_9,
        11 to KeyEvent.KEYCODE_0,
        14 to KeyEvent.KEYCODE_DEL,
        15 to KeyEvent.KEYCODE_TAB,
        16 to KeyEvent.KEYCODE_Q, 17 to KeyEvent.KEYCODE_W, 18 to KeyEvent.KEYCODE_E,
        19 to KeyEvent.KEYCODE_R, 20 to KeyEvent.KEYCODE_T, 21 to KeyEvent.KEYCODE_Y,
        22 to KeyEvent.KEYCODE_U, 23 to KeyEvent.KEYCODE_I, 24 to KeyEvent.KEYCODE_O,
        25 to KeyEvent.KEYCODE_P,
        28 to KeyEvent.KEYCODE_ENTER,
        29 to KeyEvent.KEYCODE_CTRL_LEFT,
        30 to KeyEvent.KEYCODE_A, 31 to KeyEvent.KEYCODE_S, 32 to KeyEvent.KEYCODE_D,
        33 to KeyEvent.KEYCODE_F, 34 to KeyEvent.KEYCODE_G, 35 to KeyEvent.KEYCODE_H,
        36 to KeyEvent.KEYCODE_J, 37 to KeyEvent.KEYCODE_K, 38 to KeyEvent.KEYCODE_L,
        42 to KeyEvent.KEYCODE_SHIFT_LEFT,
        44 to KeyEvent.KEYCODE_Z, 45 to KeyEvent.KEYCODE_X, 46 to KeyEvent.KEYCODE_C,
        47 to KeyEvent.KEYCODE_V, 48 to KeyEvent.KEYCODE_B, 49 to KeyEvent.KEYCODE_N,
        50 to KeyEvent.KEYCODE_M,
        54 to KeyEvent.KEYCODE_SHIFT_RIGHT,
        56 to KeyEvent.KEYCODE_ALT_LEFT,
        57 to KeyEvent.KEYCODE_SPACE,
        58 to KeyEvent.KEYCODE_CAPS_LOCK,
        59 to KeyEvent.KEYCODE_F1, 60 to KeyEvent.KEYCODE_F2, 61 to KeyEvent.KEYCODE_F3,
        62 to KeyEvent.KEYCODE_F4, 63 to KeyEvent.KEYCODE_F5, 64 to KeyEvent.KEYCODE_F6,
        65 to KeyEvent.KEYCODE_F7, 66 to KeyEvent.KEYCODE_F8, 67 to KeyEvent.KEYCODE_F9,
        68 to KeyEvent.KEYCODE_F10, 87 to KeyEvent.KEYCODE_F11, 88 to KeyEvent.KEYCODE_F12,
        102 to KeyEvent.KEYCODE_MOVE_HOME,
        103 to KeyEvent.KEYCODE_DPAD_UP,
        104 to KeyEvent.KEYCODE_PAGE_UP,
        105 to KeyEvent.KEYCODE_DPAD_LEFT,
        106 to KeyEvent.KEYCODE_DPAD_RIGHT,
        107 to KeyEvent.KEYCODE_MOVE_END,
        108 to KeyEvent.KEYCODE_DPAD_DOWN,
        109 to KeyEvent.KEYCODE_PAGE_DOWN,
        110 to KeyEvent.KEYCODE_INSERT,
        111 to KeyEvent.KEYCODE_FORWARD_DEL,
        119 to KeyEvent.KEYCODE_BREAK,
        125 to KeyEvent.KEYCODE_META_LEFT
    )

    private val ANDROID_TO_LINUX: Map<Int, Int> =
        LINUX_TO_ANDROID.entries.associate { (l, a) -> a to l }

    /** Human readable short label for a key, used by the editor UI. */
    private val LABELS: Map<Int, String> = mapOf(
        KeyEvent.KEYCODE_ESCAPE to "Esc",
        KeyEvent.KEYCODE_DEL to "Back",
        KeyEvent.KEYCODE_TAB to "Tab",
        KeyEvent.KEYCODE_ENTER to "Enter",
        KeyEvent.KEYCODE_CTRL_LEFT to "Ctrl",
        KeyEvent.KEYCODE_SHIFT_LEFT to "Shift",
        KeyEvent.KEYCODE_SHIFT_RIGHT to "RShift",
        KeyEvent.KEYCODE_ALT_LEFT to "Alt",
        KeyEvent.KEYCODE_SPACE to "Space",
        KeyEvent.KEYCODE_CAPS_LOCK to "Caps",
        KeyEvent.KEYCODE_META_LEFT to "Win",
        KeyEvent.KEYCODE_DPAD_UP to "↑",
        KeyEvent.KEYCODE_DPAD_DOWN to "↓",
        KeyEvent.KEYCODE_DPAD_LEFT to "←",
        KeyEvent.KEYCODE_DPAD_RIGHT to "→"
    )

    fun androidFromLinux(linuxCode: Int): Int = LINUX_TO_ANDROID[linuxCode] ?: 0

    fun linuxFromAndroid(androidCode: Int): Int = ANDROID_TO_LINUX[androidCode] ?: 0

    fun isMouseButton(linuxCode: Int): Boolean = linuxCode in BTN_LEFT..BTN_EXTRA

    fun mouseButtonIndex(linuxCode: Int): Int = when (linuxCode) {
        BTN_LEFT -> 0
        BTN_RIGHT -> 1
        BTN_MIDDLE -> 2
        else -> -1
    }

    /**
     * Android key codes are NOT ASCII: KEYCODE_W is 51, which used to be rendered as "3".
     * Always go through the framework table so the picker shows W / A / B instead of K29.
     */
    fun label(androidCode: Int): String = LABELS[androidCode] ?: run {
        val raw = KeyEvent.keyCodeToString(androidCode).removePrefix("KEYCODE_")
        if (raw.isEmpty() || raw == "UNKNOWN") "K$androidCode" else raw
    }

    fun labelForLinux(linuxCode: Int): String {
        val a = androidFromLinux(linuxCode)
        if (a != 0) return label(a)
        return when (linuxCode) {
            BTN_LEFT -> "鼠标左"
            BTN_RIGHT -> "鼠标右"
            BTN_MIDDLE -> "鼠标中"
            else -> "L$linuxCode"
        }
    }

    /** Keys offered in the binding picker, in display order. */
    val PICKABLE_KEYS: List<Int> = listOf(
        KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_D,
        KeyEvent.KEYCODE_Q, KeyEvent.KEYCODE_E, KeyEvent.KEYCODE_R, KeyEvent.KEYCODE_F,
        KeyEvent.KEYCODE_G, KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_B,
        KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_T, KeyEvent.KEYCODE_H,
        KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_4,
        KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_8,
        KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_0,
        KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_CTRL_LEFT,
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ESCAPE
    )
}
