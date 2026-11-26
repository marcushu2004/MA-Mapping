package com.marcus.kmmapper.input

import android.os.SystemClock
import com.marcus.kmmapper.core.KeyMap
import android.system.Os
import android.system.OsConstants
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.MotionEvent.PointerCoords
import android.view.MotionEvent.PointerProperties
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.lang.reflect.Method
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shizuku user service. Runs in a standalone process with the "shell" uid.
 *
 * Two jobs:
 *  1. read raw evdev events from /dev/input/event* (no focused window required, works over
 *     any foreground app, including full-screen games)
 *  2. inject synthetic touch / key events through InputManager.injectInputEvent
 *
 * Must keep a public no-arg constructor: Shizuku instantiates it via reflection.
 */
class ShellInputService : IShellInput.Stub() {

    private val running = AtomicBoolean(false)
    @Volatile
    private var callback: IInputCallback? = null

    /** bit 1 = grab mouse, bit 2 = grab keyboard. */
    @Volatile
    private var grabMask = 0

    private val lock = Any()
    /** pointerId -> [x, y], order matters because pointer indices are derived from it. */
    private val pointers = LinkedHashMap<Int, FloatArray>()
    private var downTime = 0L

    private val logs = ArrayList<String>()

    // region raw event batching

    private class PendingEvent(
        @JvmField val deviceId: Int,
        @JvmField val name: String,
        @JvmField val type: Int,
        @JvmField val code: Int,
        @JvmField val value: Int
    )

    /** Written by the per-device reader threads, drained by [rawFlusher] into batched callbacks. */
    private val rawQueue = java.util.concurrent.ConcurrentLinkedQueue<PendingEvent>()

    /**
     * Mouse motion is *accumulated* instead of queued. A 1000 Hz mouse produces up to 3000
     * samples per second, which used to fill the event queue and - because the queue dropped its
     * oldest entry when full - could silently throw away a key release. The game then never saw
     * the release and kept firing forever, and every other key looked dead because the stale
     * state was never cleared.
     */
    private class RelAccum {
        var dx = 0
        var dy = 0
        var name = ""
    }

    private val relAccum = java.util.concurrent.ConcurrentHashMap<Int, RelAccum>()
    @Volatile
    private var rawFlusher: Thread? = null
    @Volatile
    private var rawEventCount: Int = 0
    @Volatile
    private var rawDropCount: Int = 0

    // endregion

    // region injection health

    /**
     * Set when an injected event could not be handed to the input system. The next frame then
     * cancels every synthetic finger before rebuilding, so the game never keeps a phantom touch
     * pressed (that is what "one click and it fires forever" looks like).
     */
    @Volatile
    private var needResync = false
    private var nullIconApplied = false
    @Volatile
    private var injectCount: Int = 0
    @Volatile
    private var injectFailCount: Int = 0

    /** Keeps the OS mouse pointer invisible while the physical mouse is grabbed. */
    @Volatile
    private var cursorHider: Thread? = null
    @Volatile
    private var cursorHideCount: Int = 0

    // endregion

    /** node name ("event3") -> device handle owning its reader thread. */
    private val devices = LinkedHashMap<String, Device>()

    /** node name -> capabilities sampled from `getevent -p`; empty when the probe failed. */
    @Volatile
    private var caps: Map<String, DeviceInfo> = emptyMap()

    @Volatile
    private var monitor: Thread? = null

    private var injector: Any? = null
    private var injectMethod: Method? = null
    private var obtainMethod: Method? = null

    init {
        try {
            HiddenApiBypass.addHiddenApiExemptions("L")
        } catch (t: Throwable) {
            log("hidden api bypass unavailable: ${t.message}")
        }
        try {
            initInjector()
        } catch (t: Throwable) {
            log("injector init failed: $t")
        }
    }

    // region binder api

    override fun destroy() {
        stopCapture()
        log("service destroyed")
    }

    override fun setCallback(cb: IInputCallback?) {
        callback = cb
    }

    override fun setGrabMask(mask: Int) {
        if (grabMask == mask) return
        grabMask = mask
        synchronized(devices) { devices.values.toList() }.forEach { d ->
            applyGrab(d)
        }
    }

    override fun resetInput() {
        synchronized(lock) {
            if (pointers.isNotEmpty()) {
                val (pIds, pCoords) = snapshot()
                injectTouch(MotionEvent.ACTION_CANCEL, pIds, pCoords)
            }
            pointers.clear()
            downTime = 0L
        }
    }

