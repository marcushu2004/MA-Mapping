package com.marcus.kmmapper.input;

import com.marcus.kmmapper.input.IInputCallback;

/**
 * Runs inside a process running with the "shell" uid (provided by Shizuku).
 * Reads raw evdev events from /dev/input/event* and injects synthetic touch/key events.
 */
interface IShellInput {
    /** Required by Shizuku UserService: must use transaction id 16777114. */
    void destroy() = 16777114;

    void setCallback(IInputCallback callback) = 1;

    boolean startCapture(String ignoredNameFilterCsv) = 2;

    void stopCapture() = 3;

    /** Batch pointer update, evaluated as one frame. Oneway: the engine emits at up to 240 Hz. */
    oneway void setPointers(in int[] ids, in boolean[] downs, in float[] xs, in float[] ys) = 4;

    oneway void clearPointers() = 5;

    oneway void injectKey(int androidKeyCode, boolean down) = 6;

    String listInputDevices() = 7;

    /**
     * EVIOCGRAB the physical devices so the OS stops consuming them:
     * bit 1 = mouse (hides the pointer), bit 2 = keyboard.
     */
    oneway void setGrabMask(int mask) = 8;

    /** Drop every held pointer / key. Called when the engine rebuilds its states. */
    oneway void resetInput() = 9;
}
