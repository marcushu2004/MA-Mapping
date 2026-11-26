package com.marcus.kmmapper.input;

interface IInputCallback {
    /**
     * Oneway on purpose: the shell service produces up to a few thousand events per second
     * (a gaming mouse alone reports 500-1000 Hz). A synchronous callback turned every single
     * event into a binder round trip, so the reader threads fell behind and keystrokes were
     * dropped or arrived seconds late - reported as "the keyboard sometimes stops responding".
     */
    oneway void onRawEvent(int deviceId, String deviceName, int type, int code, int value) = 1;

    oneway void onLog(String message) = 2;

    /** Batched variant: same payload, one binder call for a whole burst of events. */
    oneway void onRawEvents(int deviceId, String deviceName, in int[] types, in int[] codes, in int[] values) = 3;
}