    override fun startCapture(ignoredNameFilterCsv: String?): Boolean {
        if (running.get()) {
            // Re-scan so devices plugged in while the session was already running are picked up.
            scan()
            return true
        }
        val files = File("/dev/input").listFiles { f -> f.name.startsWith("event") }
        if (files == null || files.isEmpty()) {
            log("no /dev/input/event* found (permission?)")
            return false
        }
        running.set(true)
        val started = scan()
        if (started == 0) {
            running.set(false)
            log("capture failed: no readable key/mouse device (need Shizuku/root)")
            return false
        }
        startRawFlusher()
        val t = Thread({ monitorLoop() }, "evdev-monitor")
        t.isDaemon = true
        t.start()
        monitor = t
        log("capture started on $started device(s)")
        return true
    }

    override fun stopCapture() {
        running.set(false)
        monitor?.interrupt()
        monitor = null
        rawFlusher?.interrupt()
        rawFlusher = null
        rawQueue.clear()
        relAccum.clear()
        restorePointerIcon()
        val list = synchronized(devices) {
            val copy = devices.values.toList()
            devices.clear()
            copy
        }
        list.forEach { d ->
            d.alive = false
            closeDevice(d)
            d.thread?.interrupt()
        }
    }

    override fun setPointers(ids: IntArray?, downs: BooleanArray?, xs: FloatArray?, ys: FloatArray?) {
        if (ids == null || downs == null || xs == null || ys == null) return
        if (ids.size != downs.size || ids.size != xs.size || ids.size != ys.size) return
        synchronized(lock) {
            // A previous frame could not be delivered (queue full, injection refused). Cancel
            // whatever the game is holding before rebuilding, otherwise a finger that never got
            // its ACTION_UP stays pressed and the game auto-fires forever.
            if (needResync) {
                needResync = false
                if (pointers.isNotEmpty()) {
                    val (cIds, cCoords) = snapshot()
                    if (!injectTouch(MotionEvent.ACTION_CANCEL, cIds, cCoords)) {
                        log("resync cancel failed")
                    }
                }
                pointers.clear()
                downTime = 0L
            }
            var moved = false
            for (i in ids.indices) {
                val id = ids[i]
                val wantDown = downs[i]
                val x = xs[i]
                val y = ys[i]
                val existed = pointers.containsKey(id)
                when {
                    wantDown && !existed -> {
                        pointers[id] = floatArrayOf(x, y)
                        val (pIds, pCoords) = snapshot()
                        val action = if (pIds.size == 1) {
                            MotionEvent.ACTION_DOWN
                        } else {
                            MotionEvent.ACTION_POINTER_DOWN or
                                ((pIds.size - 1) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                        }
                        if (!injectTouch(action, pIds, pCoords)) needResync = true
                    }

                    !wantDown && existed -> {
                        val (pIds, pCoords) = snapshot()
                        val idx = pIds.indexOf(id)
                        if (pIds.size <= 1) {
                            if (!injectTouch(MotionEvent.ACTION_UP, pIds, pCoords)) needResync = true
                            pointers.clear()
                            downTime = 0L
                        } else {
                            val action = MotionEvent.ACTION_POINTER_UP or
                                (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                            if (!injectTouch(action, pIds, pCoords)) needResync = true
                            pointers.remove(id)
                        }
                    }

                    wantDown -> {
                        pointers[id] = floatArrayOf(x, y)
                        moved = true
                    }
                }
            }
            if (moved) {
                val (pIds, pCoords) = snapshot()
                if (pIds.isNotEmpty() && !injectTouch(MotionEvent.ACTION_MOVE, pIds, pCoords)) {
                    needResync = true
                }
            }
        }
    }

    override fun clearPointers() {
        resetInput()
    }

    override fun injectKey(androidKeyCode: Int, down: Boolean) {
        if (androidKeyCode <= 0) return
        try {
            val now = SystemClock.uptimeMillis()
            val ev = KeyEvent(
                now, now,
                if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP,
                androidKeyCode, 0
            )
            ev.source = InputDevice.SOURCE_KEYBOARD
            inject(ev)
        } catch (t: Throwable) {
            log("injectKey failed: ${t.message}")
        }
    }

    override fun listInputDevices(): String {
        val sb = StringBuilder()
        File("/dev/input").listFiles { f -> f.name.startsWith("event") }
            ?.sortedBy { f -> f.name }
            ?.forEach { f ->
                val info = describe(f.name)
                val d = synchronized(devices) { devices[f.name] }
                sb.append(info.node).append(" = ").append(info.name)
                    .append(if (info.isMouse) " [mouse]" else "")
                    .append(if (info.isKeyboard) " [keyboard]" else "")
                    .append(if (info.isTouch) " [touch:skipped]" else "")
                    .append(if (d?.grabbed == true) " [grabbed]" else "")
                    .append(if (d != null && d.stream != null) " [open]" else "")
                    .append('\n')
            }
        sb.append("grabMask=").append(grabMask).append('\n')
        if (logs.isNotEmpty()) {
            sb.append("--- log ---\n")
            logs.takeLast(20).forEach { sb.append(it).append('\n') }
        }
        return sb.toString()
    }

    // endregion

    // region device scanning

    private class DeviceInfo(
        val node: String,
        val name: String,
        val isMouse: Boolean,
        val isKeyboard: Boolean,
        val isTouch: Boolean
    )

    private inner class Device(val info: DeviceInfo) {
        var fd: FileDescriptor? = null
        var stream: FileInputStream? = null
        var grabbed = false
        @Volatile
        var alive = true
        var thread: Thread? = null
    }

    private fun describe(node: String): DeviceInfo {
        // getevent is the reliable source: on several vendor ROMs (Lenovo Y90 included)
        // /sys/class/input/*/device/capabilities is not readable from the shell domain, so the
        // sysfs probe below saw zero capabilities and every device got filtered out.
        caps[node]?.let { return it }
        val name = deviceName(node)
        val n = name.lowercase()
        val rel = readCapability(node, "rel")
        val abs = readCapability(node, "abs")
        val key = readCapability(node, "key")
        val hasRelX = (rel and 1L) != 0L
        // ABS_MT_POSITION_X == 0x35
        val hasMtX = (abs shr 0x35) and 1L == 1L
        // ABS_X / ABS_Y alone also marks a touch/digitizer panel, but a gaming mouse with a
        // high resolution wheel can expose ABS too, so REL_X wins.
        val named = n.contains("touch") || n.contains("ts_") || n.contains("touchscreen")
        val isTouch = (hasMtX && !hasRelX) || named
        // The volume/power keys are gpio-keys style nodes; they are not a keyboard we map.
        val isKeyboard = key != 0L && !isTouch && !n.contains("power") && !n.contains("volume")
        val isMouse = hasRelX
        return DeviceInfo(node, name, isMouse, isKeyboard, isTouch)
    }

    /**
     * Enumerates every input node through `getevent -p`, which reports the device name and the
     * concrete event codes. The shell uid can run it and read /dev/input, so this works with
     * Shizuku exactly like it does from `adb shell`.
     */
    private fun loadCaps(): Map<String, DeviceInfo> {
        val out = LinkedHashMap<String, DeviceInfo>()
        val text = try {
            val p = ProcessBuilder("/system/bin/getevent", "-p")
                .redirectErrorStream(true)
                .start()
            val s = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor()
            s
        } catch (t: Throwable) {
            log("getevent probe failed: ${t.message}")
            return out
        }
        if (text.isEmpty()) return out

        var node: String? = null
        var name = ""
        var keyCodes = 0
        val relCodes = HashSet<String>()
        val absCodes = HashSet<String>()

        fun flush() {
            val nd = node ?: return
            val lower = name.lowercase()
            val hasRelX = relCodes.contains("0000")
            val hasMtX = absCodes.contains("0035")
            val named = lower.contains("touch") || lower.contains("ts_") || lower.contains("touchscreen")
            val isTouch = (hasMtX && !hasRelX) || named
            val isKeyboard = keyCodes > 0 && !isTouch &&
                !lower.contains("power") && !lower.contains("volume")
            out[nd] = DeviceInfo(nd.substringAfterLast('/'), name, hasRelX, isKeyboard, isTouch)
        }

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("add device") -> {
                    flush()
                    node = line.substringAfterLast(':').trim().substringAfterLast('/')
                    name = ""
                    keyCodes = 0
                    relCodes.clear()
                    absCodes.clear()
                }

                line.startsWith("name:") -> name = line.removePrefix("name:").trim().trim('"')

                line.startsWith("KEY") -> keyCodes += hexCodes(line).size

                line.startsWith("REL") -> relCodes.addAll(hexCodes(line))

                line.startsWith("ABS") -> absCodes.addAll(hexCodes(line))
            }
        }
        flush()
        return out
    }

    /** Pulls the "0000  0001" style event codes out of a getevent capability line. */
    private fun hexCodes(line: String): List<String> {
        val body = line.substringAfter(':', "")
        val out = ArrayList<String>(8)
        for (tok in body.split(' ', '\t')) {
            if (tok.length != 4) continue
            if (tok.all { c -> c.isDigit() || c.lowercaseChar() in 'a'..'f' }) out.add(tok.lowercase())
        }
        return out
    }

    /** Reads a sysfs capability bitmap and returns its low 64 bits. */
    private fun readCapability(node: String, cap: String): Long {
        return try {
            val raw = File("/sys/class/input/$node/device/capabilities/$cap").readText()
                .replace(" ", "").replace("\n", "").trim()
            if (raw.isEmpty()) 0L else BigInteger(raw, 16).toLong()
        } catch (t: Throwable) {
            0L
        }
    }

    private fun deviceName(eventName: String): String = try {
        File("/sys/class/input/$eventName/device/name").readText().trim()
    } catch (t: Throwable) {
        eventName
    }

    /** Adds new key/mouse devices and drops vanished ones. Returns how many are live. */
    private fun scan(): Int {
        val files = File("/dev/input").listFiles { f -> f.name.startsWith("event") }
            ?: return 0
        if (caps.isEmpty() || files.any { caps[it.name] == null }) {
            val fresh = loadCaps()
            if (fresh.isNotEmpty() || caps.isEmpty()) caps = fresh
        }
        val present = HashSet<String>()
        files.forEach { f ->
            present.add(f.name)
            if (synchronized(devices) { devices.containsKey(f.name) }) return@forEach
            val info = describe(f.name)
            if (info.isTouch || (!info.isMouse && !info.isKeyboard)) return@forEach
            val d = Device(info)
            synchronized(devices) { devices[f.name] = d }
            val t = Thread({ readerLoop(d) }, "evdev-${f.name}")
            t.isDaemon = true
            t.priority = Thread.MAX_PRIORITY
            d.thread = t
            t.start()
        }
        val gone = synchronized(devices) {
            devices.values.filter { it.info.node !in present }.also { list ->
                list.forEach { devices.remove(it.info.node) }
            }
        }
        gone.forEach { d ->
            d.alive = false
            closeDevice(d)
            log("device removed: ${d.info.name}")
        }
        return synchronized(devices) { devices.size }
    }

    private fun monitorLoop() {
        while (running.get()) {
            try {
                scan()
            } catch (t: Throwable) {
                log("scan failed: ${t.message}")
            }
            sleepQuiet(1200)
        }
    }

    // endregion

    // region evdev

    /**
     * Keeps one device open for the whole session and re-opens it whenever the kernel drops the
     * fd. A single failed read used to kill the reader permanently, which is exactly what a
     * "keyboard suddenly does nothing" report looks like.
     */
    private fun readerLoop(d: Device) {
        val buf = ByteArray(EVENT_SIZE)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        // struct input_event: timeval (16 bytes on 64-bit ABIs, 8 on 32-bit) + type:u16 +
        // code:u16 + value:i32. Hard coding 24 broke 32-bit devices.
        val fieldOffset = EVENT_SIZE - 8
        val deviceId = d.info.name.hashCode()
        while (running.get() && d.alive) {
            if (d.stream == null && !open(d)) {
                sleepQuiet(500)
                continue
            }
            val stream = d.stream ?: continue
            var read = 0
            var broken = false
            while (read < EVENT_SIZE) {
                val r = try {
                    stream.read(buf, read, EVENT_SIZE - read)
                } catch (t: Throwable) {
                    -1
                }
                if (r <= 0) {
                    broken = true
                    break
                }
                read += r
            }
            if (broken) {
                // Partial packet or EOF: restart this device instead of exiting the thread.
                closeDevice(d)
                sleepQuiet(250)
                continue
            }
            val type = bb.getShort(fieldOffset).toInt()
            val code = bb.getShort(fieldOffset + 2).toInt()
            val value = bb.getInt(fieldOffset + 4)
            if (type == 0) continue // EV_SYN
            if (type == KeyMap.EV_REL) {
                // Only X/Y are folded together; wheel/tilt stay as discrete events because the
                // engine treats them as button-like steps, not as motion.
                if (code == KeyMap.REL_X || code == KeyMap.REL_Y) {
                    val acc = relAccum.getOrPut(deviceId) { RelAccum() }
                    synchronized(acc) {
                        acc.name = d.info.name
                        if (code == KeyMap.REL_X) acc.dx += value else acc.dy += value
                    }
                } else {
                    if (rawQueue.size > 4096) {
                        rawQueue.poll()
                        rawDropCount++
                    }
                    rawQueue.offer(PendingEvent(deviceId, d.info.name, type, code, value))
                }
                rawEventCount++
                continue
            }
            // Queued, never sent inline: a 1000 Hz mouse would otherwise stall the reader thread
            // on binder round trips and make the keyboard feel dead. Key events are never
            // discarded ahead of motion - losing a single release is what breaks a whole session.
            if (rawQueue.size > 4096) {
                rawQueue.poll()
                rawDropCount++
            }
            rawQueue.offer(PendingEvent(deviceId, d.info.name, type, code, value))
            rawEventCount++
        }
        closeDevice(d)
    }

    private fun open(d: Device): Boolean {
        val path = "/dev/input/${d.info.node}"
        return try {
            val fdesc = Os.open(path, OsConstants.O_RDONLY, 0)
            d.fd = fdesc
            d.stream = FileInputStream(fdesc)
            applyGrab(d)
            log("opened ${d.info.name} (${d.info.node})")
            true
        } catch (t: Throwable) {
            log("open ${d.info.node} failed: ${t.message}")
            false
        }
    }

    private fun closeDevice(d: Device) {
        // Closing the fd is also what releases an EVIOCGRAB; there is no way to send a NULL
        // argument through ioctlInt(FileDescriptor, int), so this is the only release path.
        runCatching { d.stream?.close() }
        d.stream = null
        d.fd = null
        d.grabbed = false
    }

    private fun applyGrab(d: Device) {
        val want = (d.info.isMouse && (grabMask and 1) != 0) ||
            (d.info.isKeyboard && (grabMask and 2) != 0)
        if (want == d.grabbed) return
        if (!want) {
            // Drop the exclusive hold by cycling the fd, then keep reading in shared mode.
            closeDevice(d)
            log("ungrab ${d.info.name} (reopen)")
            open(d)
            updateCursorHider()
            return
        }
        val fd = d.fd ?: return
        val ok = evioGrab(fd, true)
        d.grabbed = ok
        log("grab ${d.info.name} -> true (ok=$ok)")
        updateCursorHider()
    }

    /**
     * EVIOCGRAB makes this fd the exclusive reader of the device: the OS stops delivering the
     * physical mouse/keyboard to any app. That hides the mouse pointer and stops the game from
     * seeing native clicks that fight with the injected touches.
     */
    private fun evioGrab(fd: FileDescriptor, grab: Boolean): Boolean {
        // Only grab=true is reachable: release happens by closing the fd (see closeDevice).
        if (!grab) return false
        // Android 12 user builds only expose ioctlInt(FileDescriptor, int); the MutableInt
        // overload is gone. Its native implementation passes an int* as the request argument,
        // which is exactly what EVIOCGRAB needs (it only tests for NULL), so grabbing works.
        try {
            val osClass = Class.forName("android.system.Os")
            val m = osClass.getMethod(
                "ioctlInt",
                FileDescriptor::class.java,
                Int::class.javaPrimitiveType
            )
            m.isAccessible = true
            m.invoke(null, fd, EVIOCGRAB)
            return true
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            log("EVIOCGRAB failed: ${cause.javaClass.simpleName}: ${cause.message}")
            return false
        }
    }

    // endregion

    // region injection

    private fun initInjector() {
        val inputManagerClass = Class.forName("android.hardware.input.InputManager")
        var instance: Any? = null
        try {
            instance = inputManagerClass.getMethod("getInstance").invoke(null)
        } catch (t: Throwable) {
            log("InputManager.getInstance unavailable: ${t.message}")
        }
        if (instance == null) {
            try {
                val global = Class.forName("android.hardware.input.InputManagerGlobal")
                instance = global.getMethod("getInstance").invoke(null)
            } catch (t: Throwable) {
                log("InputManagerGlobal.getInstance unavailable: ${t.message}")
            }
        }
        if (instance == null) {
            log("no input manager instance, injection disabled")
            return
        }
        injector = instance
        injectMethod = findInjectMethod(instance.javaClass)
        obtainMethod = findObtainMethod()
        val probe = instance.javaClass.methods
            .filter { it.name.contains("ointerIcon") }
            .joinToString { "${it.name}/${it.parameterTypes.size}" }
        log("injector ready (${injectMethod != null}) cls=${instance.javaClass.name} ptr=[$probe]")
    }

    private fun findInjectMethod(c: Class<*>): Method? {
        var cur: Class<*>? = c
        while (cur != null) {
            for (m in cur.declaredMethods) {
                if (m.name == "injectInputEvent" && m.parameterTypes.size == 2 &&
                    InputEvent::class.java.isAssignableFrom(m.parameterTypes[0])
                ) {
                    runCatching { m.isAccessible = true }
                    return m
                }
            }
            cur = cur.superclass
        }
        return null
    }

    private fun findObtainMethod(): Method? {
        val candidates = MotionEvent::class.java.declaredMethods.filter { m ->
            m.name == "obtain" &&
                (m.parameterTypes.size == 13 || m.parameterTypes.size == 14) &&
                m.parameterTypes[0] == java.lang.Long.TYPE &&
                m.parameterTypes[4] == Array<PointerProperties>::class.java
        }
        val picked = candidates.firstOrNull { it.parameterTypes.size == 14 }
            ?: candidates.firstOrNull()
        runCatching { picked?.isAccessible = true }
        return picked
    }

    private fun inject(ev: InputEvent?): Boolean {
        if (ev == null) {
            injectFailCount++
            return false
        }
        val m = injectMethod
        if (m == null) {
            runCatching { if (ev is MotionEvent) ev.recycle() }
            injectFailCount++
            return false
        }
        return try {
            // 2 == INJECT_INPUT_EVENT_MODE_ASYNC: hand the event to the input queue and return.
            // WAIT_FOR_FINISH (1) made every frame wait for the game to consume the event, so a
            // busy game (loading, shader compile, GC) blocked the injector and queued inputs
            // piled up for seconds - which is exactly the reported "keys stop responding after
            // firing a shot". In ASYNC mode the input system owns the event, so it must NOT be
            // recycled here: doing that raced with the input thread and produced stuck touches.
            m.invoke(injector, ev, 2)
            injectCount++
            true
        } catch (t: Throwable) {
            injectFailCount++
            log("inject failed: ${t.message}")
            false
        }
    }

    /**
     * Fades the system mouse pointer out. InputReader never gets the grabbed device any more, so
     * the OS cursor would otherwise freeze wherever it was left - the reason aiming still showed
     * a pointer in the middle of the screen. InputDispatcher hides the sprite when it sees a
     * hover-exit, so we keep feeding it one.
     */
    private fun injectHoverExit() {
        val m = obtainMethod ?: return
        try {
            val now = SystemClock.uptimeMillis()
            val props = Array(1) {
                PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_MOUSE
                }
            }
            val pcs = Array(1) {
                PointerCoords().apply {
                    x = 0f
                    y = 0f
                    pressure = 0f
                    size = 0f
                }
            }
            val args: Array<Any> = if (m.parameterTypes.size == 14) {
                arrayOf<Any>(
                    now, now, MotionEvent.ACTION_HOVER_EXIT, 1, props, pcs, 0, 0, 1f, 1f, 0, 0,
                    InputDevice.SOURCE_MOUSE, 0
                )
            } else {
                arrayOf<Any>(
                    now, now, MotionEvent.ACTION_HOVER_EXIT, 1, props, pcs, 0, 0, 1f, 1f, 0, 0,
                    InputDevice.SOURCE_MOUSE
                )
            }
            val ev = m.invoke(null, *args) as? MotionEvent ?: return
            if (inject(ev)) cursorHideCount++
        } catch (t: Throwable) {
            // Best effort: some builds reject injected hover events, aiming still works.
        }
    }

    /**
     * The pointer sprite is drawn by the input stack itself, not by the game, and it is only
     * cleared on hover events coming from the physical device. Once the mouse is grabbed the
     * input reader receives nothing at all, so the arrow froze on screen no matter how many
     * hover-exits were injected downstream. Setting the system icon for the mouse device to
     * TYPE_NULL removes the sprite at the source.
     */
    private var pointerIconMisses = 0

    /**
     * InputManager exposes setPointerIcon in two shapes across releases: (PointerIcon, int) and
     * (PointerIcon, int, IInputDevice). Matching a fixed arity is what made the lookup fail, so
     * probe by the first parameter type instead.
     */
    private fun findSetPointerIcon(im: Any?): Method? {
        var cur: Class<*>? = im?.javaClass ?: return null
        while (cur != null) {
            val m = cur.declaredMethods.firstOrNull {
                it.name == "setPointerIcon" && it.parameterTypes.isNotEmpty() &&
                    it.parameterTypes[0].name == "android.view.PointerIcon"
            }
            if (m != null) {
                runCatching { m.isAccessible = true }
                return m
            }
            cur = cur.superclass
        }
        return null
    }

    /**
     * A Shizuku user service is not a Context, so getSystemIcon cannot take `this`. The service
     * runs under app_process, where ActivityThread still hands out a system context.
     */
    private var systemCtx: android.content.Context? = null

    private fun obtainSystemContext(): android.content.Context? {
        systemCtx?.let { return it }
        val tries = listOf<() -> Any?>(
            {
                val at = Class.forName("android.app.ActivityThread")
                val cur = at.getMethod("currentActivityThread").invoke(null)
                val m = at.getMethod("getSystemContext")
                m.isAccessible = true
                m.invoke(cur)
            },
            {
                val at = Class.forName("android.app.ActivityThread")
                val m = at.getMethod("currentApplication")
                m.isAccessible = true
                m.invoke(null)
            }
        )
        for (t in tries) {
            val c = runCatching { t() }.getOrNull() as? android.content.Context
            if (c != null) {
                systemCtx = c
                return c
            }
        }
        log("system context unavailable for pointer icon")
        return null
    }

    private fun applyNullPointerIcon(): Boolean {
        if (nullIconApplied) return true
        val ctx = obtainSystemContext() ?: return false
        return try {
            val iconCls = Class.forName("android.view.PointerIcon")
            val nullIcon = iconCls
                .getMethod(
                    "getSystemIcon",
                    android.content.Context::class.java,
                    Int::class.javaPrimitiveType
                )
                .invoke(null, ctx, 0) // PointerIcon.TYPE_NULL
            val im = injector
            val m = findSetPointerIcon(im)
            if (im == null || m == null) {
                if (pointerIconMisses < 3) {
                    pointerIconMisses++
                    val names = im?.javaClass?.methods
                        ?.filter { it.name.lowercase().contains("pointer") }
                        ?.joinToString { "${it.name}/${it.parameterTypes.size}" }
                    log("setPointerIcon unavailable im=${im != null} cls=${im?.javaClass?.name} ptr=[$names]")
                }
                false
            } else {
                if (m.parameterTypes.size == 2) {
                    m.invoke(im, nullIcon, 0)
                } else {
                    m.invoke(im, nullIcon, 0, null)
                }
                nullIconApplied = true
                log("pointer icon -> TYPE_NULL")
                true
            }
        } catch (t: Throwable) {
            log("setPointerIcon failed: ${t.message}")
            false
        }
    }

    private fun restorePointerIcon() {
        if (!nullIconApplied) return
        val ctx = obtainSystemContext()
        runCatching {
            val iconCls = Class.forName("android.view.PointerIcon")
            val def = iconCls
                .getMethod(
                    "getSystemIcon",
                    android.content.Context::class.java,
                    Int::class.javaPrimitiveType
                )
                .invoke(null, ctx, 1000) // PointerIcon.TYPE_ARROW
            val m = findSetPointerIcon(injector)
            if (m != null) {
                if (m.parameterTypes.size == 2) {
                    m.invoke(injector, def, 0)
                } else {
                    m.invoke(injector, def, 0, null)
                }
            }
        }
        nullIconApplied = false
    }

    /** Runs while at least one physical device is grabbed exclusively. */
    private fun updateCursorHider() {
        val grabbed = synchronized(devices) { devices.values.any { it.grabbed } }
        if (grabbed) {
            applyNullPointerIcon()
            if (cursorHider != null) return
            val t = Thread({
                while (running.get() && synchronized(devices) { devices.values.any { it.grabbed } }) {
                    applyNullPointerIcon()
                    injectHoverExit()
                    sleepQuiet(700)
                }
                cursorHider = null
            }, "cursor-hider")
            t.isDaemon = true
            cursorHider = t
            t.start()
        } else {
            cursorHider?.interrupt()
            cursorHider = null
        }
    }

    // region raw batching

    /**
     * Drains [rawQueue] into one binder call per burst. 4 ms keeps the latency imperceptible
     * while collapsing a 1000 Hz mouse stream into roughly 250 calls per second instead of 3000.
     */
    private fun startRawFlusher() {
        if (rawFlusher != null) return
        val t = Thread({
            val bucket = ArrayList<PendingEvent>(256)
            while (running.get()) {
                bucket.clear()
                while (bucket.size < 256) {
                    val e = rawQueue.poll() ?: break
                    bucket.add(e)
                }
                if (bucket.isEmpty()) {
                    flushRelAccum()
                    sleepQuiet(4)
                    continue
                }
                flushRelAccum()
                var start = 0
                while (start < bucket.size) {
                    val deviceId = bucket[start].deviceId
                    val name = bucket[start].name
                    var end = start
                    while (end < bucket.size && bucket[end].deviceId == deviceId) end++
                    val n = end - start
                    val types = IntArray(n)
                    val codes = IntArray(n)
                    val values = IntArray(n)
                    for (k in 0 until n) {
                        val e = bucket[start + k]
                        types[k] = e.type
                        codes[k] = e.code
                        values[k] = e.value
                    }
                    try {
                        callback?.onRawEvents(deviceId, name, types, codes, values)
                    } catch (t: Throwable) {
                        // binder died / callback gone
                    }
                    start = end
                }
            }
            rawFlusher = null
        }, "raw-flusher")
        t.isDaemon = true
        t.priority = Thread.MAX_PRIORITY
        rawFlusher = t
        t.start()
    }

    /** Emits one REL_X + REL_Y pair per device for everything gathered since the last burst. */
    private fun flushRelAccum() {
        if (relAccum.isEmpty()) return
        for ((deviceId, acc) in relAccum) {
            val dx: Int
            val dy: Int
            val name: String
            synchronized(acc) {
                dx = acc.dx
                dy = acc.dy
                name = acc.name
                acc.dx = 0
                acc.dy = 0
            }
            if (dx == 0 && dy == 0) continue
            try {
                callback?.onRawEvents(
                    deviceId,
                    name,
                    intArrayOf(KeyMap.EV_REL, KeyMap.EV_REL),
                    intArrayOf(KeyMap.REL_X, KeyMap.REL_Y),
                    intArrayOf(dx, dy)
                )
            } catch (t: Throwable) {
                // binder died / callback gone
            }
        }
    }

    // endregion

    private fun snapshot(): Pair<IntArray, FloatArray> {
        val n = pointers.size
        val ids = IntArray(n)
        val coords = FloatArray(n * 2)
        var i = 0
        for ((id, xy) in pointers) {
            ids[i] = id
            coords[i * 2] = xy[0]
            coords[i * 2 + 1] = xy[1]
            i++
        }
        return ids to coords
    }

    private fun injectTouch(action: Int, ids: IntArray, coords: FloatArray): Boolean {
        val n = ids.size
        if (n == 0) return false
        val now = SystemClock.uptimeMillis()
        if (downTime == 0L) downTime = now
        val props = Array(n) { i ->
            PointerProperties().apply {
                id = ids[i]
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val pcs = Array(n) { i ->
            PointerCoords().apply {
                x = coords[i * 2]
                y = coords[i * 2 + 1]
                pressure = 1f
                size = 1f
            }
        }
        val m = obtainMethod
        val ev: MotionEvent? = if (m == null) {
            MotionEvent.obtain(downTime, now, action, pcs[0].x, pcs[0].y, 0)
        } else {
            try {
                val args: Array<Any> = if (m.parameterTypes.size == 14) {
                    arrayOf<Any>(
                        downTime, now, action, n, props, pcs, 0, 0, 1f, 1f, 0, 0,
                        InputDevice.SOURCE_TOUCHSCREEN, 0
                    )
                } else {
                    arrayOf<Any>(
                        downTime, now, action, n, props, pcs, 0, 0, 1f, 1f, 0, 0,
                        InputDevice.SOURCE_TOUCHSCREEN
                    )
                }
                m.invoke(null, *args) as? MotionEvent
            } catch (t: Throwable) {
                log("obtain failed: ${t.message}")
                null
            }
        }
        return inject(ev)
    }

    // endregion

    private fun sleepQuiet(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (t: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun log(msg: String) {
        synchronized(logs) {
            if (logs.size > 200) logs.removeAt(0)
            logs.add(msg)
        }
        try {
            callback?.onLog(msg)
        } catch (t: Throwable) {
            // ignore
        }
    }

    companion object {
        /** sizeof(struct input_event): 24 bytes on 64-bit ABIs, 16 on 32-bit (no padding). */
        private val EVENT_SIZE = if (android.os.Process.is64Bit()) 24 else 16

        /** _IOW('E', 0x90, int) */
        private const val EVIOCGRAB = 0x40044590
    }
}
